package dev.megaclient.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Fetches thumbnails or previews (small images stored as node attributes, not transfers) into a
 * disk cache. Requests for the same node are shared, and only a few run at once so scrolling a
 * huge folder cannot flood the SDK's request queue.
 */
class NodeAttributeLoader(
    private val sdk: SdkGateway,
    private val scope: CoroutineScope,
    private val dir: File,
    private val kind: Kind,
    concurrency: Int,
    /** Oldest files are deleted past this many bytes; 0 keeps everything. */
    private val maxBytes: Long = 0,
) {
    enum class Kind { THUMBNAIL, PREVIEW }

    private val permits = Semaphore(concurrency)
    private val inFlight = ConcurrentHashMap<Long, Deferred<File?>>()

    init {
        dir.mkdirs()
    }

    fun cached(handle: Long): File? = fileFor(handle).takeIf { it.length() > 0 }

    /**
     * The fetch runs in the loader's own scope, so a caller that scrolls away (and is cancelled)
     * does not cancel it for other callers waiting on the same node.
     */
    suspend fun get(handle: Long): File? {
        cached(handle)?.let { return it }
        val fresh = scope.async(start = CoroutineStart.LAZY) { runCatching { fetch(handle) }.getOrNull() }
        val shared = inFlight.putIfAbsent(handle, fresh)
        if (shared != null) {
            fresh.cancel()
            return shared.await()
        }
        fresh.invokeOnCompletion { inFlight.remove(handle, fresh) }
        fresh.start()
        return fresh.await()
    }

    private suspend fun fetch(handle: Long): File? = permits.withPermit {
        cached(handle)?.let { return it }
        val node = sdk.read { getNodeByHandle(handle) } ?: return null
        val available = if (kind == Kind.THUMBNAIL) node.hasThumbnail() else node.hasPreview()
        if (!available) return null
        val target = fileFor(handle)
        val partial = File(dir, "$handle.part")
        sdk.call {
            if (kind == Kind.THUMBNAIL) getThumbnail(node, partial.absolutePath, it)
            else getPreview(node, partial.absolutePath, it)
        }
        if (!partial.renameTo(target)) return null
        if (maxBytes > 0 && ++sinceRetrim >= TRIM_EVERY) {
            sinceRetrim = 0
            trim()
        }
        target
    }

    @Volatile private var sinceRetrim = 0

    private fun trim() {
        val files = dir.listFiles()?.filter { it.name.endsWith(".jpg") } ?: return
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(handle: Long) = File(dir, "$handle.jpg")

    /** Bytes stored now. */
    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private companion object {
        const val TRIM_EVERY = 50
    }
}
