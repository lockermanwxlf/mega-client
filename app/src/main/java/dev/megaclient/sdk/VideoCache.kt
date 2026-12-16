package dev.megaclient.sdk

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.AesCipherDataSink
import androidx.media3.datasource.AesCipherDataSource
import androidx.media3.datasource.AesFlushingCipher
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import dev.megaclient.crypto.CacheCrypto
import javax.crypto.Cipher
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.ResolvingDataSource
import java.io.InputStream
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.TreeSet

/**
 * Keeps the bytes of streamed videos and audio on the device, so watching a file again or
 * seeking back to a part already played reads from storage instead of MEGA, and uses no transfer
 * quota. What the player loaded ahead but didn't get to is kept too, since it was paid for.
 * Least recently played parts are dropped once the cache passes its limit, which can be changed
 * while the app runs.
 *
 * Everything in it is encrypted (AES-CTR, Media3's own cipher, keyed from [crypto]); while the
 * key isn't known, playback streams without the cache.
 */
@OptIn(UnstableApi::class)
class VideoCache(context: Context, dir: File, maxBytes: Long, private val crypto: CacheCrypto) {
    private val evictor = AdjustableLruEvictor(maxBytes)
    private val cache = run {
        val database = StandaloneDatabaseProvider(context)
        // A cache from before it was encrypted: remove it, it can't be read any more.
        val marker = File(dir.parentFile, "video.encrypted")
        if (!marker.exists()) {
            runCatching { SimpleCache.delete(dir, database) }
            marker.createNewFile()
        }
        SimpleCache(dir, evictor, database)
    }

    /** Writes bytes the player fetched but didn't read; one at a time, off the player's threads. */
    private val spillWriter = Executors.newSingleThreadExecutor { Thread(it, "VideoCacheSpill") }

    /**
     * Reads `mega://` URIs through the cache, streaming from MEGA what isn't cached. A file that
     * was downloaded to the device ([downloaded] gives its URI) is played from there instead.
     */
    fun dataSourceFactory(
        context: Context,
        sdk: SdkGateway,
        privateFiles: dev.megaclient.privatefiles.PrivateFiles,
        downloaded: (handle: Long) -> Uri?,
    ): DataSource.Factory {
        val key = crypto.key()
        val streamed = if (key == null) MegaStreamDataSource.Factory(sdk, null) else CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(MegaStreamDataSource.Factory(sdk) { uri, segments -> keep(key, uri, segments) })
            .setCacheReadDataSourceFactory { AesCipherDataSource(key, FileDataSource()) }
            // The scratch buffer keeps the player's own bytes unencrypted (without it they'd be
            // encrypted in place).
            .setCacheWriteDataSinkFactory {
                AesCipherDataSink(key, CacheDataSink(cache, CacheDataSink.DEFAULT_FRAGMENT_SIZE), ByteArray(SCRATCH))
            }
            // A broken cache shouldn't stop playback: fall back to streaming.
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // content:// and file:// go to the platform; anything else (mega://) to [streamed].
        // mcprivate:// is decrypted from private storage.
        val any = dev.megaclient.privatefiles.PrivateRoutingDataSource.Factory(privateFiles, DefaultDataSource.Factory(context, streamed))
        // Runs on the loader thread when a file is opened, so the lookup's I/O is fine there.
        return ResolvingDataSource.Factory(any) { spec ->
            val local = MegaStreamDataSource.handleOf(spec.uri)?.let(downloaded)
            if (local != null) spec.withUri(local) else spec
        }
    }

    /** How many bytes of [handle] are cached. */
    fun cachedBytes(handle: Long): Long =
        cache.getCachedSpans(MegaStreamDataSource.uriFor(handle).toString()).filter { it.isCached }.sumOf { it.length }

    /**
     * The whole of [handle], read from the cache where it has the bytes and streamed from MEGA
     * where it doesn't, so only the missing parts use transfer quota. Doesn't add to the cache.
     */
    fun openFull(sdk: SdkGateway, handle: Long): InputStream {
        val key = crypto.key() ?: throw java.io.IOException("The cache is locked")
        val source = CacheDataSource(
            cache,
            MegaStreamDataSource(sdk, null),
            AesCipherDataSource(key, FileDataSource()),
            null,
            CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
            null,
        )
        return DataSourceInputStream(source, DataSpec(MegaStreamDataSource.uriFor(handle)))
    }

    /**
     * Stores bytes that were fetched ahead of playback but not played, so they aren't fetched,
     * and paid for in transfer quota, again. Parts already cached are skipped.
     */
    private fun keep(secret: ByteArray, uri: Uri, segments: List<Pair<Long, ByteArray>>) {
        // Same key CacheDataSource uses: the URI, as no custom key is set.
        val key = uri.toString()
        spillWriter.execute {
            for ((position, bytes) in segments) {
                runCatching { write(secret, key, position, bytes) }.onFailure { Log.w(TAG, "Couldn't keep streamed bytes", it) }
            }
        }
    }

    private fun write(secret: ByteArray, key: String, position: Long, bytes: ByteArray) {
        var offset = 0
        var waits = 0
        while (offset < bytes.size) {
            val at = position + offset
            val remaining = (bytes.size - offset).toLong()
            // The player has just closed its read and may still hold this range for a moment.
            val span = cache.startReadWriteNonBlocking(key, at, remaining)
            if (span == null) {
                if (++waits > MAX_WAITS) return
                Thread.sleep(WAIT_MS)
                continue
            }
            if (span.isCached) {
                offset = (span.position + span.length - position).coerceAtLeast(offset + 1L).toInt()
                continue
            }
            try {
                val length = if (span.isOpenEnded) remaining else minOf(span.length, remaining)
                val file = cache.startFile(key, at, length)
                // Encrypted as AesCipherDataSink would: the cipher's position is the byte's
                // position in the file, its nonce made from the cache key.
                val sealed = ByteArray(length.toInt())
                AesFlushingCipher(Cipher.ENCRYPT_MODE, secret, key, at).update(bytes, offset, length.toInt(), sealed, 0)
                file.outputStream().use { it.write(sealed) }
                cache.commitFile(file, length)
                offset += length.toInt()
            } finally {
                cache.releaseHoleSpan(span)
            }
        }
    }

    /** Bytes stored now. */
    val size: Long get() = cache.cacheSpace

    fun setMaxBytes(bytes: Long) = evictor.setMaxBytes(cache, bytes)

    fun clear() {
        for (key in cache.keys.toList()) runCatching { cache.removeResource(key) }
    }

    private companion object {
        const val TAG = "VideoCache"
        const val MAX_WAITS = 40
        const val WAIT_MS = 50L
        const val SCRATCH = 64 * 1024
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
