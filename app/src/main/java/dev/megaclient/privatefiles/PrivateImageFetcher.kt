package dev.megaclient.privatefiles

import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import java.io.IOException

/** A photo in private storage, for Coil: decoded from the encrypted copy, which never leaves it. */
data class PrivateImage(val id: String)

/** Lets Coil show [PrivateImage]s (scaled to the view, so a grid cell decodes a small bitmap). */
class PrivateImageFetcher(
    private val image: PrivateImage,
    private val options: Options,
    private val files: PrivateFiles,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val entry = files.byId(image.id)?.takeIf { it.complete } ?: throw IOException("Not in private storage")
        val stream = withContext(Dispatchers.IO) { files.reader(entry).stream() }
        return SourceResult(
            source = ImageSource(stream.source().buffer(), options.context),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    class Factory(private val files: PrivateFiles) : Fetcher.Factory<PrivateImage> {
        override fun create(data: PrivateImage, options: Options, imageLoader: ImageLoader): Fetcher =
            PrivateImageFetcher(data, options, files)
    }

    /** Decoded bitmaps are kept in memory only. */
    class Key : Keyer<PrivateImage> {
        override fun key(data: PrivateImage, options: Options): String = "private:${data.id}"
    }
}

/** A stored video's first frame, for Coil (see [PrivateMedia.frame]). */
data class PrivateVideoFrame(val id: String)

/** Lets Coil show [PrivateVideoFrame]s. */
class PrivateFrameFetcher(
    private val frame: PrivateVideoFrame,
    private val options: Options,
    private val files: PrivateFiles,
    private val media: PrivateMedia,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val entry = files.byId(frame.id)?.takeIf { it.complete } ?: throw IOException("Not in private storage")
        val jpeg = media.frame(entry)
        return SourceResult(
            source = ImageSource(okio.Buffer().write(jpeg), options.context),
            mimeType = "image/jpeg",
            dataSource = DataSource.DISK,
        )
    }

    class Factory(private val files: PrivateFiles, private val media: PrivateMedia) : Fetcher.Factory<PrivateVideoFrame> {
        override fun create(data: PrivateVideoFrame, options: Options, imageLoader: ImageLoader): Fetcher =
            PrivateFrameFetcher(data, options, files, media)
    }

    /** Decoded bitmaps are kept in memory only. */
    class Key : Keyer<PrivateVideoFrame> {
        override fun key(data: PrivateVideoFrame, options: Options): String = "private-frame:${data.id}"
    }
}
