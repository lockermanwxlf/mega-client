package dev.megaclient.sdk

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.util.TreeSet

/**
 * Keeps the bytes of streamed videos and audio on the device, so watching a file again or
 * seeking back to a part already played reads from storage instead of MEGA, and uses no transfer
 * quota. Only the parts that were actually played are kept. Least recently played parts are
 * dropped once the cache passes its limit, which can be changed while the app runs.
 */
@OptIn(UnstableApi::class)
class VideoCache(context: Context, dir: File, maxBytes: Long) {
    private val evictor = AdjustableLruEvictor(maxBytes)
    private val cache = SimpleCache(dir, evictor, StandaloneDatabaseProvider(context))

    /** Reads `mega://` URIs through the cache, streaming from MEGA what isn't cached. */
    fun dataSourceFactory(sdk: SdkGateway): DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(MegaStreamDataSource.Factory(sdk))
        // A broken cache shouldn't stop playback: fall back to streaming.
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /** Bytes stored now. */
    val size: Long get() = cache.cacheSpace

    fun setMaxBytes(bytes: Long) = evictor.setMaxBytes(cache, bytes)

    fun clear() {
        for (key in cache.keys.toList()) runCatching { cache.removeResource(key) }
    }
}

/** Least-recently-used eviction with a limit that can change (Media3's own one is fixed). */
@OptIn(UnstableApi::class)
private class AdjustableLruEvictor(@Volatile private var maxBytes: Long) : CacheEvictor {
    private val spans = TreeSet<CacheSpan>(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it })
    private var size = 0L

    override fun requiresCacheSpanTouches() = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        spans.add(span)
        size += span.length
        evict(cache, 0)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (spans.remove(span)) size -= span.length
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    fun setMaxBytes(cache: Cache, bytes: Long) {
        maxBytes = bytes
        // The cache calls the evictor while holding its own lock; take the same lock here.
        synchronized(cache) { evict(cache, 0) }
    }

    private fun evict(cache: Cache, required: Long) {
        while (size + required > maxBytes && spans.isNotEmpty()) {
            val oldest = spans.first()
            cache.removeSpan(oldest)
            // removeSpan reports back through onSpanRemoved; make sure the loop always advances.
            if (spans.remove(oldest)) size -= oldest.length
        }
    }
}
