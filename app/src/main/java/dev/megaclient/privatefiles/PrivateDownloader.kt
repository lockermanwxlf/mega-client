package dev.megaclient.privatefiles

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.megaclient.crypto.SegmentedFile
import dev.megaclient.sdk.MegaStreamDataSource
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.transfers.LocalSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Downloads a file into private storage without it ever being on the device unencrypted.
 *
 * From MEGA, the file is split into [PART]-sized parts fetched over [STREAMS] streaming reads at
 * once (each itself keeps a couple of requests going), so one large file comes down about as
 * fast as the SDK's own multi-connection downloads. Each part is encrypted segment by segment as
 * it arrives and written in place. Finished parts are remembered, so after a restart only
 * unfinished parts are fetched again.
 */
@OptIn(UnstableApi::class)
class PrivateDownloader(private val sdk: SdkGateway, private val files: PrivateFiles) {

    /** What the transfer engine tells a download: whether to stop, or wait, and where it's got to. */
    interface Control {
        val cancelled: Boolean
        val paused: Boolean
        fun progress(doneBytes: Long)
    }

    /**
     * Downloads [entry] (from [begin][PrivateFiles.begin]). With [local], the bytes are read
     * from the device instead (cache or earlier download) and only what's missing is fetched.
     * Returns false if cancelled.
     */
    suspend fun download(entry: PrivateEntry, local: LocalSource?, control: Control): Boolean = withContext(Dispatchers.IO) {
        val writer = files.writer(entry)
        try {
            val ok = if (local != null && entry.doneParts.isEmpty()) {
                copy(entry, writer, local.open(), control)
            } else {
                fetch(files.byId(entry.id) ?: entry, writer, control)
            }
            if (!ok) return@withContext false
            writer.sync()
        } finally {
            writer.close()
        }
        files.completed(entry.id)
        true
    }

    /** Encrypts [input] in order, segment by segment. */
    private suspend fun copy(entry: PrivateEntry, writer: SegmentedFile.Writer, input: InputStream, control: Control): Boolean {
        val buffer = ByteArray(SegmentedFile.SEGMENT)
        var done = 0L
        input.use { stream ->
            var index = 0L
            while (done < entry.size) {
                if (control.cancelled) return false
                while (control.paused && !control.cancelled) delay(PAUSE_POLL_MS)
                val want = minOf(SegmentedFile.SEGMENT.toLong(), entry.size - done).toInt()
                var filled = 0
                while (filled < want) {
                    val n = stream.read(buffer, filled, want - filled)
                    if (n < 0) throw IOException("The copy on the device ended early")
                    filled += n
                }
                writer.writeSegment(index++, buffer, filled)
                done += filled
                control.progress(done)
            }
        }
        return true
    }

    /** Fetches the parts not done yet, [STREAMS] at a time. */
    private suspend fun fetch(entry: PrivateEntry, writer: SegmentedFile.Writer, control: Control): Boolean = coroutineScope {
        val partCount = ((entry.size + PART - 1) / PART).toInt()
        val remaining = (0 until partCount).filter { it !in entry.doneParts }
        val done = AtomicLong(entry.doneParts.sumOf { partLength(entry.size, it) })
        control.progress(done.get())
        val streams = Semaphore(STREAMS)
        remaining.map { part ->
            async {
                streams.withPermit { fetchPart(entry, writer, part, control, done) }
            }
        }.awaitAll().all { it }
    }

    private suspend fun fetchPart(
        entry: PrivateEntry,
        writer: SegmentedFile.Writer,
        part: Int,
        control: Control,
        total: AtomicLong,
    ): Boolean {
        val start = part * PART
        val end = minOf(entry.size, start + PART)
        val buffer = ByteArray(SegmentedFile.SEGMENT)
        // Where this part has got to: always a segment boundary, so a retry resumes there.
        var position = start
        var failures = 0
        while (position < end) {
            if (control.cancelled) return false
            while (control.paused && !control.cancelled) delay(PAUSE_POLL_MS)
            val source = MegaStreamDataSource(sdk, null)
            try {
                source.open(DataSpec.Builder().setUri(MegaStreamDataSource.uriFor(entry.handle)).setPosition(position).setLength(end - position).build())
                while (position < end) {
                    coroutineContextCheck()
                    if (control.cancelled) return false
                    // Pausing closes the stream; it reopens here afterwards.
                    if (control.paused) break
                    val want = minOf(SegmentedFile.SEGMENT.toLong(), end - position).toInt()
                    var filled = 0
                    while (filled < want) {
                        val n = source.read(buffer, filled, want - filled)
                        if (n == C.RESULT_END_OF_INPUT) throw IOException("MEGA stream ended early")
                        filled += n
                    }
                    writer.writeSegment(position / SegmentedFile.SEGMENT, buffer, filled)
                    position += filled
                    control.progress(total.addAndGet(filled.toLong()))
                    failures = 0
                }
            } catch (e: IOException) {
                if (++failures > MAX_RETRIES) throw e
                Log.w(TAG, "Part $part of ${entry.name} failed, retrying", e)
                delay(RETRY_DELAY_MS * failures)
            } finally {
                source.close()
            }
        }
        files.partDone(entry.id, part)
        return true
    }

    private suspend fun coroutineContextCheck() = kotlin.coroutines.coroutineContext.ensureActive()

    companion object {
        private const val TAG = "PrivateDownloader"

        /** Bytes per part; a multiple of the segment size. */
        const val PART = 8L * 1024 * 1024

        /** Parts of one file fetched at once. */
        const val STREAMS = 4
        private const val MAX_RETRIES = 5
        private const val RETRY_DELAY_MS = 2000L
        private const val PAUSE_POLL_MS = 500L

        private fun partLength(size: Long, part: Int): Long = (minOf(size, (part + 1) * PART) - part * PART).coerceAtLeast(0)
    }
}
