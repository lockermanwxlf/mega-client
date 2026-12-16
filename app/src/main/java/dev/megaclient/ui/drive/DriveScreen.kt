package dev.megaclient.ui.drive

import android.net.Uri
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Movie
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import dev.megaclient.AppGraph
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.NodeAttributeLoader
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.sdk.NodeRow
import dev.megaclient.session.SessionState
import dev.megaclient.ui.common.AppOverflowMenu
import dev.megaclient.ui.common.rememberBatchDownloader
import dev.megaclient.util.Storage
import kotlinx.coroutines.flow.distinctUntilChanged

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveScreen(
    graph: AppGraph,
    viewModel: DriveViewModel,
    onBack: (() -> Unit)?,
    onOpenFolder: (Long) -> Unit,
    onOpenVideo: (handle: Long, parent: Long) -> Unit,
    onOpenImage: (Long) -> Unit,
    onOpenFile: (Long) -> Unit,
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
    // Long-pressing a row starts selecting; the top bar then acts on the selection.
    var selected by rememberSaveable(stateSaver = HandleSetSaver) { mutableStateOf(emptySet<Long>()) }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    // The rows waiting on the folder download dialog.
    var askFolders by remember { mutableStateOf<Pair<List<NodeRow>, Boolean>?>(null) }

    fun toggle(row: NodeRow) {
        selected = if (row.handle in selected) selected - row.handle else selected + row.handle
    }

    fun downloadSelected(toPrivate: Boolean) {
        val rows = state.rows.filter { it.handle in selected }
        if (rows.isEmpty()) return
        if (rows.any { it.isFolder }) {
            askFolders = rows to toPrivate
        } else {
            download(rows.map { it.handle }, titleFor(rows), null, toPrivate)
            selected = emptySet()
        }
    }

    askFolders?.let { (rows, toPrivate) ->
        FolderDownloadDialog(
            title = titleFor(rows),
            settings = graph.settings,
            onDismiss = { askFolders = null },
            onDownload = { since ->
                askFolders = null
                selected = emptySet()
                download(rows.map { it.handle }, titleFor(rows), since, toPrivate)
            },
        )
    }

    Scaffold(
        topBar = {
            if (selecting) {
                TopAppBar(
                    title = { Text("${selected.size} selected") },
                    navigationIcon = {
                        IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Default.Close, "Cancel selection") }
                    },
                    actions = {
                        IconButton(onClick = { selected = state.rows.mapTo(HashSet()) { it.handle } }) {
                            Icon(Icons.Default.SelectAll, "Select all")
                        }
                        IconButton(onClick = { downloadSelected(toPrivate = true) }) {
                            Icon(Icons.Default.DownloadForOffline, "Save to private storage")
                        }
                        IconButton(onClick = { downloadSelected(toPrivate = false) }) {
                            Icon(Icons.Default.Download, "Download to phone")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                )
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
                            when (row.kind) {
                                FileKind.FOLDER -> onOpenFolder(row.handle)
                                FileKind.VIDEO, FileKind.AUDIO -> state.folderHandle?.let { onOpenVideo(row.handle, it) }
                                FileKind.IMAGE -> onOpenImage(row.handle)
                                else -> onOpenFile(row.handle)
                            }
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .combinedClickable(onClick = { onClick(row) }, onLongClick = { onLongClick(row) })
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isSelected) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "Selected",
                        modifier = Modifier.size(40.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    NodeIcon(row, thumbnails)
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    Text(subtitle(row), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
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
    val modified = if (row.modified > 0) {
        DateUtils.getRelativeTimeSpanString(row.modified * 1000).toString()
    } else ""
    return if (row.isFolder) modified.ifEmpty { "Folder" }
    else listOf(Formatter.formatShortFileSize(context, row.size), modified).filter { it.isNotEmpty() }.joinToString(" · ")
}

@Composable
internal fun NodeIcon(row: NodeRow, thumbnails: NodeAttributeLoader) {
    val iconSize = Modifier.size(40.dp)
    if (row.hasThumbnail) {
        // Only rows on screen are composed, so only visible thumbnails are ever requested.
        val file by produceState(thumbnails.cached(row.handle), row.handle) {
            if (value == null) value = thumbnails.get(row.handle)
        }
        if (file != null) {
            AsyncImage(
                model = file,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = iconSize.clip(RoundedCornerShape(6.dp)),
            )
            return
        }
    }
    Icon(kindIcon(row.kind), contentDescription = null, modifier = iconSize, tint = MaterialTheme.colorScheme.primary)
}

internal fun kindIcon(kind: FileKind): ImageVector = when (kind) {
    FileKind.FOLDER -> Icons.Default.Folder
    FileKind.VIDEO -> Icons.Default.Movie
    FileKind.IMAGE -> Icons.Default.Image
    FileKind.AUDIO -> Icons.Default.AudioFile
    FileKind.DOCUMENT -> Icons.Default.Description
    FileKind.ARCHIVE -> Icons.Default.Archive
    FileKind.OTHER -> Icons.AutoMirrored.Filled.InsertDriveFile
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
