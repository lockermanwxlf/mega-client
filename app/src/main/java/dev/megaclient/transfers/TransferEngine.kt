package dev.megaclient.transfers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.megaclient.settings.ExistingFileAction
import dev.megaclient.settings.Settings
import dev.megaclient.sdk.SdkException
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.session.SessionManager
import dev.megaclient.session.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaCancelToken
import nz.mega.sdk.MegaError
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage
import nz.mega.sdk.MegaTransfer
import nz.mega.sdk.MegaTransferListenerInterface
import nz.mega.sdk.MegaUploadOptions
import java.io.BufferedReader
import mega.privacy.android.data.filewrapper.FileWrapper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class BatchView(
    val id: String,
    val kind: BatchKind,
    val title: String,
    val phase: BatchPhase,
    val detail: String?,
    val totalFiles: Long,
    val doneFiles: Long,
    val failedFiles: Long,
    val skippedFiles: Long,
    val totalBytes: Long,
    val doneBytes: Long,
    val bytesPerSecond: Long,
    val error: String?,
    /** A download into private storage: its name stays out of the notification. */
    val isPrivate: Boolean = false,
)

data class LiveTransferView(
    val tag: Int,
    val name: String,
    val isUpload: Boolean,
    val transferred: Long,
    val total: Long,
    val bytesPerSecond: Long,
)

data class TransfersSnapshot(
    val batches: List<BatchView> = emptyList(),
    val live: List<LiveTransferView> = emptyList(),
    val paused: Boolean = false,
) {
    val activeBatches: Int get() = batches.count { !it.phase.isFinished }
}

/**
 * Runs large transfers without ever giving the SDK one huge folder transfer.
 *
 * The SDK's folder and batch transfers enqueue every file in one pass while holding the SDK's
 * global lock (and fire a callback per file as they go), which blocks every other SDK call:
 * browsing, thumbnails, streaming. Instead this engine:
 *
 * 1. Walks the source tree itself and writes a plan file (one line per file). For uploads it
 *    creates the remote folders level by level, many requests at a time.
 * 2. Hands files to the SDK one by one with per-file startUpload/startDownload, keeping at most
 *    [MAX_IN_FLIGHT] unfinished per process. Per-file transfers go through the SDK's main
 *    queue, which releases the lock every 100 items or 100 ms, and the window bounds both the
 *    SDK's queue and the callback volume.
 * 3. Tags each SDK transfer with the batch id in appData, so batches survive restarts: the SDK
 *    resumes its own queued transfers, and the engine continues the plan from its cursor.
 *
 * SDK callbacks only update atomic counters and a map; the UI samples [snapshot] a few times a
 * second.
 */
class TransferEngine(
    private val context: Context,
    private val sdk: SdkGateway,
    private val session: SessionManager,
    private val settings: Settings,
    private val scope: CoroutineScope,
    /** Where finished downloads of videos and songs were saved. */
    private val copies: LocalCopies,
    /** Bytes of a file already on the device, if any are worth reusing. Does I/O. */
    private val localSource: (handle: Long, size: Long) -> LocalSource?,
    private val privateFiles: dev.megaclient.privatefiles.PrivateFiles,
    private val privateSink: dev.megaclient.privatefiles.PrivateSink,
    private val crypto: dev.megaclient.crypto.CacheCrypto,
) {
    private val store = BatchStore(File(context.filesDir, "transfers"), crypto)
    private val active = ConcurrentHashMap<String, ActiveBatch>()
    private val finished = ArrayList<BatchRecord>()
    private val live = ConcurrentHashMap<Int, LiveTransfer>()
    private val pumpSignal = Channel<Unit>(Channel.CONFLATED)
    private val pumpMutex = Mutex()
    private val folderCreation = Semaphore(FOLDER_CREATE_CONCURRENCY)
    private val localCopying = Semaphore(LOCAL_COPY_CONCURRENCY)
    // Local copies show in the live list under negative tags, apart from the SDK's.
    private val localTags = AtomicInteger(0)

    @Volatile
    private var dirty = true

    @Volatile
    private var ready = false

    @Volatile
    private var paused = false

    private var lastPersist = 0L

    private val _snapshot = MutableStateFlow(TransfersSnapshot())
    val snapshot: StateFlow<TransfersSnapshot> = _snapshot.asStateFlow()

    private class ActiveBatch(record: BatchRecord) {
        @Volatile
        var record: BatchRecord = record
        val appData = APP_DATA_PREFIX + record.id
        val token: MegaCancelToken = MegaCancelToken.createInstance()
        val inFlight = AtomicInteger(0)
        val completed = AtomicLong(record.completedFiles)
        val failed = AtomicLong(record.failedFiles)
        val completedBytes = AtomicLong(record.completedBytes)

        @Volatile
        var lastEventAt = System.currentTimeMillis()

        @Volatile
        var detail: String? = null

        @Volatile
        var cancelled = false

        /** Set once preparation has been launched in this process, so it never runs twice. */
        val preparing = java.util.concurrent.atomic.AtomicBoolean(false)

        var reader: BufferedReader? = null

        /** Files being written from bytes on the device, by source handle. */
        val local = ConcurrentHashMap(record.local.associateBy { it.src })

        fun withCounters(): BatchRecord = record.copy(
            local = local.values.toList(),
            completedFiles = completed.get(),
            failedFiles = failed.get(),
            completedBytes = completedBytes.get(),
        )
    }

    private data class LiveTransfer(
        val batchId: String,
        val name: String,
        val isUpload: Boolean,
        val transferred: Long,
        val total: Long,
        val bytesPerSecond: Long,
    )

    // Runs on the SDK thread. Must stay cheap: no SDK calls, no allocation-heavy work, and no I/O
    // but storing private downloads, which the SDK hands over here instead of writing them.
    private val listener = object : MegaTransferListenerInterface {
        override fun onTransferStart(api: MegaApiJava, transfer: MegaTransfer) = track(transfer)

        override fun onTransferUpdate(api: MegaApiJava, transfer: MegaTransfer) = track(transfer)

        override fun onTransferFinish(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) {
            live.remove(transfer.tag)
            val sinkId = privateIdOf(transfer)
            val ok = if (sinkId != null) {
                privateSink.finish(sinkId, e.errorCode == MegaError.API_OK)
            } else {
                e.errorCode == MegaError.API_OK
            }
            val batch = batchOf(transfer) ?: return
            batch.lastEventAt = System.currentTimeMillis()
            batch.inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (ok) {
                batch.completed.incrementAndGet()
                batch.completedBytes.addAndGet(transfer.totalBytes)
                if (transfer.type == MegaTransfer.TYPE_DOWNLOAD && sinkId == null) remember(transfer)
            } else if (!batch.cancelled) {
                batch.failed.incrementAndGet()
                Log.w(TAG, "Transfer failed: ${transfer.fileName}: ${e.errorString} (${e.errorCode})")
            }
            dirty = true
            pumpSignal.trySend(Unit)
        }

        override fun onTransferTemporaryError(api: MegaApiJava, transfer: MegaTransfer, e: MegaError) = Unit

        override fun onTransferData(api: MegaApiJava, transfer: MegaTransfer, buffer: ByteArray): Boolean {
            val id = privateIdOf(transfer) ?: return false
            return privateSink.write(id, transfer.sinkPosition, buffer)
        }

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

        /** Notes where a video or song was saved, so playing it later reads that copy. */
        private fun remember(transfer: MegaTransfer) {
            val name = transfer.fileName ?: return
            val kind = dev.megaclient.sdk.FileKind.of(name)
            if (kind != dev.megaclient.sdk.FileKind.VIDEO && kind != dev.megaclient.sdk.FileKind.AUDIO) return
            val parent = transfer.parentPath ?: return
            val handle = transfer.nodeHandle
            val size = transfer.totalBytes
            // For a SAF folder the SDK reports "<folder URI>/<name>", which isn't a document URI:
            // look the file up in its folder instead, off the SDK thread.
            scope.launch(Dispatchers.IO) {
                val uri = if (FileWrapper.isPath(parent)) File(parent, name).path
                else FileWrapper.getFromUri(parent)?.getChildByName(name)
                if (uri != null) copies.put(handle, uri, size)
            }
        }

        private fun track(transfer: MegaTransfer) {
            val batch = batchOf(transfer) ?: return
            batch.lastEventAt = System.currentTimeMillis()
            live[transfer.tag] = LiveTransfer(
                batchId = batch.record.id,
                name = privateIdOf(transfer)?.let { privateFiles.byId(it)?.name } ?: transfer.fileName ?: "",
                isUpload = transfer.type == MegaTransfer.TYPE_UPLOAD,
                transferred = transfer.transferredBytes,
                total = transfer.totalBytes,
                bytesPerSecond = transfer.speed,
            )
            dirty = true
        }
    }

    init {
        // Register persisted batches before the SDK resumes its queue, so resumed transfers are
        // attributed to them. In-flight counts are reconciled once the session is ready. They're
        // encrypted, so this waits for the key; unconfined, it runs as the session sets the key,
        // before it starts signing in.
        scope.launch(Dispatchers.Unconfined) {
            crypto.awaitKey()
            for (record in store.loadAll()) {
                if (record.phase.isFinished) synchronized(finished) { finished += record } else active[record.id] = ActiveBatch(record)
            }
            dirty = true
            pumpSignal.trySend(Unit)
        }
        sdk.addTransferListener(listener)

        scope.launch {
            session.state.collect { state ->
                val nowReady = state == SessionState.Ready
                if (nowReady && !ready) onSessionReady()
                ready = nowReady
            }
        }
        scope.launch { pumpLoop() }
        scope.launch { publishLoop() }
    }

    fun upload(localPaths: List<String>, parentHandle: Long, temporarySources: Boolean = false): String {
        // A first guess; preparation replaces it with the document's display name.
        val title = when (localPaths.size) {
            1 -> localPaths[0].let { Uri.decode(it).substringAfterLast('/').substringAfterLast(':') }
            else -> "${localPaths.size} items"
        }
        return start(
            BatchRecord(
                id = UUID.randomUUID().toString(),
                kind = BatchKind.UPLOAD,
                title = title,
                sources = localPaths,
                target = parentHandle.toString(),
                temporarySources = temporarySources,
            ),
        )
    }

    fun download(handles: List<Long>, localDir: String, title: String, modifiedSince: Long? = null): String = start(
        BatchRecord(
            id = UUID.randomUUID().toString(),
            kind = BatchKind.DOWNLOAD,
            title = title,
            sources = handles.map { it.toString() },
            target = localDir,
            existingFiles = settings.existingFiles.value,
            modifiedSince = modifiedSince,
        ),
    )

    private fun start(record: BatchRecord): String {
        store.save(record)
        val batch = ActiveBatch(record)
        active[record.id] = batch
        dirty = true
        scope.launch { prepare(batch) }
        TransferService.start(context)
        return record.id
    }

    suspend fun cancel(id: String) {
        val batch = active[id] ?: return
        batch.cancelled = true
        batch.token.cancel()
        // Transfers resumed after a restart are not tied to this process's cancel token.
        runCatching {
            sdk.read {
                transfers.orEmpty().filter { it.appData == batch.appData }.forEach { cancelTransferByTag(it.tag) }
            }
        }
        pumpMutex.withLock { finish(batch, BatchPhase.CANCELLED, null) }
    }

    suspend fun setPaused(pause: Boolean) {
        sdk.call { pauseTransfers(pause, it) }
        paused = pause
        dirty = true
    }

    fun clearFinished() {
        synchronized(finished) {
            finished.forEach { store.delete(it.id) }
            finished.clear()
        }
        dirty = true
    }

    /** Called on sign-out: cancels everything and forgets all batches. */
    suspend fun clearAll() {
        active.values.toList().forEach { runCatching { cancel(it.record.id) } }
        synchronized(finished) { finished.clear() }
        active.clear()
        live.clear()
        store.clear()
        dirty = true
    }

    private suspend fun onSessionReady() {
        // The SDK puts its saved transfers back in its queue only once the file tree is current,
        // which comes after the session is ready. Counted before then, a batch looks empty and
        // is finished while its transfers carry on.
        withTimeoutOrNull(RESUME_WAIT_MS) { sdk.nodesCurrent.first { it } }
        paused = runCatching {
            sdk.read { areTransfersPaused(MegaTransfer.TYPE_DOWNLOAD) && areTransfersPaused(MegaTransfer.TYPE_UPLOAD) }
        }.getOrDefault(false)
        for (batch in active.values.toList()) {
            when (batch.record.phase) {
                BatchPhase.PREPARING -> scope.launch { prepare(batch) }
                BatchPhase.TRANSFERRING -> {
                    reconcile(batch)
                    resumeLocal(batch)
                }
                else -> Unit
            }
        }
        if (active.isNotEmpty()) TransferService.start(context)
        pumpSignal.trySend(Unit)
    }

    /**
     * Recomputes the in-flight count from the SDK's own queue (bounded by the window, so cheap),
     * then derives completions from the cursor. Fixes drift from callbacks missed across restarts.
     */
    private suspend fun reconcile(batch: ActiveBatch) {
        val queued = runCatching {
            sdk.read { transfers.orEmpty().count { it.appData == batch.appData && !it.isFinished } }
        }.getOrNull() ?: return
        batch.inFlight.set(queued + batch.local.size)
        val done = (batch.record.cursor - queued - batch.local.size - batch.failed.get()).coerceAtLeast(0)
        batch.completed.set(done)
        batch.lastEventAt = System.currentTimeMillis()
        dirty = true
    }

    // ---- Preparation ------------------------------------------------------------------------

    private suspend fun prepare(batch: ActiveBatch) {
        if (!batch.preparing.compareAndSet(false, true)) return
        session.awaitReady()
        if (batch.cancelled) return
        try {
            when (batch.record.kind) {
                BatchKind.UPLOAD -> prepareUpload(batch)
                BatchKind.DOWNLOAD -> prepareDownload(batch)
            }
            if (batch.cancelled) return
            batch.detail = null
            batch.record = batch.record.copy(phase = BatchPhase.TRANSFERRING, cursor = 0)
            store.save(batch.withCounters())
            dirty = true
            pumpSignal.trySend(Unit)
        } catch (e: Exception) {
            if (batch.cancelled) return
            Log.e(TAG, "Preparing ${batch.record.title} failed", e)
            pumpMutex.withLock { finish(batch, BatchPhase.FAILED, e.message ?: e.javaClass.simpleName) }
        }
    }

    private class PlanWriter(file: File, private val store: BatchStore) {
        private val out = file.bufferedWriter()
        var files = 0L
        var bytes = 0L

        fun add(entry: PlanEntry) {
            out.write(store.encodeEntry(entry))
            out.newLine()
            files++
            bytes += entry.size
        }

        fun close() = out.close()
    }

    private suspend fun prepareUpload(batch: ActiveBatch) = withContext(Dispatchers.IO) {
        val record = batch.record
        val rootParent = record.target.toLong()
        val plan = PlanWriter(store.planFile(record.id), store)
        try {
            // Sources are paths or content:// URIs of picked documents and folders; the SDK reads
            // both through FileWrapper, so they go into the plan as they are.
            val sources = record.sources.map { source ->
                FileWrapper.getFromUri(source) ?: throw IOException("Can't read $source")
            }
            sources.singleOrNull()?.let { batch.record = batch.record.copy(title = it.getName()) }
            var pendingDirs = ArrayList<Pair<FileWrapper, Long>>()
            for (source in sources) {
                if (source.isFolder()) {
                    pendingDirs += source to rootParent
                } else {
                    plan.add(PlanEntry(source.getUri(), rootParent.toString(), source.length(), record.temporarySources))
                }
            }
            // One directory level per round: create that level's remote folders concurrently
            // (the SDK batches queued requests into few server round trips), then list them.
            while (pendingDirs.isNotEmpty()) {
                ensureActive()
                if (batch.cancelled) return@withContext
                batch.detail = "Creating ${pendingDirs.size} folders · ${plan.files} files found"
                dirty = true
                val created = createRemoteFolders(pendingDirs)
                val next = ArrayList<Pair<FileWrapper, Long>>()
                for ((dir, handle) in created) {
                    // One query per folder lists every child with its type and size.
                    val children = dir.getChildrenWithMetadata() ?: continue
                    for (child in children.sortedBy { it.name }) {
                        if (FileWrapper.isPath(child.uri) && Files.isSymbolicLink(File(child.uri).toPath())) continue
                        if (child.isFolder) {
                            FileWrapper.getFromUri(child.uri)?.let { next += it to handle }
                        } else {
                            plan.add(PlanEntry(child.uri, handle.toString(), child.size))
                        }
                    }
                }
                pendingDirs = next
            }
        } finally {
            plan.close()
        }
        batch.record = batch.record.copy(totalFiles = plan.files, totalBytes = plan.bytes)
    }

    private suspend fun createRemoteFolders(dirs: List<Pair<FileWrapper, Long>>): List<Pair<FileWrapper, Long>> = coroutineScope {
        val parents = sdk.read { dirs.map { it.second }.distinct().associateWith { getNodeByHandle(it) } }
        dirs.map { (dir, parentHandle) ->
            async {
                folderCreation.withPermit {
                    val parent = parents[parentHandle] ?: throw IllegalStateException("Remote folder is gone")
                    dir to ensureRemoteFolder(parent, dir.getName())
                }
            }
        }.awaitAll()
    }

    /** Reuses an existing folder with the same name, so re-running a batch merges instead of duplicating. */
    private suspend fun ensureRemoteFolder(parent: MegaNode, name: String): Long {
        val existing = sdk.read { getChildNode(parent, name)?.takeIf { it.isFolder }?.handle }
        if (existing != null) return existing
        return sdk.request(start = { createFolder(name, parent, it) }) { it.nodeHandle }
    }

    private suspend fun prepareDownload(batch: ActiveBatch) = withContext(Dispatchers.IO) {
        val record = batch.record
        if (record.target == PRIVATE_TARGET) {
            if (!privateFiles.available.value) throw IOException("Private storage isn't ready yet. Try again once you're signed in.")
            planDownload(batch, PrivateDestination())
        } else {
            planDownload(batch, FolderDestination(record))
        }
    }

    /** Where a download's files go, for [planDownload]'s walk of the source tree. */
    private interface DownloadDestination<D> {
        val root: D
        /** The folder for the source folder [name] inside [parent]. */
        fun subfolder(parent: D, name: String?): D
        /** Whether [node] is already saved in [dir], so it is skipped. */
        fun has(dir: Lazy<D>, node: MegaNode): Boolean
        /** A plan entry's destination for a file in [dir]. */
        fun target(dir: D): String
    }

    /** A folder on the phone: the folder the user picked (a content:// tree URI), or a plain path. */
    private inner class FolderDestination(record: BatchRecord) : DownloadDestination<FileWrapper> {
        override val root: FileWrapper = run {
            if (FileWrapper.isPath(record.target)) File(record.target).mkdirs()
            FileWrapper.getFromUri(record.target)?.takeIf { it.isFolder() }
                ?: throw IOException("The download folder can't be opened. Pick it again in Settings.")
        }
        private val skipExisting = record.existingFiles == ExistingFileAction.SKIP
        // Files already in each local folder (name to size), listed once per folder when needed.
        private val localFiles = HashMap<String, Map<String, Long>>()

        override fun subfolder(parent: FileWrapper, name: String?): FileWrapper =
            parent.createChildFile(safeName(name), isFolder = true)?.takeIf { it.isFolder() }
                ?: throw IOException("Can't create the folder \"${safeName(name)}\" in ${parent.getName()}")

        // Same name and size counts as already downloaded. Checking here, rather than with the
        // SDK's fingerprint check, also catches copies whose modification time differs
        // (downloaded by another app, or copied from elsewhere).
        override fun has(dir: Lazy<FileWrapper>, node: MegaNode): Boolean {
            if (!skipExisting) return false
            val existing = localFiles.getOrPut(dir.value.getUri()) {
                dir.value.getChildrenWithMetadata().orEmpty().filter { !it.isFolder }.associate { it.name to it.size }
            }
            val name = node.name ?: ""
            return existing[name] == node.size || existing[safeName(name)] == node.size
        }

        override fun target(dir: FileWrapper): String = dir.getUri()
    }

    /** Private storage: folders are paths inside it, and entries name them as "private:a/b". */
    private inner class PrivateDestination : DownloadDestination<String> {
        override val root = ""
        override fun subfolder(parent: String, name: String?) =
            if (parent.isEmpty()) safeName(name) else "$parent/${safeName(name)}"
        override fun has(dir: Lazy<String>, node: MegaNode) = privateFiles.find(node.handle, node.size) != null
        override fun target(dir: String) = PRIVATE_TARGET + dir
    }

    /**
     * Walks a download's sources into its plan file, one line per file to fetch, skipping files
     * the destination already has and, with a date filter, files older than it.
     */
    private suspend fun <D> planDownload(batch: ActiveBatch, dest: DownloadDestination<D>) {
        val record = batch.record
        val plan = PlanWriter(store.planFile(record.id), store)
        val since = record.modifiedSince
        var skippedFiles = 0L
        var skippedBytes = 0L

        fun addFile(node: MegaNode, dir: Lazy<D>) {
            if (since != null && node.modificationTime < since) return
            if (dest.has(dir, node)) {
                skippedFiles++
                skippedBytes += node.size
                return
            }
            plan.add(PlanEntry(node.handle.toString(), dest.target(dir.value), node.size))
        }

        try {
            // Folders are made as the walk reaches them. With a date filter, a folder is only
            // made once something in it is downloaded, so folders with nothing recent don't
            // leave empty copies behind.
            val folders = ArrayDeque<Pair<Long, () -> D>>()
            val root = lazyOf(dest.root)
            for (source in record.sources) {
                val node = sdk.read { getNodeByHandle(source.toLong()) } ?: continue
                if (node.isFolder) {
                    folders += node.handle to { dest.subfolder(dest.root, node.name) }
                } else {
                    addFile(node, root)
                }
            }
            while (folders.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                if (batch.cancelled) return
                val (handle, makeDir) = folders.removeFirst()
                val dir = if (since != null) lazy(makeDir) else lazyOf(makeDir())
                var offset = 0L
                while (true) {
                    val page = sdk.read {
                        val filter = MegaSearchFilter.createInstance().apply { byLocationHandle(handle) }
                        getChildren(filter, MegaApiJava.ORDER_DEFAULT_ASC, null, MegaSearchPage.createInstance(offset, LIST_PAGE))
                    }
                    for (child in page) {
                        if (child.isFolder) {
                            folders += child.handle to { dest.subfolder(dir.value, child.name) }
                        } else {
                            addFile(child, dir)
                        }
                    }
                    if (page.size < LIST_PAGE) break
                    offset += LIST_PAGE
                }
                batch.detail = buildString {
                    append("Scanning · ${plan.files} files to download")
                    if (skippedFiles > 0) append(" · $skippedFiles already downloaded")
                }
                dirty = true
            }
        } finally {
            plan.close()
        }
        batch.record = batch.record.copy(
            totalFiles = plan.files,
            totalBytes = plan.bytes,
            skippedFiles = skippedFiles,
            skippedBytes = skippedBytes,
        )
    }

    // ---- Feeding the SDK --------------------------------------------------------------------

    private suspend fun pumpLoop() {
        while (true) {
            withTimeoutOrNull(PUMP_INTERVAL_MS) { pumpSignal.receive() }
            runCatching { pumpMutex.withLock { pumpOnce() } }
                .onFailure { Log.e(TAG, "Transfer pump failed", it) }
        }
    }

    private suspend fun pumpOnce() {
        if (!ready) return
        val now = System.currentTimeMillis()
        val transferring = active.values.filter { it.record.phase == BatchPhase.TRANSFERRING && !it.cancelled }

        var budget = MAX_IN_FLIGHT - active.values.sumOf { it.inFlight.get() }
        for (batch in transferring) {
            if (budget <= 0) break
            budget -= submit(batch, minOf(budget, CHUNK))
        }

        for (batch in transferring) {
            val record = batch.record
            if (record.cursor < record.totalFiles) continue
            if (batch.inFlight.get() > 0 && now - batch.lastEventAt > STALL_RECONCILE_MS) reconcile(batch)
            if (batch.inFlight.get() == 0) {
                val failed = batch.failed.get()
                val phase = if (failed > 0 && batch.completed.get() == 0L) BatchPhase.FAILED else BatchPhase.DONE
                finish(batch, phase, if (failed > 0) "$failed files failed" else null)
            }
        }

        if (now - lastPersist > PERSIST_INTERVAL_MS) {
            lastPersist = now
            withContext(Dispatchers.IO) { active.values.forEach { store.save(it.withCounters()) } }
        }
    }

    /** Hands up to [max] plan entries to the SDK. Returns how many were handed over. */
    private suspend fun submit(batch: ActiveBatch, max: Int): Int = withContext(Dispatchers.IO) {
        val reader = batch.reader ?: store.planFile(batch.record.id).bufferedReader().also { reader ->
            repeat(batch.record.cursor.toInt()) { reader.readLine() }
            batch.reader = reader
        }
        val entries = ArrayList<PlanEntry>(max)
        while (entries.size < max) {
            val line = reader.readLine() ?: break
            entries += store.decodeEntry(line)
        }
        if (entries.isEmpty()) return@withContext 0

        val upload = batch.record.kind == BatchKind.UPLOAD
        val handles = entries.map { (if (upload) it.dst else it.src).toLong() }.distinct()
        val nodes = sdk.read { handles.associateWith { getNodeByHandle(it) } }

        val api = sdk.api
        for (entry in entries) {
            val node = nodes[(if (upload) entry.dst else entry.src).toLong()]
            if (node == null) {
                batch.failed.incrementAndGet()
                continue
            }
            batch.inFlight.incrementAndGet()
            // Neither call takes the SDK lock: they push onto the SDK's main transfer queue.
            if (upload) {
                val options = MegaUploadOptions.createInstance().apply {
                    setAppData(batch.appData)
                    setIsSourceTemporary(entry.temporary)
                }
                api.startUpload(entry.src, node, batch.token, options)
            } else if (entry.dst.startsWith(PRIVATE_TARGET)) {
                startPrivate(batch, entry, node)
            } else {
                val local = runCatching { localSource(node.handle, node.size) }.getOrNull()
                if (local != null) {
                    copyLocal(batch, entry, node.name ?: "", node.handle, node.size, local)
                    continue
                }
                startDownload(batch, node, entry)
            }
        }
        batch.record = batch.record.copy(cursor = batch.record.cursor + entries.size)
        store.save(batch.withCounters())
        dirty = true
        entries.size
    }

    private fun startDownload(batch: ActiveBatch, node: MegaNode, entry: PlanEntry) {
                // The destination is a folder: a SAF document URI, or a path ending in a separator
                // (a legacy batch). The SDK names the file after the node.
                val (check, resolution) = when (batch.record.existingFiles) {
                    // Only files that differ get here; keep the local one and save a numbered copy.
                    ExistingFileAction.SKIP ->
                        MegaTransfer.COLLISION_CHECK_FINGERPRINT to MegaTransfer.COLLISION_RESOLUTION_NEW_WITH_N
                    ExistingFileAction.REPLACE ->
                        MegaTransfer.COLLISION_CHECK_FINGERPRINT to MegaTransfer.COLLISION_RESOLUTION_OVERWRITE
                    ExistingFileAction.KEEP_BOTH ->
                        MegaTransfer.COLLISION_CHECK_ASSUMEDIFFERENT to MegaTransfer.COLLISION_RESOLUTION_NEW_WITH_N
                }
                val folder = if (FileWrapper.isPath(entry.dst)) entry.dst.trimEnd('/') + "/" else entry.dst
                sdk.api.startDownload(node, folder, null, batch.appData, false, batch.token, check, resolution)
    }

    // ---- Copying from bytes already on the device ----------------------------------------------

    /** Restarts, after a restart of the app, the copies that were under way. */
    private suspend fun resumeLocal(batch: ActiveBatch) {
        for (entry in batch.local.values.toList()) {
            val node = sdk.read { getNodeByHandle(entry.src.toLong()) }
            if (entry.dst.startsWith(PRIVATE_TARGET)) {
                batch.local.remove(entry.src)
                if (node != null) {
                    startPrivate(batch, entry, node)
                } else {
                    batch.inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
                    batch.failed.incrementAndGet()
                }
                continue
            }
            val source = node?.let { runCatching { localSource(it.handle, it.size) }.getOrNull() }
            when {
                node == null -> {
                    batch.local.remove(entry.src)
                    batch.inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
                    batch.failed.incrementAndGet()
                }
                source != null -> copyLocal(batch, entry, node.name ?: "", node.handle, node.size, source)
                else -> {
                    // What was on the device is gone (the cache was cleared): download it all.
                    batch.local.remove(entry.src)
                    startDownload(batch, node, entry)
                }
            }
        }
        dirty = true
    }

    /**
     * Writes a download from [source] instead of having the SDK fetch it: only what isn't on the
     * device is fetched. The caller has counted it in flight.
     */
    private fun copyLocal(batch: ActiveBatch, entry: PlanEntry, name: String, handle: Long, size: Long, source: LocalSource) =
        appJob(batch, entry, name, size) { progress -> writeLocal(batch, entry, name, handle, size, source, progress) }

    /**
     * Runs a download the app does itself rather than the SDK: a copy from bytes on the device,
     * or a download into private storage. It shows in the live list as it goes and is counted in
     * the batch when it ends. The caller has counted it in flight.
     */
    private fun appJob(
        batch: ActiveBatch,
        entry: PlanEntry,
        name: String,
        size: Long,
        work: suspend (progress: (doneBytes: Long) -> Unit) -> Boolean,
    ) {
        batch.local[entry.src] = entry
        val tag = localTags.decrementAndGet()
        scope.launch(Dispatchers.IO) {
            var ok = false
            try {
                val started = System.currentTimeMillis()
                var shown = 0L
                localCopying.withPermit {
                    ok = work { done ->
                        val now = System.currentTimeMillis()
                        if (now - shown >= LIVE_UPDATE_MS || done >= size) {
                            shown = now
                            val elapsed = (now - started).coerceAtLeast(1)
                            live[tag] = LiveTransfer(batch.record.id, name, false, done, size, done * 1000 / elapsed)
                            batch.lastEventAt = now
                            dirty = true
                        }
                    }
                }
            } catch (e: Exception) {
                if (!batch.cancelled) Log.w(TAG, "Download failed: $name", e)
            } finally {
                live.remove(tag)
                batch.local.remove(entry.src)
                batch.lastEventAt = System.currentTimeMillis()
                batch.inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
                if (ok) {
                    batch.completed.incrementAndGet()
                    batch.completedBytes.addAndGet(size)
                } else if (!batch.cancelled) {
                    batch.failed.incrementAndGet()
                }
                dirty = true
                pumpSignal.trySend(Unit)
            }
        }
    }

    private suspend fun writeLocal(
        batch: ActiveBatch,
        entry: PlanEntry,
        name: String,
        handle: Long,
        size: Long,
        source: LocalSource,
        progress: (doneBytes: Long) -> Unit,
    ): Boolean {
        val dir = FileWrapper.getFromUri(entry.dst)?.takeIf { it.isFolder() }
            ?: throw IOException("The download folder can't be opened")
        val tempName = ".mcpart-$handle"
        dir.getChildByName(tempName)?.let { FileWrapper.getFromUri(it)?.deleteFile() }
        val temp = dir.createChildFile(tempName, isFolder = false) ?: throw IOException("Can't create $tempName")
        var saved = false
        try {
            val fd = temp.getFileDescriptor(true)?.takeIf { it >= 0 } ?: throw IOException("Can't write $tempName")
            var done = 0L
            ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(fd)).use { out ->
                source.open().use { input ->
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        if (batch.cancelled) return false
                        while (paused && !batch.cancelled) delay(PAUSE_POLL_MS)
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        progress(done)
                    }
                }
            }
            if (done != size) throw IOException("Copied $done of $size bytes")
            val replace = batch.record.existingFiles == ExistingFileAction.REPLACE
            val target = if (replace) safeName(name) else freeName(dir, safeName(name))
            val result = temp.renameOverwrite(dir.getUri(), target, replace) ?: throw IOException("Can't name the file $target")
            if (dev.megaclient.sdk.FileKind.of(name).let { it == dev.megaclient.sdk.FileKind.VIDEO || it == dev.megaclient.sdk.FileKind.AUDIO }) {
                copies.put(handle, result.getUri(), size)
            }
            saved = true
            return true
        } finally {
            if (!saved) temp.deleteFile()
        }
    }

    /**
     * Downloads [node] into private storage, encrypted as it arrives (see PrivateSink): copied
     * from the device if it's there, otherwise through the SDK's transfer queue like any other
     * download. The caller has counted it in flight.
     */
    private fun startPrivate(batch: ActiveBatch, entry: PlanEntry, node: MegaNode) {
        val name = node.name ?: ""
        val folder = privateFiles.sinkFolder()
        if (folder == null) {
            Log.w(TAG, "Private storage is locked; not downloading $name")
            batch.inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
            batch.failed.incrementAndGet()
            dirty = true
            return
        }
        val stored = privateFiles.begin(node.handle, name, node.size, node.modificationTime, entry.dst.removePrefix(PRIVATE_TARGET))
        val source = runCatching { localSource(node.handle, node.size) }.getOrNull()
        if (source != null) {
            appJob(batch, entry, name, node.size) { report ->
                privateSink.copy(stored, source.open(), object : dev.megaclient.privatefiles.PrivateSink.Control {
                    override val cancelled get() = batch.cancelled
                    override val paused get() = this@TransferEngine.paused
                    override fun progress(doneBytes: Long) = report(doneBytes)
                })
            }
            return
        }
        // The SDK hands the bytes to privateSink (see the listener) instead of writing a file;
        // the file is named by the entry, so they go to the right one even after a restart.
        sdk.api.startDownload(
            node, folder, stored.id, batch.appData, false, batch.token,
            MegaTransfer.COLLISION_CHECK_ASSUMEDIFFERENT, MegaTransfer.COLLISION_RESOLUTION_OVERWRITE,
        )
    }

    /** The private entry a download into private storage is for, or null for any other transfer. */
    private fun privateIdOf(transfer: MegaTransfer): String? {
        if (transfer.type != MegaTransfer.TYPE_DOWNLOAD) return null
        val file = File(transfer.path ?: return null)
        return file.name.takeIf { file.parentFile?.name == dev.megaclient.privatefiles.PrivateFiles.SINK_FOLDER }
    }

    /** [name], or "name (1).ext" and so on if a file by that name is already there. */
    private fun freeName(dir: FileWrapper, name: String): String {
        if (dir.getChildByName(name) == null) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        var n = 1
        while (dir.getChildByName("$base ($n)$ext") != null) n++
        return "$base ($n)$ext"
    }

    /**
     * Gives back the lasting read access the picker granted for an upload's documents, unless
     * another batch still reads them or they are the download folder.
     */
    private fun releaseGrants(record: BatchRecord) {
        if (record.kind != BatchKind.UPLOAD) return
        val inUse = active.values.flatMapTo(HashSet()) { it.record.sources }
        settings.downloadFolder.value?.let { inUse += it }
        for (source in record.sources) {
            if (FileWrapper.isPath(source) || source in inUse) continue
            runCatching {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(source), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    /** Caller holds [pumpMutex]. */
    private fun finish(batch: ActiveBatch, phase: BatchPhase, error: String?) {
        if (active.remove(batch.record.id) == null) return
        runCatching { batch.reader?.close() }
        val record = batch.withCounters().copy(phase = phase, error = error, finishedAt = System.currentTimeMillis())
        store.save(record)
        store.planFile(record.id).delete()
        releaseGrants(record)
        synchronized(finished) {
            finished += record
            while (finished.size > MAX_HISTORY) store.delete(finished.removeAt(0).id)
        }
        live.values.removeIf { it.batchId == record.id }
        dirty = true
    }

    private fun batchOf(transfer: MegaTransfer): ActiveBatch? {
        val appData = transfer.appData ?: return null
        if (!appData.startsWith(APP_DATA_PREFIX)) return null
        return active[appData.substring(APP_DATA_PREFIX.length)]
    }

    // ---- Publishing -------------------------------------------------------------------------

    private suspend fun publishLoop() {
        while (true) {
            delay(PUBLISH_INTERVAL_MS)
            if (!dirty) continue
            dirty = false
            _snapshot.value = buildSnapshot()
        }
    }

    private fun buildSnapshot(): TransfersSnapshot {
        val liveList = live.entries.map { (tag, t) -> tag to t }
        val liveByBatch = liveList.groupBy { it.second.batchId }
        val running = active.values.sortedBy { it.record.createdAt }.map { batch ->
            val record = batch.record
            val batchLive = liveByBatch[record.id].orEmpty()
            BatchView(
                id = record.id,
                kind = record.kind,
                title = record.title,
                phase = record.phase,
                detail = batch.detail,
                totalFiles = record.totalFiles,
                doneFiles = batch.completed.get(),
                failedFiles = batch.failed.get(),
                skippedFiles = record.skippedFiles,
                totalBytes = record.totalBytes,
                doneBytes = batch.completedBytes.get() + batchLive.sumOf { it.second.transferred },
                bytesPerSecond = batchLive.sumOf { it.second.bytesPerSecond },
                error = record.error,
                isPrivate = record.kind == BatchKind.DOWNLOAD && record.target == PRIVATE_TARGET,
            )
        }
        val done = synchronized(finished) { finished.toList() }.asReversed().map { record ->
            BatchView(
                id = record.id,
                kind = record.kind,
                title = record.title,
                phase = record.phase,
                detail = null,
                totalFiles = record.totalFiles,
                doneFiles = record.completedFiles,
                failedFiles = record.failedFiles,
                skippedFiles = record.skippedFiles,
                totalBytes = record.totalBytes,
                doneBytes = record.completedBytes,
                bytesPerSecond = 0,
                error = record.error,
            )
        }
        val liveViews = liveList
            .filter { it.second.transferred > 0 || it.second.bytesPerSecond > 0 }
            .sortedByDescending { it.second.bytesPerSecond }
            .take(MAX_LIVE_SHOWN)
            .map { (tag, t) -> LiveTransferView(tag, t.name, t.isUpload, t.transferred, t.total, t.bytesPerSecond) }
        return TransfersSnapshot(batches = running + done, live = liveViews, paused = paused)
    }

    companion object {
        private const val TAG = "TransferEngine"
        private const val APP_DATA_PREFIX = "mc:"

        /** A download's target for private storage instead of a folder on the phone. */
        const val PRIVATE_TARGET = "private:"

        /** Unfinished SDK transfers allowed at once across all batches. */
        const val MAX_IN_FLIGHT = 300
        private const val CHUNK = 100
        private const val LIST_PAGE = 1000L
        private const val FOLDER_CREATE_CONCURRENCY = 32
        private const val PUMP_INTERVAL_MS = 1000L
        private const val PUBLISH_INTERVAL_MS = 300L
        private const val PERSIST_INTERVAL_MS = 2000L
        private const val STALL_RECONCILE_MS = 15_000L
        private const val MAX_HISTORY = 50
        private const val MAX_LIVE_SHOWN = 20
        private const val LOCAL_COPY_CONCURRENCY = 3
        private const val RESUME_WAIT_MS = 60_000L
        private const val COPY_BUFFER = 256 * 1024
        private const val LIVE_UPDATE_MS = 250L
        private const val PAUSE_POLL_MS = 500L

        fun safeName(name: String?): String =
            (name ?: "unnamed").replace(Regex("[\\\\/:*?\"<>|\\u0000]"), "_").ifBlank { "unnamed" }
    }
}
