package dev.megaclient.sdk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nz.mega.sdk.MegaTransfer
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Original files downloaded for viewing (full-quality images), kept in the app's cache so a
 * file is downloaded, and counted against the transfer quota, only once. The oldest files are
 * removed when the cache grows past [maxBytes]; Android may also clear it when space is low.
 */
class OriginalFiles(
    private val sdk: SdkGateway,
    private val dir: File,
    /** The cache's limit; read each time it's checked, so a new setting applies at once. */
    private val maxBytes: () -> Long,
) {
    private val locks = ConcurrentHashMap<Long, Mutex>()

    init {
        dir.mkdirs()
    }

    fun cached(handle: Long): File? = fileFor(handle).takeIf { it.isFile && it.length() > 0 }

    /**
     * The original file for [handle], downloaded if it isn't cached. The download goes ahead of
     * other queued transfers. Cancelling the caller cancels the download.
     */
    suspend fun get(handle: Long, onProgress: (Float) -> Unit = {}): File = locks.getOrPut(handle) { Mutex() }.withLock {
        cached(handle)?.let {
            it.setLastModified(System.currentTimeMillis())
            return@withLock it
        }
        val node = sdk.read { getNodeByHandle(handle) } ?: throw IOException("The file is no longer in your drive")
        val partial = File(dir, "$handle.part").apply { delete() }
        try {
            sdk.transfer(onProgress = { done, total -> if (total > 0) onProgress(done.toFloat() / total) }) {
                startDownload(
                    node, partial.absolutePath, null, null,
                    true, // start first: don't wait behind a big batch of downloads
                    null,
                    MegaTransfer.COLLISION_CHECK_ASSUMEDIFFERENT,
                    MegaTransfer.COLLISION_RESOLUTION_OVERWRITE,
                    it,
                )
            }
        } catch (e: Throwable) {
            partial.delete()
            throw e
        }
        val target = fileFor(handle)
        if (!partial.renameTo(target)) throw IOException("Couldn't save the download")
        // The SDK dates the file like the original; the cache's age is when it was last viewed.
        target.setLastModified(System.currentTimeMillis())
        prune()
        target
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Bytes stored now. */
    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Removes the least recently viewed files until the cache is within its limit. */
    suspend fun prune() = withContext(Dispatchers.IO) {
        val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".part") } ?: return@withContext
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes()) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(handle: Long) = File(dir, handle.toString())
}
