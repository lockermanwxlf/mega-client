package dev.megaclient

import android.app.Application
import dev.megaclient.data.SnapshotCache
import dev.megaclient.notes.NoteToSelf
import dev.megaclient.recents.Recents
import dev.megaclient.sdk.NodeAttributeLoader
import dev.megaclient.sdk.OriginalFiles
import dev.megaclient.sdk.VideoCache
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.session.SessionManager
import dev.megaclient.transfers.LocalCopies
import dev.megaclient.transfers.LocalSource
import dev.megaclient.transfers.TransferEngine
import dev.megaclient.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import dev.megaclient.net.NetworkMonitor
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.settings.MediaPolicy
import dev.megaclient.settings.Network
import dev.megaclient.settings.Settings
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.stateIn
import mega.privacy.android.data.filewrapper.FileWrapper
import java.io.File

/** Process-wide singletons, built once in [MegaClientApp]. */
class AppGraph(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sdk = SdkGateway(app, scope)
    // Reads the key from [session] when used, which is always after it's built.
    val cacheCrypto = dev.megaclient.crypto.CacheCrypto { session.storageKey }
    val snapshots = SnapshotCache(File(app.filesDir, "snapshots"), cacheCrypto)
    val session: SessionManager = SessionManager(app, sdk, snapshots, scope)
    val thumbnails = NodeAttributeLoader(sdk, scope, File(app.cacheDir, "thumbnails"), cacheCrypto, NodeAttributeLoader.Kind.THUMBNAIL, concurrency = 6)
    val settings = Settings(app)
    val lock = dev.megaclient.session.AppLock(session, settings)
    val network = NetworkMonitor(app)

    /** The photo and preview settings for the connection in use now. */
    val mediaPolicy: StateFlow<MediaPolicy> = combine(
        network.network,
        settings.mediaPolicy(Network.WIFI),
        settings.mediaPolicy(Network.MOBILE),
    ) { net, wifi, mobile -> if (net == Network.MOBILE) mobile else wifi }
        .stateIn(scope, SharingStarted.Eagerly, settings.mediaPolicy(network.network.value).value)

    val previews = PreviewQueue(
        NodeAttributeLoader(sdk, scope, File(app.cacheDir, "previews"), cacheCrypto, NodeAttributeLoader.Kind.PREVIEW, concurrency = 2, maxBytes = PREVIEW_CACHE),
        mediaPolicy,
        scope,
    ) { session.awaitReady() }
    private val previewFiles = File(app.cacheDir, "previews")

    init {
        scope.launch { network.connections.drop(1).collect { previews.reset() } }
    }
    val originals = OriginalFiles(sdk, File(app.cacheDir, "originals"), cacheCrypto) { settings.photoCacheLimit.value }
    val videoCache by lazy { VideoCache(app, File(app.cacheDir, "video"), settings.videoCacheLimit.value, cacheCrypto) }
    val updater = Updater(app, settings, scope)
    val localCopies = LocalCopies(File(app.filesDir, "local-copies.json"), scope)
    val privateFiles = dev.megaclient.privatefiles.PrivateFiles(File(app.filesDir, "private"), session, scope)
    private val privateSink = dev.megaclient.privatefiles.PrivateSink(privateFiles)
    val privateMedia = dev.megaclient.privatefiles.PrivateMedia(privateFiles, scope)
    val viewerLists = dev.megaclient.ui.viewer.ViewerLists()
    val transfers = TransferEngine(app, sdk, session, settings, scope, localCopies, ::localSource, privateFiles, privateSink, cacheCrypto)
    val recents = Recents(sdk, session, scope, File(app.filesDir, "recents"), cacheCrypto)
    val notes = NoteToSelf(app, sdk, session, transfers, scope, cacheCrypto)

    suspend fun signOut() {
        transfers.clearAll()
        session.logout()
        recents.clear()
        // Tabs point at this account's folders.
        settings.setRecentsTabs(emptyList())
        notes.clear()
        thumbnails.clear()
        localCopies.clear()
        clearPreviews()
        originals.clear()
        videoCache.clear()
    }

    /**
     * Bytes of a file already on the device, for a download to reuse instead of fetching them
     * again: an opened photo or text file, an earlier download, or what was streamed of a video.
     */
    private fun localSource(handle: Long, size: Long): LocalSource? {
        privateFiles.find(handle, size)?.let { entry ->
            return LocalSource(size) { privateFiles.reader(entry).stream() }
        }
        originals.cached(handle)?.takeIf { cacheCrypto.length(it) == size }?.let { sealed ->
            return LocalSource(size) { cacheCrypto.open(sealed) }
        }
        localCopies.find(handle, size)?.let { uri ->
            return LocalSource(size) { openLocal(uri) }
        }
        val cached = videoCache.cachedBytes(handle)
        if (cached >= MIN_REUSED_BYTES) return LocalSource(cached) { videoCache.openFull(sdk, handle) }
        return null
    }

    private fun openLocal(uri: String): java.io.InputStream {
        if (FileWrapper.isPath(uri)) return File(uri).inputStream()
        val fd = FileWrapper.getFromUri(uri)?.getFileDescriptor(false)?.takeIf { it >= 0 }
            ?: throw java.io.IOException("Can't read $uri")
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(android.os.ParcelFileDescriptor.adoptFd(fd))
    }

    /** The downloaded copy of a video or song, for the player; null if there's none. Does I/O. */
    fun downloadedCopy(handle: Long): android.net.Uri? {
        val size = sdk.api.getNodeByHandle(handle)?.size ?: return null
        privateFiles.find(handle, size)?.let { return dev.megaclient.privatefiles.PrivateDataSource.uriFor(it.id) }
        return localCopies.playable(handle, size)
    }

    fun clearPreviews() {
        previewFiles.listFiles()?.forEach { it.delete() }
        previews.reset()
    }

    fun previewsSize(): Long = previewFiles.listFiles()?.sumOf { it.length() } ?: 0L

    fun setVideoCacheLimit(bytes: Long) {
        settings.setVideoCacheLimit(bytes)
        videoCache.setMaxBytes(bytes)
    }

    suspend fun setPhotoCacheLimit(bytes: Long) {
        settings.setPhotoCacheLimit(bytes)
        originals.prune()
    }
}

private const val PREVIEW_CACHE = 500L * 1000 * 1000

/** Less than this already on the device isn't worth reading a download through the cache for. */
private const val MIN_REUSED_BYTES = 1L * 1000 * 1000

class MegaClientApp : Application(), coil.ImageLoaderFactory {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // Before anything loads the SDK: its file access goes through this class.
        FileWrapper.init(this)
        graph = AppGraph(this)
        // Lets the SDK upload files the app keeps encrypted (notes being sent).
        dev.megaclient.crypto.SealedSource.register(this, graph.cacheCrypto)
        dev.megaclient.transfers.TransferService.ensureChannel(this)
        graph.session.resume()
    }

    /** Coil's loader, able to show the encrypted images in the caches. */
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .components {
            add(dev.megaclient.crypto.SealedFileFetcher.Factory(graph.cacheCrypto))
            add(dev.megaclient.crypto.SealedFileFetcher.Key())
            add(dev.megaclient.privatefiles.PrivateImageFetcher.Factory(graph.privateFiles))
            add(dev.megaclient.privatefiles.PrivateImageFetcher.Key())
            add(dev.megaclient.privatefiles.PrivateFrameFetcher.Factory(graph.privateFiles, graph.privateMedia))
            add(dev.megaclient.privatefiles.PrivateFrameFetcher.Key())
        }
        .build()
}
