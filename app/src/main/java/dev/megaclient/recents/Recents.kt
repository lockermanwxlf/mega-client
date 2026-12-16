package dev.megaclient.recents

import android.util.Log
import dev.megaclient.notes.NoteToSelf
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.NodeRow
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.sdk.toRow
import dev.megaclient.session.SessionManager
import dev.megaclient.session.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

/** Files added or updated together in one folder, as MEGA's Recents groups them. */
@Serializable
data class RecentBucket(
    val id: String,
    /** Seconds. */
    val timestamp: Long,
    val parent: Long,
    val parentName: String,
    val isMedia: Boolean,
    val isUpdate: Boolean,
    val files: List<NodeRow>,
)

data class RecentsState(
    val buckets: List<RecentBucket> = emptyList(),
    val fromCache: Boolean = false,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
)

/**
 * Recent files: across the whole drive ([all]), and under folders the user made tabs for
 * ([folder]). Each feed keeps its last result on disk so Home draws at once on cold start, and
 * reloads when the session becomes ready and after node changes.
 */
class Recents(
    private val sdk: SdkGateway,
    private val session: SessionManager,
    private val scope: CoroutineScope,
    private val dir: File,
    private val crypto: dev.megaclient.crypto.CacheCrypto,
) {
    init {
        dir.mkdirs()
        // Saved before they were encrypted.
        dir.listFiles { f -> !f.name.endsWith(".mcs") }?.forEach { it.delete() }
    }

    /**
     * Recently added and updated files across the whole drive (MegaApi.getRecentActions), grouped
     * into buckets per folder and time. The SDK works this out from its local node cache, so it
     * costs no network round trip.
     */
    val all = RecentsFeed(sdk, session, scope, File(dir, "recents.mcs"), crypto, ::fetchAll)

    private val folders = mutableMapOf<Long, RecentsFeed>()

    /**
     * The newest files anywhere under [handle], grouped like [all]. Not limited to the last 30
     * days: a folder that changes rarely still shows its latest files.
     */
    fun folder(handle: Long): RecentsFeed = synchronized(folders) {
        folders.getOrPut(handle) {
            RecentsFeed(sdk, session, scope, File(dir, "folder-$handle.mcs"), crypto) { fetchFolder(handle) }
        }
    }

    /** Drops a folder's feed and its saved result, when its tab is removed. */
    fun forget(handle: Long) {
        synchronized(folders) { folders.remove(handle) }?.close()
        File(dir, "folder-$handle.mcs").delete()
    }

    fun clear() {
        all.clear()
        synchronized(folders) { folders.values.toList().also { folders.clear() } }.forEach { it.close() }
        dir.listFiles()?.forEach { it.delete() }
    }

    private suspend fun fetchAll(): List<RecentBucket> {
        data class Raw(val id: String, val time: Long, val parent: Long, val media: Boolean, val update: Boolean, val files: List<NodeRow>)

        // The bucket list is only valid inside the callback: copy it out there.
        val raw = sdk.request(start = { getRecentActionsAsync(DAYS, MAX_NODES, it) }) { request ->
            val list = request.recentActions ?: return@request emptyList()
            (0 until list.size()).map { i ->
                val bucket = list.get(i)
                val nodes = bucket.nodes
                Raw(
                    id = bucket.id ?: "${bucket.parentHandle}-${bucket.timestamp}",
                    time = bucket.timestamp,
                    parent = bucket.parentHandle,
                    media = bucket.isMedia,
                    update = bucket.isUpdate,
                    files = (0 until (nodes?.size() ?: 0)).map { nodes.get(it).toRow() },
                )
            }
        }
        val parents = raw.map { it.parent }.distinct()
        val names = sdk.read { parents.associateWith { getNodeByHandle(it)?.name ?: "" } }
        return raw.mapNotNull { bucket ->
            val files = bucket.files.filterNot { NoteToSelf.isTextNoteName(it.name) }
            if (files.isEmpty()) return@mapNotNull null
            RecentBucket(
                id = bucket.id,
                timestamp = bucket.time,
                parent = bucket.parent,
                parentName = names[bucket.parent].orEmpty(),
                isMedia = bucket.media,
                isUpdate = bucket.update,
                files = files,
            )
        }
    }

    private suspend fun fetchFolder(handle: Long): List<RecentBucket> {
        // Newest files first, from the whole subtree (search is recursive under the location).
        val files = sdk.read {
            val filter = MegaSearchFilter.createInstance().apply {
                byLocationHandle(handle)
                byNodeType(MegaNode.TYPE_FILE)
            }
            search(filter, MegaApiJava.ORDER_CREATION_DESC, null, MegaSearchPage.createInstance(0, MAX_NODES))
                .map { it.toRow() to it.parentHandle }
        }.filterNot { NoteToSelf.isTextNoteName(it.first.name) }

        // Group like MEGA's Recents: one folder, photos/videos apart from other files, added
        // within a few hours of the bucket's newest file.
        val buckets = mutableListOf<MutableList<Pair<NodeRow, Long>>>()
        val open = mutableMapOf<Pair<Long, Boolean>, MutableList<Pair<NodeRow, Long>>>()
        for (entry in files) {
            val (row, parent) = entry
            val key = parent to row.isMedia
            val bucket = open[key]
            if (bucket != null && bucket.first().first.created - row.created <= BUCKET_WINDOW_S) {
                bucket += entry
            } else {
                open[key] = mutableListOf(entry).also { buckets += it }
            }
        }
        val parents = buckets.map { it.first().second }.distinct()
        val names = sdk.read { parents.associateWith { getNodeByHandle(it)?.name ?: "" } }
        return buckets.map { bucket ->
            val (newest, parent) = bucket.first()
            RecentBucket(
                id = "$parent-${newest.created}-${newest.isMedia}",
                timestamp = newest.created,
                parent = parent,
                parentName = names[parent].orEmpty(),
                isMedia = newest.isMedia,
                isUpdate = false,
                files = bucket.map { it.first },
            )
        }
    }

    private val NodeRow.isMedia get() = kind == FileKind.IMAGE || kind == FileKind.VIDEO

    private companion object {
        const val DAYS = 30L
        const val MAX_NODES = 500L
        const val BUCKET_WINDOW_S = 6 * 60 * 60L
    }
}

/** One list of recent-file buckets: loads with [fetch], keeps the last result in [file]. */
class RecentsFeed(
    private val sdk: SdkGateway,
    private val session: SessionManager,
    parentScope: CoroutineScope,
    private val file: File,
    private val crypto: dev.megaclient.crypto.CacheCrypto,
    private val fetch: suspend () -> List<RecentBucket>,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val _state = MutableStateFlow(RecentsState())
    val state: StateFlow<RecentsState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var loadJob: Job? = null

    init {
        scope.launch { loadSnapshot() }
        scope.launch {
            session.state.collect { if (it == SessionState.Ready) reload() }
        }
        scope.launch {
            sdk.nodeChanges.collect { changes.trySend(Unit) }
        }
        // Large uploads change nodes constantly: recompute at most every few seconds.
        scope.launch {
            for (signal in changes) {
                delay(CHANGE_DELAY_MS)
                if (session.state.value == SessionState.Ready) reload()
            }
        }
    }

    fun refresh() {
        if (session.state.value == SessionState.Ready) reload()
    }

    fun clear() {
        loadJob?.cancel()
        _state.value = RecentsState()
        file.delete()
    }

    /** Stops this feed for good. */
    fun close() = scope.cancel()

    private fun reload() {
        loadJob?.cancel()
        loadJob = scope.launch {
            _state.update { it.copy(loading = true, error = null) }
            runCatching { fetch() }
                .onSuccess { buckets ->
                    _state.value = RecentsState(buckets = buckets, loaded = true)
                    save(buckets)
                }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Couldn't load recents", e)
                    _state.update { it.copy(loading = false, error = e.message ?: "Couldn't load recent files") }
                }
        }
    }

    private suspend fun loadSnapshot() = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext
        crypto.awaitKey()
        val text = crypto.readText(file) ?: return@withContext
        val buckets = runCatching { json.decodeFromString<List<RecentBucket>>(text) }.getOrNull() ?: return@withContext
        _state.update { if (it.loaded || it.buckets.isNotEmpty()) it else it.copy(buckets = buckets, fromCache = true) }
    }

    private suspend fun save(buckets: List<RecentBucket>) = withContext(Dispatchers.IO) {
        crypto.writeText(file, json.encodeToString(buckets.take(SNAPSHOT_BUCKETS)))
    }

    private companion object {
        const val TAG = "Recents"
        const val SNAPSHOT_BUCKETS = 60
        const val CHANGE_DELAY_MS = 3_000L
    }
}
