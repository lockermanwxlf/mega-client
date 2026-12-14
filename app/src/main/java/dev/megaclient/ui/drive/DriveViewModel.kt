package dev.megaclient.ui.drive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.megaclient.AppGraph
import dev.megaclient.sdk.NodeRow
import dev.megaclient.sdk.toRow
import dev.megaclient.session.SessionState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.megaclient.settings.SortField
import dev.megaclient.settings.SortOrder
import nz.mega.sdk.MegaCancelToken
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

data class DriveUiState(
    val folderHandle: Long? = null,
    val title: String = "",
    val isRoot: Boolean = false,
    val rows: List<NodeRow> = emptyList(),
    /** Rows come from the saved snapshot and have not been refreshed from the SDK yet. */
    val fromCache: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val endReached: Boolean = false,
    val error: String? = null,
)

/**
 * One folder listing. Shows the saved snapshot immediately, then loads live pages from the SDK
 * once the session is ready. Pages are fetched on demand and each load can be cancelled, so a
 * folder with 100k entries costs the same to open as one with 100.
 */
class DriveViewModel(private val graph: AppGraph, requestedHandle: Long) : ViewModel() {

    private val isRoot = requestedHandle == ROOT
    private val _state = MutableStateFlow(DriveUiState(isRoot = isRoot, title = if (isRoot) ROOT_TITLE else ""))
    val state: StateFlow<DriveUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var cancelToken: MegaCancelToken? = null

    init {
        viewModelScope.launch {
            val handle = if (isRoot) graph.session.rootHandle.value else requestedHandle
            if (handle != null) showSnapshot(handle)
        }
        viewModelScope.launch {
            graph.session.awaitReady()
            val handle = if (isRoot) graph.session.rootHandle.filterNotNull().first() else requestedHandle
            _state.update { it.copy(folderHandle = handle) }
            if (!isRoot) {
                val title = graph.sdk.read { getNodeByHandle(handle)?.name }
                _state.update { it.copy(title = title ?: it.title) }
            }
            reload(keepLoadedCount = false)
        }
        viewModelScope.launch {
            // A new sort order reloads the listing (the first value is the current one: skip it).
            graph.settings.sortOrder.drop(1).collect {
                _state.update { state -> state.copy(rows = state.rows.sortedWith(rowComparator(it))) }
                if (graph.session.state.value == SessionState.Ready) reload(keepLoadedCount = true)
            }
        }
        viewModelScope.launch {
            graph.sdk.nodeChanges.collect { batch ->
                val current = _state.value
                val folder = current.folderHandle ?: return@collect
                if (graph.session.state.value != SessionState.Ready) return@collect
                if (batch.affects(folder, current.rows.map { it.handle })) reload(keepLoadedCount = true)
            }
        }
    }

    private suspend fun showSnapshot(handle: Long) {
        val snapshot = graph.snapshots.load(handle) ?: return
        _state.update {
            if (it.rows.isNotEmpty()) it
            else it.copy(
                folderHandle = handle,
                title = if (isRoot) ROOT_TITLE else snapshot.title,
                // The snapshot may have been saved under another sort order.
                rows = snapshot.rows.sortedWith(rowComparator(graph.settings.sortOrder.value)),
                fromCache = true,
            )
        }
    }

    fun refresh() {
        if (graph.session.state.value == SessionState.Ready) reload(keepLoadedCount = false)
    }

    /** Reloads from the first page. With [keepLoadedCount], reloads as many rows as are shown. */
    private fun reload(keepLoadedCount: Boolean) {
        val handle = _state.value.folderHandle ?: return
        cancelInFlight()
        val size = if (keepLoadedCount) maxOf(PAGE_SIZE, _state.value.rows.size) else PAGE_SIZE
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            runCatching { fetchPage(handle, 0, size) }
                .onSuccess { rows ->
                    _state.update {
                        it.copy(rows = rows, fromCache = false, loading = false, endReached = rows.size < size)
                    }
                    graph.snapshots.save(handle, _state.value.title, rows)
                }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message) } }
        }
    }

    fun loadMore() {
        val current = _state.value
        val handle = current.folderHandle ?: return
        if (current.loading || current.loadingMore || current.endReached || current.fromCache) return
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loadingMore = true) }
            runCatching { fetchPage(handle, current.rows.size.toLong(), PAGE_SIZE) }
                .onSuccess { page ->
                    _state.update {
                        it.copy(rows = it.rows + page, loadingMore = false, endReached = page.size < PAGE_SIZE)
                    }
                }
                .onFailure { e -> _state.update { it.copy(loadingMore = false, error = e.message) } }
        }
    }

    private suspend fun fetchPage(handle: Long, offset: Long, size: Int): List<NodeRow> {
        val token = MegaCancelToken.createInstance().also { cancelToken = it }
        return graph.sdk.read {
            val filter = MegaSearchFilter.createInstance().apply { byLocationHandle(handle) }
            val page = MegaSearchPage.createInstance(offset, size.toLong())
            getChildren(filter, graph.settings.sortOrder.value.sdkOrder, token, page).map { it.toRow() }
        }
    }

    private fun cancelInFlight() {
        loadJob?.cancel()
        cancelToken?.cancel()
        cancelToken = null
    }

    override fun onCleared() {
        cancelInFlight()
    }

    companion object {
        const val ROOT = -2L
        private const val PAGE_SIZE = 200
        private const val ROOT_TITLE = "Cloud drive"
    }
}

/**
 * Sorts rows already on screen (a snapshot, or before a reload finishes) close to how the SDK
 * will: folders first, then by [order]. The SDK's name order is natural ("2" before "10"), so
 * names compare case-insensitively with numbers by value here too.
 */
internal fun rowComparator(order: SortOrder): Comparator<NodeRow> {
    val byField: Comparator<NodeRow> = when (order.by) {
        SortField.NAME -> Comparator { a, b -> naturalCompare(a.name, b.name) }
        SortField.CREATED -> compareBy { it.created }
        SortField.MODIFIED -> compareBy { it.modified }
    }
    return compareBy<NodeRow> { !it.isFolder }.then(if (order.descending) byField.reversed() else byField)
}

private val chunks = Regex("\\d+|\\D+")

private fun naturalCompare(a: String, b: String): Int {
    val x = chunks.findAll(a.lowercase()).map { it.value }.toList()
    val y = chunks.findAll(b.lowercase()).map { it.value }.toList()
    for (i in 0 until minOf(x.size, y.size)) {
        val p = x[i]
        val q = y[i]
        val c = if (p[0].isDigit() && q[0].isDigit()) {
            p.trimStart('0').length.compareTo(q.trimStart('0').length).takeIf { it != 0 } ?: p.compareTo(q)
        } else {
            p.compareTo(q)
        }
        if (c != 0) return c
    }
    return x.size.compareTo(y.size)
}
