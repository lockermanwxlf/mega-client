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
    val snapshots = SnapshotCache(File(app.filesDir, "snapshots"))
    val session = SessionManager(app, sdk, snapshots, scope)
    val thumbnails = NodeAttributeLoader(sdk, scope, File(app.cacheDir, "thumbnails"), NodeAttributeLoader.Kind.THUMBNAIL, concurrency = 6)
    val settings = Settings(app)
    val network = NetworkMonitor(app)

    /** The photo and preview settings for the connection in use now. */
    val mediaPolicy: StateFlow<MediaPolicy> = combine(
        network.network,
        settings.mediaPolicy(Network.WIFI),
        settings.mediaPolicy(Network.MOBILE),
    ) { net, wifi, mobile -> if (net == Network.MOBILE) mobile else wifi }
        .stateIn(scope, SharingStarted.Eagerly, settings.mediaPolicy(network.network.value).value)

    val previews = PreviewQueue(
        NodeAttributeLoader(sdk, scope, File(app.cacheDir, "previews"), NodeAttributeLoader.Kind.PREVIEW, concurrency = 2, maxBytes = PREVIEW_CACHE),
        mediaPolicy,
        scope,
    ) { session.awaitReady() }
    private val previewFiles = File(app.cacheDir, "previews")

    init {
        scope.launch { network.connections.drop(1).collect { previews.reset() } }
    }
    val originals = OriginalFiles(sdk, File(app.cacheDir, "originals")) { settings.photoCacheLimit.value }
    val videoCache by lazy { VideoCache(app, File(app.cacheDir, "video"), settings.videoCacheLimit.value) }
    val updater = Updater(app, settings, scope)
    val transfers = TransferEngine(app, sdk, session, settings, scope)
    val recents = Recents(sdk, session, scope, File(app.filesDir, "recents"))
    val notes = NoteToSelf(app, sdk, session, transfers, scope)

    suspend fun signOut() {
        transfers.clearAll()
        session.logout()
        recents.clear()
        // Tabs point at this account's folders.
        settings.setRecentsTabs(emptyList())
        notes.clear()
        thumbnails.clear()
        clearPreviews()
        originals.clear()
        videoCache.clear()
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

class MegaClientApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // Before anything loads the SDK: its file access goes through this class.
        FileWrapper.init(this)
        graph = AppGraph(this)
        dev.megaclient.transfers.TransferService.ensureChannel(this)
        graph.session.resume()
    }
}
