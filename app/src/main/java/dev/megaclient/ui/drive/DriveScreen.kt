package dev.megaclient.ui.drive

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.NodeAttributeLoader
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.sdk.NodeRow
import dev.megaclient.session.SessionState
import dev.megaclient.ui.common.AppOverflowMenu
import dev.megaclient.ui.common.FileListRow
import dev.megaclient.ui.common.LocalOpenNode
import dev.megaclient.ui.common.NodeIcon
import dev.megaclient.ui.common.SelectionTopBar
import dev.megaclient.ui.common.rememberBatchDownloader
import dev.megaclient.ui.common.sizeAndDate
import dev.megaclient.util.Storage
import kotlinx.coroutines.flow.distinctUntilChanged

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveScreen(
    graph: AppGraph,
    viewModel: DriveViewModel,
    onBack: (() -> Unit)?,
    onOpenFolder: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val session by graph.session.state.collectAsStateWithLifecycle()
    var uploadMenuOpen by remember { mutableStateOf(false) }

    // Uploads read the picked documents and folders directly through their content URIs.
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val parent = state.folderHandle ?: return@rememberLauncherForActivityResult
        uri ?: return@rememberLauncherForActivityResult
        Storage.keepReadAccess(context, listOf(uri))
        graph.transfers.upload(listOf(uri.toString()), parent)
        Toast.makeText(context, "Upload started", Toast.LENGTH_SHORT).show()
    }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        val parent = state.folderHandle ?: return@rememberLauncherForActivityResult
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        Storage.keepReadAccess(context, uris)
        graph.transfers.upload(uris.map { it.toString() }, parent)
        Toast.makeText(context, "Upload started", Toast.LENGTH_SHORT).show()
    }

    val download = rememberBatchDownloader(graph)
    val openNode = LocalOpenNode.current
    // Long-pressing a row starts selecting; the top bar then acts on the selection.
    var selected by rememberSaveable(stateSaver = HandleSetSaver) { mutableStateOf(emptySet<Long>()) }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    // The rows waiting on the folder download dialog.
    var askFolders by remember { mutableStateOf<List<NodeRow>?>(null) }

    fun toggle(row: NodeRow) {
        selected = if (row.handle in selected) selected - row.handle else selected + row.handle
    }

    fun downloadSelected() {
        val rows = state.rows.filter { it.handle in selected }
        if (rows.isEmpty()) return
        if (rows.any { it.isFolder }) {
            askFolders = rows
        } else {
            download(rows.map { it.handle }, titleFor(rows), null)
            selected = emptySet()
        }
    }

    askFolders?.let { rows ->
        FolderDownloadDialog(
            title = titleFor(rows),
            settings = graph.settings,
            onDismiss = { askFolders = null },
            onDownload = { since ->
                askFolders = null
                selected = emptySet()
                download(rows.map { it.handle }, titleFor(rows), since)
            },
        )
    }

    Scaffold(
        topBar = {
            if (selecting) {
                SelectionTopBar(
                    count = selected.size,
                    onCancel = { selected = emptySet() },
                    onSelectAll = { selected = state.rows.mapTo(HashSet()) { it.handle } },
                ) {
                    IconButton(onClick = ::downloadSelected) { Icon(Icons.Default.Download, "Download") }
                }
                return@Scaffold
            }
            TopAppBar(
                title = { Text(state.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    }
                },
                actions = {
                    SortMenu(graph.settings)
                    Box {
                        IconButton(
                            onClick = { uploadMenuOpen = true },
                            enabled = session == SessionState.Ready && state.folderHandle != null,
                        ) { Icon(Icons.Default.Upload, "Upload") }
                        DropdownMenu(expanded = uploadMenuOpen, onDismissRequest = { uploadMenuOpen = false }) {
                            DropdownMenuItem(text = { Text("Upload folder") }, onClick = {
                                uploadMenuOpen = false
                                pickFolder.launch(null)
                            })
                            DropdownMenuItem(text = { Text("Upload files") }, onClick = {
                                uploadMenuOpen = false
                                pickFiles.launch(arrayOf("*/*"))
                            })
                        }
                    }
                    AppOverflowMenu(graph, onOpenSettings, onSignOut)
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            SessionBanner(session, fromCache = state.fromCache, onRetry = graph.session::retry)
            PullToRefreshBox(
                isRefreshing = state.loading && !state.fromCache && state.rows.isNotEmpty(),
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    state.rows.isEmpty() && (state.loading || session !is SessionState.Ready) -> CenteredProgress()
                    state.rows.isEmpty() && state.error != null -> CenteredText(state.error!!)
                    state.rows.isEmpty() -> CenteredText("This folder is empty")
                    else -> NodeList(
                        rows = state.rows,
                        loadingMore = state.loadingMore,
                        thumbnails = graph.thumbnails,
                        previews = graph.previews,
                        onLoadMore = viewModel::loadMore,
                        selected = selected,
                        onLongClick = ::toggle,
                        onClick = { row ->
                            if (selecting) {
                                toggle(row)
                                return@NodeList
                            }
                            openNode.open(row.handle, row.kind, state.folderHandle ?: return@NodeList, shown = null)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SessionBanner(session: SessionState, fromCache: Boolean, onRetry: () -> Unit) {
    val text: String?
    var progress: Float? = null
    var showProgress = false
    when (session) {
        is SessionState.Connecting -> {
            text = if (fromCache) "${session.stage}… showing your last saved view" else "${session.stage}…"
            progress = session.progress
            showProgress = true
        }
        is SessionState.Failed -> text = session.message
        else -> text = null
    }
    if (text == null) return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                if (session is SessionState.Failed) TextButton(onClick = onRetry) { Text("Retry") }
            }
            if (showProgress) {
                Spacer(Modifier.size(4.dp))
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeList(
    rows: List<NodeRow>,
    loadingMore: Boolean,
    thumbnails: NodeAttributeLoader,
    previews: PreviewQueue,
    onLoadMore: () -> Unit,
    selected: Set<Long>,
    onClick: (NodeRow) -> Unit,
    onLongClick: (NodeRow) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState, rows.size) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { last -> if (last >= rows.size - LOAD_MORE_THRESHOLD) onLoadMore() }
    }
    PrefetchPreviews(previews, listState, rows)
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        items(rows, key = { it.handle }) { row ->
            val isSelected = row.handle in selected
            FileListRow(
                name = row.name,
                subtitle = subtitle(row),
                selected = isSelected,
                onClick = { onClick(row) },
                onLongClick = { onLongClick(row) },
                icon = { NodeIcon(row, thumbnails, selected = isSelected) },
            )
        }
        if (loadingMore) {
            item(key = "loading-more") {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
        }
    }
}

/** Fetches previews of the photos on screen, then those just below and above, so they open sharp. */
@Composable
private fun PrefetchPreviews(previews: PreviewQueue, listState: LazyListState, rows: List<NodeRow>) {
    val owner = remember { Any() }
    DisposableEffect(owner) { onDispose { previews.drop(owner) } }
    LaunchedEffect(listState, rows) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size }
            .distinctUntilChanged()
            .collect { (first, count) ->
                val start = first.coerceAtMost(rows.size)
                val end = (first + count).coerceAtMost(rows.size)
                val order = rows.subList(start, end) +
                    rows.subList(end, (end + PREFETCH_AHEAD).coerceAtMost(rows.size)) +
                    rows.subList((start - PREFETCH_BEHIND).coerceAtLeast(0), start).asReversed()
                previews.want(owner, PreviewQueue.LIST, order.filter { it.kind == FileKind.IMAGE && it.hasPreview }.map { it.handle })
            }
    }
}

private fun titleFor(rows: List<NodeRow>): String = rows.singleOrNull()?.name ?: "${rows.size} items"

/** Saves the selection across rotation and process death. */
private val HandleSetSaver = androidx.compose.runtime.saveable.Saver<Set<Long>, LongArray>(
    save = { it.toLongArray() },
    restore = { it.toSet() },
)

private const val PREFETCH_AHEAD = 30
private const val PREFETCH_BEHIND = 10

@Composable
private fun subtitle(row: NodeRow): String {
    val context = LocalContext.current
    return if (row.isFolder) sizeAndDate(context, null, row.modified).ifEmpty { "Folder" }
    else sizeAndDate(context, row.size, row.modified)
}

@Composable
internal fun CenteredProgress() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
internal fun CenteredText(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private const val LOAD_MORE_THRESHOLD = 40
