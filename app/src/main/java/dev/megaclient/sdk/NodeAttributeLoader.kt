package dev.megaclient.sdk

import dev.megaclient.crypto.CacheCrypto
import dev.megaclient.crypto.SealedFile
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
 * disk cache, encrypted with [crypto]. The SDK hands each one back in memory (our patch
 * thumbnails-in-memory.patch), so it's never written unencrypted. Requests for the same node are shared, and only a few run at once so scrolling a
 * huge folder cannot flood the SDK's request queue.
 */
class NodeAttributeLoader(
    private val sdk: SdkGateway,
    private val scope: CoroutineScope,
    private val dir: File,
    private val crypto: CacheCrypto,
    private val kind: Kind,
    concurrency: Int,
    /** Oldest files are deleted past this many bytes; 0 keeps everything. */
    private val maxBytes: Long = 0,
) {
    enum class Kind { THUMBNAIL, PREVIEW }

    private val permits = Semaphore(concurrency)
    private val inFlight = ConcurrentHashMap<Long, Deferred<SealedFile?>>()

    init {
        dir.mkdirs()
        // Unencrypted ones from before, and any the SDK left mid-write.
        dir.listFiles { f -> !f.name.endsWith(".mcs") }?.forEach { it.delete() }
    }

    /** Null while the cache can't be read (locked or signed out), as if it weren't cached. */
    fun cached(handle: Long): SealedFile? =
        fileFor(handle).takeIf { it.length() > 0 && crypto.key() != null }?.let(::SealedFile)

    /**
     * The fetch runs in the loader's own scope, so a caller that scrolls away (and is cancelled)
     * does not cancel it for other callers waiting on the same node.
     */
    suspend fun get(handle: Long): SealedFile? {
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

    private suspend fun fetch(handle: Long): SealedFile? = permits.withPermit {
        cached(handle)?.let { return it }
        val node = sdk.read { getNodeByHandle(handle) } ?: return null
        val available = if (kind == Kind.THUMBNAIL) node.hasThumbnail() else node.hasPreview()
        if (!available) return null
        val target = fileFor(handle)
        val encoded = sdk.request(start = {
            if (kind == Kind.THUMBNAIL) getThumbnail(node, IN_MEMORY, it)
            else getPreview(node, IN_MEMORY, it)
        }) { it.text } ?: return null
        val bytes = android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        if (!crypto.write(target, bytes)) return null
        if (maxBytes > 0 && ++sinceRetrim >= TRIM_EVERY) {
            sinceRetrim = 0
            trim()
        }
        SealedFile(target)
    }

    @Volatile private var sinceRetrim = 0

    private fun trim() {
        val files = dir.listFiles()?.filter { it.name.endsWith(".mcs") } ?: return
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(handle: Long) = File(dir, "$handle.mcs")

    /** Bytes stored now. */
    fun size(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private companion object {
        const val TRIM_EVERY = 50

        /** The destination that makes the SDK return the image instead of writing it. */
        const val IN_MEMORY = "mega-client:memory"
    }
}
