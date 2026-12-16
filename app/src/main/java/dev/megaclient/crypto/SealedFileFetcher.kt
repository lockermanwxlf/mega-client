package dev.megaclient.crypto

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

/** Lets Coil show [SealedFile]s, decrypting them as they're decoded. */
class SealedFileFetcher(
    private val sealed: SealedFile,
    private val options: Options,
    private val crypto: CacheCrypto,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val stream = withContext(Dispatchers.IO) { crypto.open(sealed) }
        return SourceResult(
            source = ImageSource(stream.source().buffer(), options.context),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    class Factory(private val crypto: CacheCrypto) : Fetcher.Factory<SealedFile> {
        override fun create(data: SealedFile, options: Options, imageLoader: ImageLoader): Fetcher =
            SealedFileFetcher(data, options, crypto)
    }

    /** Lets Coil keep decoded images in memory, by file and when it was written. */
    class Key : Keyer<SealedFile> {
        override fun key(data: SealedFile, options: Options): String = "${data.file.path}:${data.file.lastModified()}"
    }
}
