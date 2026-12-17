package dev.megaclient.privatefiles

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.util.Log
import dev.megaclient.crypto.SegmentedFile
import dev.megaclient.sdk.FileKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * What the gallery needs to know about stored photos and videos: their size as shown and a
 * video's length (measured once, in the background, and kept in the private list), and a video's
 * first frame as its preview (kept encrypted beside it). Everything is read from the stored
 * copy, so it works offline.
 */
class PrivateMedia(private val files: PrivateFiles, scope: CoroutineScope) {
    /** One video at a time: each holds a decoder. */
    private val frames = Mutex()

    /** Videos whose frame couldn't be had (a format this phone can't decode), so it's not tried again until restart. */
    private val noFrame = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    init {
        scope.launch(Dispatchers.IO) {
            // The list is a StateFlow, so changes made while measuring arrive here as one, afterwards.
            files.entries.collect { entries ->
                for (entry in entries) {
                    if (!entry.complete || entry.width != 0 || kindOf(entry) == null) continue
                    measure(entry)
                }
            }
        }
    }

    /** The JPEG of [entry]'s first frame, made and kept the first time it's asked for. */
    suspend fun frame(entry: PrivateEntry): ByteArray = withContext(Dispatchers.IO) {
        frames.withLock {
            val file = files.frameFile(entry.id)
            if (file.exists()) {
                runCatching { return@withContext SegmentedFile.readSmall(file, files.key()) }
            }
            if (entry.id in noFrame) throw IOException("${entry.name} has no frame to show")
            val video = try {
                readVideo(entry)
            } catch (e: Exception) {
                noFrame += entry.id
                throw e
            }
            video.frame ?: throw IOException("${entry.name} has no frame to show")
        }
    }

    private suspend fun measure(entry: PrivateEntry) {
        val (width, height, duration) = try {
            when (kindOf(entry)) {
                FileKind.IMAGE -> measurePhoto(entry).let { Triple(it.first, it.second, 0L) }
                else -> frames.withLock { readVideo(entry).let { Triple(it.width, it.height, it.duration) } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't measure ${entry.name}", e)
            Triple(-1, -1, 0L)
        }
        // Gone or locked meanwhile: nothing to record.
        if (files.byId(entry.id) != null) runCatching { files.setMeasured(entry.id, width, height, duration) }
    }

    /** Reads only the header: the size, and whether it's stored turned on its side. */
    private fun measurePhoto(entry: PrivateEntry): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        files.reader(entry).use { BitmapFactory.decodeStream(it.stream(), null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Not a readable image")
        val sideways = runCatching {
            files.reader(entry).use { reader ->
                when (ExifInterface(reader.stream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_ROTATE_270,
                    ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE -> true
                    else -> false
                }
            }
        }.getOrDefault(false)
        return if (sideways) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
    }

    private class Video(val width: Int, val height: Int, val duration: Long, val frame: ByteArray?)

    /** Measures [entry] and keeps its first frame. Caller holds [frames]. */
    private fun readVideo(entry: PrivateEntry): Video {
        val retriever = MediaMetadataRetriever()
        try {
            files.reader(entry).use { reader ->
                retriever.setDataSource(ReaderSource(reader))
                fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
                val rotation = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt()
                var width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
                var height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
                if (rotation == 90 || rotation == 270) width = height.also { height = width }
                val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val frame = firstFrame(retriever)
                    ?.let { bitmap ->
                        if (width <= 0 || height <= 0) {
                            width = bitmap.width
                            height = bitmap.height
                        }
                        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, FRAME_QUALITY, it) }.toByteArray()
                        bitmap.recycle()
                        SegmentedFile.writeSmall(files.frameFile(entry.id), files.key(), jpeg, sync = false)
                        jpeg
                    }
                if (frame == null) noFrame += entry.id
                if (width <= 0 || height <= 0) throw IOException("No video size")
                return Video(width, height, duration, frame)
            }
        } finally {
            retriever.release()
        }
    }

    /**
     * The frame at the start, or failing that (some files' first frame can't be had on its own)
     * the next one that can, or whichever the decoder picks.
     */
    private fun firstFrame(retriever: MediaMetadataRetriever): Bitmap? {
        for (option in listOf(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaMetadataRetriever.OPTION_NEXT_SYNC)) {
            runCatching { retriever.getScaledFrameAtTime(0, option, FRAME_SIZE, FRAME_SIZE) }.getOrNull()?.let { return it }
        }
        val any = runCatching { retriever.frameAtTime }.getOrNull() ?: return null
        val scale = FRAME_SIZE.toFloat() / maxOf(any.width, any.height)
        if (scale >= 1f) return any
        return Bitmap.createScaledBitmap(any, (any.width * scale).toInt().coerceAtLeast(1), (any.height * scale).toInt().coerceAtLeast(1), true)
            .also { any.recycle() }
    }

    /** Lets the decoder read the stored copy, decrypting as it goes. */
    private class ReaderSource(private val reader: SegmentedFile.Reader) : MediaDataSource() {
        override fun getSize(): Long = reader.length

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= reader.length) return -1
            var done = 0
            while (done < size && position + done < reader.length) {
                val n = reader.read(position + done, buffer, offset + done, size - done)
                if (n <= 0) break
                done += n
            }
            return if (done == 0) -1 else done
        }

        override fun close() = Unit
    }

    companion object {
        private const val TAG = "PrivateMedia"
        private const val FRAME_SIZE = 640
        private const val FRAME_QUALITY = 85

        private fun kindOf(entry: PrivateEntry): FileKind? =
            FileKind.of(entry.name).takeIf { it == FileKind.IMAGE || it == FileKind.VIDEO }
    }
}
