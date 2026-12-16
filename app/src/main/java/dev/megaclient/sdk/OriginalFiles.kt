package dev.megaclient.sdk

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import dev.megaclient.crypto.CacheCrypto
import dev.megaclient.crypto.SealedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * Original files downloaded for viewing (full-quality images, text files), kept in the app's
 * cache so a file is downloaded, and counted against the transfer quota, only once. They're
 * streamed straight into encrypted files ([CacheCrypto]), so they're never on the device
 * unencrypted. The oldest files are removed when the cache grows past [maxBytes]; Android may
 * also clear it when space is low.
 */
@OptIn(UnstableApi::class)
class OriginalFiles(
    private val sdk: SdkGateway,
    private val dir: File,
    private val crypto: CacheCrypto,
    /** The cache's limit; read each time it's checked, so a new setting applies at once. */
    private val maxBytes: () -> Long,
) {
    private val locks = ConcurrentHashMap<Long, Mutex>()

    init {
        dir.mkdirs()
        // Unencrypted ones from before, and unfinished downloads.
        dir.listFiles { f -> !f.name.endsWith(".mcs") }?.forEach { it.delete() }
    }

    /** Null while the cache can't be read (locked or signed out), as if it weren't cached. */
    fun cached(handle: Long): SealedFile? =
        fileFor(handle).takeIf { it.isFile && it.length() > 0 && crypto.key() != null }?.let(::SealedFile)

    /**
     * The original file for [handle], downloaded if it isn't cached. Cancelling the caller
     * cancels the download.
     */
    suspend fun get(handle: Long, onProgress: (Float) -> Unit = {}): SealedFile = locks.getOrPut(handle) { Mutex() }.withLock {
        cached(handle)?.let {
            it.file.setLastModified(System.currentTimeMillis())
            return@withLock it
        }
        val key = crypto.key() ?: throw IOException("Sign in to open this")
        val size = sdk.read { getNodeByHandle(handle) }?.size ?: throw IOException("The file is no longer in your drive")
        val partial = File(dir, "$handle.part").apply { delete() }
        val target = fileFor(handle)
        withContext(Dispatchers.IO) {
            val context = coroutineContext
            try {
                val source = MegaStreamDataSource(sdk, null)
                DataSourceInputStream(source, DataSpec(MegaStreamDataSource.uriFor(handle))).use { input ->
                    CacheCrypto.writeStream(partial, key, input, size) { done ->
                        context.ensureActive()
                        if (size > 0) onProgress(done.toFloat() / size)
                    }
                }
                if (!partial.renameTo(target)) throw IOException("Couldn't save the download")
            } catch (e: Throwable) {
                partial.delete()
                throw e
            }
        }
        prune()
        SealedFile(target)
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Bytes stored now. */
    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Removes the least recently viewed files until the cache is within its limit. */
    suspend fun prune() = withContext(Dispatchers.IO) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mcs") } ?: return@withContext
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes()) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(handle: Long) = File(dir, "$handle.mcs")

}
