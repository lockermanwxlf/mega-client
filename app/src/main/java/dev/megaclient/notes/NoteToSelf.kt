package dev.megaclient.notes

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.session.SessionManager
import dev.megaclient.session.SessionState
import dev.megaclient.transfers.TransferEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage
import nz.mega.sdk.MegaUploadOptions
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One message in Note to self: a text note or a file, both stored in the notes folder. */
@Serializable
data class Note(
    val handle: Long,
    val name: String,
    /** When it was sent (the node's creation time), in seconds. */
    val created: Long,
    val size: Long,
    val isText: Boolean,
    val hasThumbnail: Boolean,
) {
    val kind: FileKind get() = FileKind.of(name)
}

/** A message that hasn't reached the drive yet. */
data class PendingNote(
    val id: String,
    val created: Long,
    val text: String? = null,
    /** File uploads: the transfer batch, for progress, and a title for the bubble. */
    val batchId: String? = null,
    val title: String? = null,
    val failed: Boolean = false,
)

data class NotesState(
    val folder: Long? = null,
    /** Newest first. */
    val notes: List<Note> = emptyList(),
    /** Newest first; shown after (below) [notes]. */
    val pending: List<PendingNote> = emptyList(),
    val fromCache: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val endReached: Boolean = false,
    val error: String? = null,
)

/**
 * Note to self, built on the drive instead of MEGA's chat (whose library isn't open source).
 *
 * Messages live in a "Note to self" folder at the top of the cloud drive. A text message is a
 * small text file named note-<time>.txt; a file message is the uploaded file itself. So notes sync
 * to every device, show up in the drive tree, and need nothing but the SDK. Message order is
 * the files' creation time. Texts are cached on the device by handle (notes never change), so
 * each is downloaded at most once.
 */
class NoteToSelf(
    context: Context,
    private val sdk: SdkGateway,
    private val session: SessionManager,
    private val transfers: TransferEngine,
    private val scope: CoroutineScope,
    /** Cached note text and the list are encrypted with this. */
    private val crypto: dev.megaclient.crypto.CacheCrypto,
) {
    private val _state = MutableStateFlow(NotesState())
    val state: StateFlow<NotesState> = _state.asStateFlow()

    private val dir = File(context.filesDir, "notes").apply { mkdirs() }
    private val textDir = File(dir, "text").apply { mkdirs() }
    private val outbox = File(context.cacheDir, "notes-outbox").apply { mkdirs() }
    private val snapshotFile = File(dir, "list.mcs")
    private val json = Json { ignoreUnknownKeys = true }
    private val folderLock = Mutex()
    private val textLoads = ConcurrentHashMap<Long, Mutex>()
    private var loadJob: Job? = null

    init {
        // Saved before they were encrypted.
        File(dir, "list.json").delete()
        outbox.listFiles { f -> !f.name.endsWith(".mcs") }?.forEach { it.delete() }
        textDir.listFiles { f -> !f.name.endsWith(".mcs") }?.forEach { it.delete() }
        scope.launch { loadSnapshot() }
        // Every time the session becomes ready (startup, or signing in again), load the folder.
        scope.launch {
            session.state.collect { state ->
                if (state == SessionState.Ready) reload(keepCount = false)
            }
        }
        scope.launch {
            sdk.nodeChanges.collect { batch ->
                if (session.state.value != SessionState.Ready) return@collect
                val folder = _state.value.folder
                val shown = _state.value.notes.mapTo(HashSet()) { it.handle }
                val touched = batch.fullReload ||
                    (folder != null && (folder in batch.parents || folder in batch.handles)) ||
                    batch.handles.any { it in shown } ||
                    // Not created yet: watch the drive's top level for it appearing.
                    (folder == null && session.rootHandle.value in batch.parents)
                if (touched) reload(keepCount = true)
            }
        }
    }

    fun refresh() {
        if (session.state.value == SessionState.Ready) reload(keepCount = false)
    }

    /** Sends a text note. It shows at once as pending, and stays there marked failed on error. */
    fun send(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val pending = PendingNote(id = UUID.randomUUID().toString(), created = now(), text = body)
        _state.update { it.copy(pending = listOf(pending) + it.pending) }
        scope.launch { deliver(pending) }
    }

    fun retry(id: String) {
        val pending = _state.value.pending.firstOrNull { it.id == id && it.failed && it.text != null } ?: return
        val again = pending.copy(failed = false)
        _state.update { s -> s.copy(pending = s.pending.map { if (it.id == id) again else it }) }
        scope.launch { deliver(again) }
    }

    fun discard(id: String) {
        _state.update { s -> s.copy(pending = s.pending.filterNot { it.id == id }) }
    }

    /** Uploads picked documents into the notes folder through the transfer engine. */
    fun sendFiles(uris: List<Uri>, titleOf: (Uri) -> String) {
        if (uris.isEmpty()) return
        scope.launch {
            val folder = runCatching { folder(create = true) }.getOrNull()
            if (folder == null) {
                _state.update { it.copy(error = "Couldn't create the Note to self folder") }
                return@launch
            }
            val batchId = transfers.upload(uris.map { it.toString() }, folder.handle)
            val title = if (uris.size == 1) titleOf(uris[0]) else "${uris.size} files"
            val pending = PendingNote(id = batchId, created = now(), batchId = batchId, title = title)
            _state.update { it.copy(pending = listOf(pending) + it.pending) }
            // The batch's files show up as notes as they finish; the placeholder goes when it ends.
            transfers.snapshot.first { snapshot ->
                val batch = snapshot.batches.firstOrNull { it.id == batchId }
                batch == null || batch.phase.isFinished
            }
            discard(batchId)
            reload(keepCount = true)
        }
    }

    /** Moves a note to the rubbish bin. */
    suspend fun delete(handle: Long) {
        val (node, rubbish) = sdk.read { getNodeByHandle(handle) to rubbishNode }
        if (node == null || rubbish == null) return
        sdk.call { moveNode(node, rubbish, it) }
        _state.update { s -> s.copy(notes = s.notes.filterNot { it.handle == handle }) }
        textFile(handle).delete()
    }

    private fun textFile(handle: Long) = File(textDir, "$handle.mcs")

    /** The text of a text note: from the device cache, or downloaded once. */
    suspend fun text(handle: Long): String? {
        val cached = textFile(handle)
        crypto.readText(cached)?.let { return it }
        return textLoads.getOrPut(handle) { Mutex() }.withLock {
            crypto.readText(cached)?.let { return@withLock it }
            runCatching {
                val size = sdk.read { getNodeByHandle(handle) }?.size ?: return@withLock null
                // Streamed into memory, so it's only ever on the device encrypted.
                val text = withContext(Dispatchers.IO) { readStreamed(handle, size) }
                crypto.writeText(cached, text)
                text
            }.onFailure { Log.w(TAG, "Couldn't load note $handle", it) }.getOrNull()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun readStreamed(handle: Long, size: Long): String {
        val source = dev.megaclient.sdk.MegaStreamDataSource(sdk, null)
        val spec = androidx.media3.datasource.DataSpec(dev.megaclient.sdk.MegaStreamDataSource.uriFor(handle))
        if (size == 0L) return ""
        val bytes = ByteArray(size.toInt())
        androidx.media3.datasource.DataSourceInputStream(source, spec).use { input ->
            var at = 0
            while (at < bytes.size) {
                val n = input.read(bytes, at, bytes.size - at)
                if (n < 0) throw java.io.IOException("The note ended early")
                at += n
            }
        }
        return bytes.toString(Charsets.UTF_8)
    }

    fun cachedText(handle: Long): String? = crypto.readText(textFile(handle))

    fun loadMore() {
        val current = _state.value
        val folder = current.folder ?: return
        if (current.loading || current.loadingMore || current.endReached || current.fromCache) return
        loadJob = scope.launch {
            _state.update { it.copy(loadingMore = true) }
            runCatching { page(folder, current.notes.size.toLong(), PAGE_SIZE) }
                .onSuccess { page ->
                    _state.update {
                        it.copy(notes = it.notes + page, loadingMore = false, endReached = page.size < PAGE_SIZE)
                    }
                }
                .onFailure { e -> _state.update { it.copy(loadingMore = false, error = e.message) } }
        }
    }

    fun clear() {
        loadJob?.cancel()
        _state.value = NotesState()
        dir.deleteRecursively()
        dir.mkdirs()
        textDir.mkdirs()
    }

    // ---- Internals -------------------------------------------------------------------------

    private suspend fun deliver(pending: PendingNote) {
        val text = pending.text ?: return
        try {
            val folder = folder(create = true) ?: error("no folder")
            val name = "note-${STAMP.get()!!.format(Date())}.txt"
            // Kept encrypted; the SDK reads it through SealedSource, decrypted as it reads.
            val file = File(outbox, "${pending.id}.mcs")
            if (!crypto.writeText(file, text)) error("The app is locked")
            val handle = sdk.transfer {
                val options = MegaUploadOptions.createInstance().apply {
                    setFileName(name)
                    setMtime(pending.created)
                    // The SDK deletes the outbox file once it's uploaded.
                    setIsSourceTemporary(true)
                }
                startUpload(dev.megaclient.crypto.SealedSource.uriFor(file), folder, null, options, it)
            }
            // We know the text already: cache it so it never needs downloading.
            crypto.writeText(textFile(handle), text)
            discard(pending.id)
            reload(keepCount = true)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't send a note", e)
            _state.update { s -> s.copy(pending = s.pending.map { if (it.id == pending.id) it.copy(failed = true) else it }) }
        }
    }

    /** The notes folder at the top of the cloud drive; created on first use if [create]. */
    private suspend fun folder(create: Boolean): MegaNode? = folderLock.withLock {
        val (root, existing) = sdk.read {
            val root = rootNode
            root to root?.let { getChildNode(it, FOLDER_NAME) }?.takeIf { it.isFolder }
        }
        if (existing != null || !create || root == null) return@withLock existing
        val handle = sdk.request(start = { createFolder(FOLDER_NAME, root, it) }) { it.nodeHandle }
        sdk.read { getNodeByHandle(handle) }
    }

    private fun reload(keepCount: Boolean) {
        loadJob?.cancel()
        loadJob = scope.launch {
            _state.update { it.copy(loading = true, error = null) }
            runCatching {
                val folder = folder(create = false)
                if (folder == null) {
                    null to emptyList()
                } else {
                    val size = if (keepCount) maxOf(PAGE_SIZE, _state.value.notes.size) else PAGE_SIZE
                    folder.handle to page(folder.handle, 0, size)
                }
            }.onSuccess { (folder, notes) ->
                _state.update {
                    it.copy(
                        folder = folder,
                        notes = notes,
                        fromCache = false,
                        loading = false,
                        endReached = notes.size < maxOf(PAGE_SIZE, it.notes.size),
                    )
                }
                saveSnapshot(notes)
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    private suspend fun page(folder: Long, offset: Long, size: Int): List<Note> = sdk.read {
        val filter = MegaSearchFilter.createInstance().apply { byLocationHandle(folder) }
        getChildren(filter, MegaApiJava.ORDER_CREATION_DESC, null, MegaSearchPage.createInstance(offset, size.toLong()))
            .filter { it.isFile }
            .map { node ->
                val name = node.name ?: ""
                Note(
                    handle = node.handle,
                    name = name,
                    created = node.creationTime,
                    size = node.size,
                    isText = isTextNoteName(name) && node.size <= MAX_TEXT_BYTES,
                    hasThumbnail = node.hasThumbnail(),
                )
            }
    }

    private suspend fun loadSnapshot() = withContext(Dispatchers.IO) {
        if (!snapshotFile.exists()) return@withContext
        crypto.awaitKey()
        val text = crypto.readText(snapshotFile) ?: return@withContext
        val notes = runCatching { json.decodeFromString<List<Note>>(text) }.getOrNull() ?: return@withContext
        _state.update { if (it.notes.isEmpty() && !it.loading) it.copy(notes = notes, fromCache = true) else it }
    }

    private suspend fun saveSnapshot(notes: List<Note>) = withContext(Dispatchers.IO) {
        crypto.writeText(snapshotFile, json.encodeToString(notes.take(SNAPSHOT_SIZE)))
    }

    private fun now() = System.currentTimeMillis() / 1000

    companion object {
        const val FOLDER_NAME = "Note to self"

        /** Whether a file name is one of our text notes (note-<time>.txt). */
        fun isTextNoteName(name: String) = TEXT_NAME.matches(name)
        private const val TAG = "NoteToSelf"
        private const val PAGE_SIZE = 100
        private const val SNAPSHOT_SIZE = 100
        private const val MAX_TEXT_BYTES = 256 * 1024L
        private val TEXT_NAME = Regex("""note-\d{8}-\d{6}-\d{3}\.txt""")
        private val STAMP = ThreadLocal.withInitial { SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US) }
    }
}
