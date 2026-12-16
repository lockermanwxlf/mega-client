package dev.megaclient.privatefiles

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import dev.megaclient.crypto.SegmentedFile
import java.io.IOException

/** Plays a file from private storage (`mcprivate://<id>`), decrypting as the player reads. */
@OptIn(UnstableApi::class)
class PrivateDataSource(private val files: PrivateFiles) : BaseDataSource(/* isNetwork = */ false) {
    private var reader: SegmentedFile.Reader? = null
    private var uri: Uri? = null
    private var position = 0L
    private var end = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val entry = idOf(dataSpec.uri)?.let(files::byId)?.takeIf { it.complete }
            ?: throw IOException("Not in private storage: ${dataSpec.uri}")
        val opened = files.reader(entry)
        reader = opened
        position = dataSpec.position
        end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) opened.length else minOf(opened.length, position + dataSpec.length)
        transferStarted(dataSpec)
        return end - position
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        val n = reader!!.read(position, buffer, offset, minOf(length.toLong(), end - position).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        position += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        reader?.close()
        reader = null
        if (uri != null) transferEnded()
        uri = null
    }

    companion object {
        const val SCHEME = "mcprivate"

        fun uriFor(id: String): Uri = Uri.parse("$SCHEME://$id")

        fun idOf(uri: Uri): String? = if (uri.scheme == SCHEME) uri.host else null
    }
}

/** Sends `mcprivate://` to private storage and everything else to [other]. */
@OptIn(UnstableApi::class)
class PrivateRoutingDataSource(
    private val private: DataSource,
    private val other: DataSource,
) : DataSource {
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        private.addTransferListener(transferListener)
        other.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val target = if (dataSpec.uri.scheme == PrivateDataSource.SCHEME) private else other
        current = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current!!.read(buffer, offset, length)

    override fun getUri(): Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()

    override fun close() {
        current?.close()
        current = null
    }

    class Factory(private val files: PrivateFiles, private val other: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = PrivateRoutingDataSource(PrivateDataSource(files), other.createDataSource())
    }
}
