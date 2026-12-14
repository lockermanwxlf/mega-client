package dev.megaclient.sdk

import android.content.Context
import android.util.Log
import dev.megaclient.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import nz.mega.sdk.AndroidGfxProcessor
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaContactRequest
import nz.mega.sdk.MegaError
import nz.mega.sdk.MegaEvent
import nz.mega.sdk.MegaGlobalListenerInterface
import nz.mega.sdk.MegaLoggerInterface
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaRequest
import nz.mega.sdk.MegaRequestListenerInterface
import nz.mega.sdk.MegaSet
import nz.mega.sdk.MegaSetElement
import nz.mega.sdk.MegaTransfer
import nz.mega.sdk.MegaTransferListenerInterface
import nz.mega.sdk.MegaUser
import nz.mega.sdk.MegaUserAlert
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SdkException(val code: Int, message: String) : Exception("$message ($code)")

/**
 * Nodes that changed since the last batch. [fullReload] means the whole tree was replaced and
 * every listing should be refreshed.
 */
data class NodeChangeBatch(
    val parents: Set<Long>,
    val handles: Set<Long>,
    val fullReload: Boolean,
) {
    fun affects(folder: Long, visibleHandles: Collection<Long>): Boolean =
        fullReload || folder in parents || folder in handles || visibleHandles.any { it in handles }
}

private class AppGfxProcessor : AndroidGfxProcessor()

/**
 * The only object that talks to the MEGA SDK.
 *
 * Threading rules (see DESIGN.md):
 * - Uses [MegaApiJava], not MegaApiAndroid, so SDK callbacks run on the SDK's own thread instead
 *   of being posted one by one to the main looper. Callbacks here only record state and signal.
 * - Every synchronous SDK call (each takes the SDK's global lock) goes through [read], which runs
 *   on a small dedicated dispatcher. A busy SDK can then only stall SDK work, never the UI thread
 *   or the shared IO pool.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SdkGateway(context: Context, private val scope: CoroutineScope) {

    val api: MegaApiJava

    /** Dispatcher for synchronous SDK calls. Two threads: one can wait on the lock while one works. */
    val reads: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(2)

    private val _nodeChanges = MutableSharedFlow<NodeChangeBatch>(extraBufferCapacity = 16)
    val nodeChanges: SharedFlow<NodeChangeBatch> = _nodeChanges.asSharedFlow()

    private val _nodesCurrent = MutableStateFlow(false)

    /** True once the SDK reports it has caught up with the server's change stream. */
    val nodesCurrent: StateFlow<Boolean> = _nodesCurrent.asStateFlow()

    private val pendingLock = Any()
    private var pendingParents = HashSet<Long>()
    private var pendingHandles = HashSet<Long>()
    private var pendingReload = false
    private val nodeSignal = Channel<Unit>(Channel.CONFLATED)

    private val logger = object : MegaLoggerInterface {
        override fun log(time: String, logLevel: Int, source: String, message: String) {
            val priority = when (logLevel) {
                MegaApiJava.LOG_LEVEL_FATAL, MegaApiJava.LOG_LEVEL_ERROR -> Log.ERROR
                MegaApiJava.LOG_LEVEL_WARNING -> Log.WARN
                MegaApiJava.LOG_LEVEL_INFO -> Log.INFO
                else -> Log.DEBUG
            }
            Log.println(priority, "MegaSDK", message)
        }
    }

    private val globalListener = object : MegaGlobalListenerInterface {
        override fun onNodesUpdate(api: MegaApiJava, nodeList: ArrayList<MegaNode>?) {
            synchronized(pendingLock) {
                if (nodeList == null) {
                    pendingReload = true
                } else {
                    for (node in nodeList) {
                        pendingParents.add(node.parentHandle)
                        pendingHandles.add(node.handle)
                    }
                }
            }
            nodeSignal.trySend(Unit)
        }

        override fun onEvent(api: MegaApiJava, event: MegaEvent?) {
            when (event?.type) {
                MegaEvent.EVENT_NODES_CURRENT -> _nodesCurrent.value = true
                MegaEvent.EVENT_RELOADING -> {
                    _nodesCurrent.value = false
                    synchronized(pendingLock) { pendingReload = true }
                    nodeSignal.trySend(Unit)
                }
            }
        }

        override fun onUsersUpdate(api: MegaApiJava, users: ArrayList<MegaUser>?) = Unit
        override fun onUserAlertsUpdate(api: MegaApiJava, userAlerts: ArrayList<MegaUserAlert>?) = Unit
        override fun onAccountUpdate(api: MegaApiJava) = Unit
        override fun onContactRequestsUpdate(api: MegaApiJava, requests: ArrayList<MegaContactRequest>?) = Unit
        override fun onSetsUpdate(api: MegaApiJava, sets: ArrayList<MegaSet>?) = Unit
        override fun onSetElementsUpdate(api: MegaApiJava, elements: ArrayList<MegaSetElement>?) = Unit
        override fun onGlobalSyncStateChanged(api: MegaApiJava) = Unit
    }

    init {
        MegaApiJava.setLogLevel(if (BuildConfig.DEBUG) MegaApiJava.LOG_LEVEL_INFO else MegaApiJava.LOG_LEVEL_WARNING)
        MegaApiJava.addLoggerObject(logger)

        val basePath = File(context.filesDir, "sdk").apply { mkdirs() }.absolutePath
        // The user agent is what identifies this app to MEGA (e.g. in the account's session list).
        val userAgent = "mega-client/${BuildConfig.VERSION_NAME} ($APP_ID; Android; SDK ${BuildConfig.MEGA_SDK_VERSION})"
        api = MegaApiJava(APP_ID, userAgent, basePath, AppGfxProcessor())
        api.addGlobalListener(globalListener)

        // Coalesce node updates: callbacks only add handles to a set; listeners get at most
        // a few batches per second however many nodes change.
        scope.launch {
            for (signal in nodeSignal) {
                delay(NODE_BATCH_WINDOW_MS)
                val batch = synchronized(pendingLock) {
                    val b = NodeChangeBatch(pendingParents, pendingHandles, pendingReload)
                    pendingParents = HashSet()
                    pendingHandles = HashSet()
                    pendingReload = false
                    b
                }
                if (batch.fullReload || batch.parents.isNotEmpty() || batch.handles.isNotEmpty()) {
                    _nodeChanges.emit(batch)
                }
            }
        }
    }

    fun resetNodesCurrent() {
        _nodesCurrent.value = false
    }

    /** Runs a synchronous SDK call on the SDK dispatcher. */
    suspend fun <T> read(block: MegaApiJava.() -> T): T = withContext(reads) { api.block() }

    fun addTransferListener(listener: MegaTransferListenerInterface) = api.addTransferListener(listener)

    /**
     * Starts an asynchronous SDK request and suspends until it finishes.
     *
     * [onFinish] runs on the SDK thread while the request object is still valid: copy out what
     * you need there. Cancelling the coroutine stops waiting but does not abort the request.
     */
    suspend fun <T> request(
        onUpdate: ((MegaRequest) -> Unit)? = null,
        start: MegaApiJava.(MegaRequestListenerInterface) -> Unit,
        onFinish: (MegaRequest) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val listener = object : MegaRequestListenerInterface {
            override fun onRequestStart(api: MegaApiJava, request: MegaRequest) = Unit
            override fun onRequestTemporaryError(api: MegaApiJava, request: MegaRequest, e: MegaError) = Unit

            override fun onRequestUpdate(api: MegaApiJava, request: MegaRequest) {
                onUpdate?.invoke(request)
            }

            override fun onRequestFinish(api: MegaApiJava, request: MegaRequest, e: MegaError) {
                if (!cont.isActive) return
                if (e.errorCode == MegaError.API_OK) {
                    runCatching { onFinish(request) }
                        .onSuccess { cont.resume(it) }
                        .onFailure { cont.resumeWithException(it) }
                } else {
                    cont.resumeWithException(SdkException(e.errorCode, e.errorString ?: "SDK error"))
                }
            }
        }
        api.start(listener)
    }

    /**
     * Runs a single transfer started by [start] and suspends until it finishes. Returns the
     * transfer's node handle: for an upload, the new node. Cancelling the coroutine cancels the
     * transfer. [onProgress] gets (bytes done, total bytes) on the SDK thread.
     *
     * These transfers carry no app data, so the transfer engine ignores them; use them only for
     * files the user doesn't track as transfers.
     */
    suspend fun transfer(
        onProgress: ((Long, Long) -> Unit)? = null,
        start: MegaApiJava.(MegaTransferListenerInterface) -> Unit,
    ): Long = suspendCancellableCoroutine { cont ->
        // The tag is known from the first callback; a cancel before then waits for it.
        val tag = java.util.concurrent.atomic.AtomicInteger(0)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val listener = object : MegaTransferListenerInterface {
            override fun onTransferStart(api: MegaApiJava, transfer: MegaTransfer) {
                tag.set(transfer.tag)
                if (cancelled.get()) api.cancelTransferByTag(transfer.tag)
            }

            override fun onTransferData(api: MegaApiJava, transfer: MegaTransfer, buffer: ByteArray) = true

            override fun onTransferUpdate(api: MegaApiJava, transfer: MegaTransfer) {
                onProgress?.invoke(transfer.transferredBytes, transfer.totalBytes)
            }

            override fun onTransferTemporaryError(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) = Unit
            override fun onFolderTransferUpdate(
                api: MegaApiJava,
                transfer: MegaTransfer,
                stage: Int,
                folderCount: Long,
                createdFolderCount: Long,
                fileCount: Long,
                currentFolder: String?,
                currentFileLeafName: String?,
            ) = Unit

            override fun onTransferFinish(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) {
                if (!cont.isActive) return
                if (e.errorCode == MegaError.API_OK) {
                    cont.resume(transfer.nodeHandle)
                } else {
                    cont.resumeWithException(SdkException(e.errorCode, e.errorString ?: "Transfer failed"))
                }
            }
        }
        cont.invokeOnCancellation {
            cancelled.set(true)
            tag.get().takeIf { it != 0 }?.let { api.cancelTransferByTag(it) }
        }
        api.start(listener)
    }

    /** [request] for calls whose result is only success or failure. */
    suspend fun call(start: MegaApiJava.(MegaRequestListenerInterface) -> Unit) =
        request(start = start) { }

    private companion object {
        const val NODE_BATCH_WINDOW_MS = 250L

        /**
         * Passed as the app key. SDK v10.23.0 ignores the key (MegaApi's constructor drops it), so
         * this only matters if a future SDK starts sending it again.
         */
        const val APP_ID = "lockermanwxlf/mega-client"
    }
}
