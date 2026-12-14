package dev.megaclient.sdk

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaError
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaTransfer
import nz.mega.sdk.MegaTransferListenerInterface
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Plays a MEGA file (`mega://<handle>`) straight from the SDK's streaming reads
 * ([MegaApiJava.startStreaming] and `onTransferData`), with no local HTTP server.
 *
 * The SDK delivers data on its own thread, which must never block. So instead of throttling the
 * callbacks, the file is requested in bounded chunks a little ahead of the read position:
 * chunks start small and double up to [MAX_CHUNK] (a player often reads the start of a file and
 * then seeks to its index at the end, and anything requested past that jump is wasted), at most
 * [MAX_PARALLEL] download at once, and no more than [LOOKAHEAD] bytes are requested ahead.
 * Seeking closes this source and opens a new one at the new position.
 */
@OptIn(UnstableApi::class)
class MegaStreamDataSource(
    private val sdk: SdkGateway,
    private val onUnreadBytes: UnreadBytesHandler?,
) : BaseDataSource(/* isNetwork = */ true) {

    /**
     * Receives the bytes that were fetched ahead but not read when the source closes (the player
     * stopped or seeked), so they can be kept instead of fetched again. Called on the closing
     * thread: hand the work off.
     */
    fun interface UnreadBytesHandler {
        /** [segments] are (position in the file, bytes) pairs, for the file at [uri]. */
        fun onUnreadBytes(uri: Uri, segments: List<Pair<Long, ByteArray>>)
    }

    class Factory(
        private val sdk: SdkGateway,
        private val onUnreadBytes: UnreadBytesHandler? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = MegaStreamDataSource(sdk, onUnreadBytes)
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // All guarded by [lock].
    private val chunks = ArrayDeque<Chunk>()
    private var readPos = 0L
    private var end = 0L
    private var requestedEnd = 0L
    private var nextChunkSize = FIRST_CHUNK

    private var uri: Uri? = null
    private var node: MegaNode? = null
    private var opened = false

    /** One streaming request, and the bytes it has delivered that haven't been read yet. */
    private inner class Chunk(val start: Long, val endExclusive: Long) : MegaTransferListenerInterface {
        val pieces = ArrayDeque<ByteArray>()
        var headOffset = 0
        var received = 0L
        var finished = false
        var error: String? = null

        @Volatile
        var cancelled = false

        @Volatile
        var tag = -1

        // These run on the SDK thread: only hand data over and signal the reader.
        override fun onTransferStart(api: MegaApiJava, transfer: MegaTransfer) {
            tag = transfer.tag
        }

        override fun onTransferData(api: MegaApiJava, transfer: MegaTransfer, buffer: ByteArray): Boolean {
            if (cancelled) return false
            lock.lock()
            try {
                pieces.addLast(buffer)
                received += buffer.size
                changed.signalAll()
            } finally {
                lock.unlock()
            }
            return true
        }

        override fun onTransferFinish(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) {
            lock.lock()
            try {
                finished = true
                if (e.errorCode != MegaError.API_OK && !cancelled) error = "${e.errorString} (${e.errorCode})"
                changed.signalAll()
            } finally {
                lock.unlock()
            }
        }

        override fun onTransferUpdate(api: MegaApiJava, transfer: MegaTransfer) = Unit

        override fun onTransferTemporaryError(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) = Unit

        override fun onFolderTransferUpdate(
            api: MegaApiJava,
            transfer: MegaTransfer,
            stage: Int,
            folderCount: Long,
            createdFolderCount: Long,
            fileCount: Long,
            currentFolder: String?,
            currentFileLeafName: String?,
        ) = Unit
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val handle = handleOf(dataSpec.uri) ?: throw IOException("Not a MEGA stream: ${dataSpec.uri}")
        // getNodeByHandle takes the SDK lock; this is a player loader thread, which may block.
        val target = sdk.api.getNodeByHandle(handle) ?: throw IOException("File not found in MEGA")
        val size = target.size
        if (dataSpec.position > size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        node = target
        lock.lock()
        try {
            readPos = dataSpec.position
            end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size else minOf(size, readPos + dataSpec.length)
            requestedEnd = readPos
            nextChunkSize = FIRST_CHUNK
        } finally {
            lock.unlock()
        }
        opened = true
        transferStarted(dataSpec)
        fillAhead()
        return end - dataSpec.position
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STALL_TIMEOUT_S)
        while (true) {
            fillAhead()
            lock.lock()
            try {
                if (readPos >= end) return C.RESULT_END_OF_INPUT
                val chunk = chunks.firstOrNull()
                // Bytes already delivered are read before a chunk's error is reported.
                if (chunk != null && chunk.pieces.isNotEmpty()) {
                    var copied = 0
                    while (copied < length && chunk.pieces.isNotEmpty()) {
                        val piece = chunk.pieces.first()
                        val n = minOf(piece.size - chunk.headOffset, length - copied)
                        System.arraycopy(piece, chunk.headOffset, buffer, offset + copied, n)
                        copied += n
                        chunk.headOffset += n
                        if (chunk.headOffset == piece.size) {
                            chunk.pieces.removeFirst()
                            chunk.headOffset = 0
                        }
                    }
                    readPos += copied
                    if (readPos >= chunk.endExclusive) chunks.removeFirst()
                    bytesTransferred(copied)
                    return copied
                }
                chunk?.error?.let { throw IOException("MEGA streaming failed: $it") }
                if (chunk != null && chunk.finished) {
                    if (readPos >= chunk.endExclusive) {
                        chunks.removeFirst()
                        continue
                    }
                    throw IOException("MEGA stream ended early")
                }
                val left = deadline - System.nanoTime()
                if (left <= 0) throw IOException("No data from MEGA for $STALL_TIMEOUT_S s")
                // Wake at least twice a second to start further chunks as earlier ones finish.
                changed.awaitNanos(minOf(left, TimeUnit.MILLISECONDS.toNanos(500)))
            } finally {
                lock.unlock()
            }
        }
    }

    /** Starts more chunk requests if the lookahead and parallelism limits allow. */
    private fun fillAhead() {
        val target = node ?: return
        val toStart = ArrayList<Chunk>(MAX_PARALLEL)
        lock.lock()
        try {
            var downloading = chunks.count { !it.finished }
            while (requestedEnd < end && requestedEnd - readPos < LOOKAHEAD && downloading < MAX_PARALLEL) {
                val chunk = Chunk(requestedEnd, minOf(end, requestedEnd + nextChunkSize))
                chunks.addLast(chunk)
                toStart += chunk
                requestedEnd = chunk.endExclusive
                nextChunkSize = minOf(nextChunkSize * 2, MAX_CHUNK)
                downloading++
            }
        } finally {
            lock.unlock()
        }
        // startStreaming only queues the request (no SDK lock), so this is cheap.
        for (chunk in toStart) sdk.api.startStreaming(target, chunk.start, chunk.endExclusive - chunk.start, chunk)
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val pending: List<Chunk>
        val unread = ArrayList<Pair<Long, ByteArray>>()
        lock.lock()
        try {
            pending = chunks.toList()
            // The first chunk's pieces start at the read position; later chunks are all unread.
            var position = readPos
            for (chunk in pending) {
                if (chunk !== pending.first()) position = chunk.start
                val headOffset = if (chunk === pending.first()) chunk.headOffset else 0
                val size = chunk.pieces.sumOf { it.size } - headOffset
                if (size > 0 && onUnreadBytes != null) {
                    val bytes = ByteArray(size)
                    var at = 0
                    chunk.pieces.forEachIndexed { i, piece ->
                        val from = if (i == 0) headOffset else 0
                        System.arraycopy(piece, from, bytes, at, piece.size - from)
                        at += piece.size - from
                    }
                    unread += position to bytes
                }
            }
            chunks.clear()
            requestedEnd = end
        } finally {
            lock.unlock()
        }
        val closedUri = uri
        if (closedUri != null && unread.isNotEmpty()) onUnreadBytes?.onUnreadBytes(closedUri, unread)
        for (chunk in pending) {
            chunk.cancelled = true
            if (!chunk.finished && chunk.tag >= 0) sdk.api.cancelTransferByTag(chunk.tag)
        }
        node = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        const val SCHEME = "mega"

        private const val FIRST_CHUNK = 256L * 1024
        private const val MAX_CHUNK = 4L * 1024 * 1024
        private const val LOOKAHEAD = 16L * 1024 * 1024
        private const val MAX_PARALLEL = 2
        private const val STALL_TIMEOUT_S = 30L

        fun uriFor(handle: Long): Uri = Uri.parse("$SCHEME://$handle")

        private fun handleOf(uri: Uri): Long? = if (uri.scheme == SCHEME) uri.host?.toLongOrNull() else null
    }
}
