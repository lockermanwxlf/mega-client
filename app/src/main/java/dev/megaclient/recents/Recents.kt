package dev.megaclient.recents

import android.util.Log
import dev.megaclient.notes.NoteToSelf
import dev.megaclient.sdk.NodeRow
import dev.megaclient.sdk.SdkGateway
import dev.megaclient.sdk.toRow
import dev.megaclient.session.SessionManager
import dev.megaclient.session.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * Recently added and updated files across the whole drive (MegaApi.getRecentActions), grouped
 * into buckets per folder and time. The SDK works this out from its local node cache, so it
 * costs no network round trip. The last result is saved so Home draws at once on cold start.
 */
class Recents(
    private val sdk: SdkGateway,
    private val session: SessionManager,
    private val scope: CoroutineScope,
    dir: File,
) {
    private val _state = MutableStateFlow(RecentsState())
    val state: StateFlow<RecentsState> = _state.asStateFlow()

    private val file = File(dir.apply { mkdirs() }, "recents.json")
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

    private suspend fun fetch(): List<RecentBucket> {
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
            // Text messages from Note to self aren't "recent files" to anyone.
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

    private suspend fun loadSnapshot() = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext
        val buckets = runCatching { json.decodeFromString<List<RecentBucket>>(file.readText()) }.getOrNull() ?: return@withContext
        _state.update { if (it.loaded || it.buckets.isNotEmpty()) it else it.copy(buckets = buckets, fromCache = true) }
    }

    private suspend fun save(buckets: List<RecentBucket>) = withContext(Dispatchers.IO) {
        val tmp = File(file.parentFile, "recents.json.tmp")
        tmp.writeText(json.encodeToString(buckets.take(SNAPSHOT_BUCKETS)))
        tmp.renameTo(file)
    }

    private companion object {
        const val TAG = "Recents"
        const val DAYS = 30L
        const val MAX_NODES = 500L
        const val SNAPSHOT_BUCKETS = 60
        const val CHANGE_DELAY_MS = 3_000L
    }
}
