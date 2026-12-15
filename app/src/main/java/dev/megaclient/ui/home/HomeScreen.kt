package dev.megaclient.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import dev.megaclient.settings.RecentsTab
import dev.megaclient.ui.common.FolderPickerDialog
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import dev.megaclient.AppGraph
import dev.megaclient.recents.RecentBucket
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.NodeAttributeLoader
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.sdk.NodeRow
import dev.megaclient.session.SessionState
import dev.megaclient.ui.common.AppOverflowMenu
import dev.megaclient.ui.common.rememberDownloader
import dev.megaclient.ui.drive.CenteredProgress
import dev.megaclient.ui.drive.CenteredText
import dev.megaclient.ui.drive.NodeIcon
import dev.megaclient.ui.drive.SessionBanner
import dev.megaclient.ui.drive.kindIcon
import java.util.Calendar

/** Home: recently added and updated files across the whole drive, newest first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    graph: AppGraph,
    onOpenFolder: (Long) -> Unit,
    onOpenVideo: (handle: Long, parent: Long) -> Unit,
    onOpenImage: (Long) -> Unit,
    onOpenFile: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    val tabs by graph.settings.recentsTabs.collectAsStateWithLifecycle()
    // The folder whose tab is selected; ALL_TAB for the whole drive.
    var selected by rememberSaveable { mutableLongStateOf(ALL_TAB) }
    if (selected != ALL_TAB && tabs.none { it.handle == selected }) selected = ALL_TAB
    val feed = if (selected == ALL_TAB) graph.recents.all else graph.recents.folder(selected)
    val state by feed.state.collectAsStateWithLifecycle()
    val session by graph.session.state.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(false) }
    var mediaOnly by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(setOf<String>()) }
    val download = rememberDownloader(graph)

    fun open(bucket: RecentBucket, file: NodeRow) {
        when (file.kind) {
            FileKind.VIDEO, FileKind.AUDIO -> onOpenVideo(file.handle, bucket.parent)
            FileKind.IMAGE -> onOpenImage(file.handle)
            else -> onOpenFile(file.handle)
        }
    }

    val buckets = if (mediaOnly) state.buckets.filter { it.isMedia } else state.buckets

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recents") },
                actions = { AppOverflowMenu(graph, onOpenSettings, onSignOut) },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            SessionBanner(session, fromCache = state.fromCache, onRetry = graph.session::retry)
            RecentsTabRow(
                tabs = tabs,
                selected = selected,
                onSelect = { selected = it },
                onAdd = { picking = true },
                onOpenFolder = onOpenFolder,
                onRemove = { handle ->
                    graph.settings.setRecentsTabs(tabs.filterNot { it.handle == handle })
                    graph.recents.forget(handle)
                    if (selected == handle) selected = ALL_TAB
                },
            )
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !mediaOnly, onClick = { mediaOnly = false }, label = { Text("All") })
                FilterChip(selected = mediaOnly, onClick = { mediaOnly = true }, label = { Text("Photos & videos") })
            }
            PullToRefreshBox(
                isRefreshing = state.loading && state.buckets.isNotEmpty(),
                onRefresh = feed::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    buckets.isEmpty() && (state.loading || session !is SessionState.Ready) && !state.loaded -> CenteredProgress()
                    buckets.isEmpty() && state.error != null -> CenteredText(state.error!!)
                    buckets.isEmpty() -> CenteredText(
                        when {
                            selected != ALL_TAB && mediaOnly -> "No photos or videos in this folder"
                            selected != ALL_TAB -> "No files in this folder"
                            mediaOnly -> "No photos or videos added in the last 30 days"
                            else -> "No files added in the last 30 days"
                        },
                    )
                    else -> RecentsList(
                        buckets = buckets,
                        expanded = expanded,
                        thumbnails = graph.thumbnails,
                        previews = graph.previews,
                        onToggle = { id -> expanded = if (id in expanded) expanded - id else expanded + id },
                        onOpenFolder = onOpenFolder,
                        onOpen = ::open,
                    )
                }
            }
        }
    }
    if (picking) {
        FolderPickerDialog(
            graph = graph,
            title = "New Recents tab",
            confirmLabel = "Show new files in",
            onPick = { handle, name ->
                picking = false
                if (tabs.none { it.handle == handle }) graph.settings.setRecentsTabs(tabs + RecentsTab(handle, name))
                selected = handle
            },
            onDismiss = { picking = false },
        )
    }
}

@Composable
private fun RecentsList(
    buckets: List<RecentBucket>,
    expanded: Set<String>,
    thumbnails: NodeAttributeLoader,
    previews: PreviewQueue,
    onToggle: (String) -> Unit,
    onOpenFolder: (Long) -> Unit,
    onOpen: (RecentBucket, NodeRow) -> Unit,
) {
    val context = LocalContext.current
    // Day headers between buckets from different days.
    val days = buckets.map { dayLabel(it.timestamp, context) }
    val listState = rememberLazyListState()
    PrefetchPreviews(previews, listState, buckets)
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        buckets.forEachIndexed { index, bucket ->
            if (index == 0 || days[index] != days[index - 1]) {
                item(key = "day-${days[index]}-$index") {
                    Text(
                        days[index],
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
            }
            item(key = bucket.id) {
                Bucket(
                    bucket = bucket,
                    expanded = bucket.id in expanded,
                    thumbnails = thumbnails,
                    onToggle = { onToggle(bucket.id) },
                    onOpenFolder = { onOpenFolder(bucket.parent) },
                    onOpen = { onOpen(bucket, it) },
                )
            }
        }
    }
}

/** Fetches previews of the photos in the buckets on screen, then the next few, so they open sharp. */
@Composable
private fun PrefetchPreviews(previews: PreviewQueue, listState: LazyListState, buckets: List<RecentBucket>) {
    val owner = remember { Any() }
    DisposableEffect(owner) { onDispose { previews.drop(owner) } }
    LaunchedEffect(listState, buckets) {
        val index = buckets.withIndex().associate { (i, b) -> b.id to i }
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.mapNotNull { index[it.key] } }
            .distinctUntilChanged()
            .collect { visible ->
                val first = visible.minOrNull() ?: 0
                val last = visible.maxOrNull() ?: -1
                val order = buckets.subList(first.coerceAtMost(buckets.size), (last + 1 + PREFETCH_BUCKETS_AHEAD).coerceAtMost(buckets.size))
                previews.want(
                    owner,
                    PreviewQueue.LIST,
                    order.flatMap { it.files }
                        .filter { it.kind == FileKind.IMAGE && it.hasPreview }
                        .take(PREFETCH_MAX)
                        .map { it.handle },
                )
            }
    }
}

private const val PREFETCH_BUCKETS_AHEAD = 2
private const val PREFETCH_MAX = 60

@Composable
private fun Bucket(
    bucket: RecentBucket,
    expanded: Boolean,
    thumbnails: NodeAttributeLoader,
    onToggle: () -> Unit,
    onOpenFolder: () -> Unit,
    onOpen: (NodeRow) -> Unit,
) {
    val context = LocalContext.current
    val time = DateFormat.getTimeFormat(context).format(bucket.timestamp * 1000)
    val count = bucket.files.size
    val what = when {
        bucket.isMedia -> if (count == 1) "1 photo or video" else "$count photos and videos"
        else -> if (count == 1) "1 file" else "$count files"
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        // Header: where and when. Tapping it opens the folder.
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenFolder)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Folder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(
                bucket.parentName.ifEmpty { "Cloud drive" },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                " · ${if (bucket.isUpdate) "updated" else "added"} $what · $time",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (bucket.isMedia) {
            MediaGrid(bucket.files, expanded, thumbnails, onOpen, onToggle)
        } else {
            val shown = if (expanded) bucket.files else bucket.files.take(FILES_COLLAPSED)
            shown.forEach { file -> FileRow(file, thumbnails, onClick = { onOpen(file) }) }
            if (bucket.files.size > FILES_COLLAPSED) {
                TextButton(onClick = onToggle, modifier = Modifier.padding(start = 8.dp)) {
                    Text(if (expanded) "Show less" else "Show ${bucket.files.size - FILES_COLLAPSED} more")
                }
            }
        }
    }
}

@Composable
private fun MediaGrid(
    files: List<NodeRow>,
    expanded: Boolean,
    thumbnails: NodeAttributeLoader,
    onOpen: (NodeRow) -> Unit,
    onToggle: () -> Unit,
) {
    val limit = if (expanded) files.size else GRID_COLUMNS * GRID_ROWS_COLLAPSED
    val shown = files.take(limit)
    val hidden = files.size - shown.size
    Column(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        shown.chunked(GRID_COLUMNS).forEachIndexed { rowIndex, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEachIndexed { col, file ->
                    val isLast = hidden > 0 && rowIndex * GRID_COLUMNS + col == shown.lastIndex
                    Box(
                        Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { if (isLast) onToggle() else onOpen(file) },
                    ) {
                        Thumbnail(file, thumbnails)
                        if (file.kind == FileKind.VIDEO && !isLast) {
                            Icon(
                                Icons.Default.PlayCircle,
                                null,
                                tint = Color.White,
                                modifier = Modifier.align(Alignment.Center).size(28.dp),
                            )
                        }
                        if (isLast) {
                            Box(
                                Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Surface(color = Color.Black.copy(alpha = 0.55f), modifier = Modifier.fillMaxSize()) {}
                                Text("+${hidden + 1}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                }
                // Keep cells the same size in a short last row.
                repeat(GRID_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (expanded && files.size > GRID_COLUMNS * GRID_ROWS_COLLAPSED) {
            TextButton(onClick = onToggle) { Text("Show less") }
        }
    }
}

@Composable
private fun Thumbnail(file: NodeRow, thumbnails: NodeAttributeLoader) {
    val image by produceState(thumbnails.cached(file.handle), file.handle) {
        if (value == null && file.hasThumbnail) value = thumbnails.get(file.handle)
    }
    if (image != null) {
        AsyncImage(model = image, contentDescription = file.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    } else {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxSize()) {
            Box(contentAlignment = Alignment.Center) {
                Icon(kindIcon(file.kind), file.name, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FileRow(file: NodeRow, thumbnails: NodeAttributeLoader, onClick: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NodeIcon(file, thumbnails)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(
                Formatter.formatShortFileSize(context, file.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun dayLabel(seconds: Long, context: android.content.Context): String {
    val millis = seconds * 1000
    if (DateUtils.isToday(millis)) return "Today"
    if (DateUtils.isToday(millis + DateUtils.DAY_IN_MILLIS)) return "Yesterday"
    val sameYear = Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.YEAR) ==
        Calendar.getInstance().get(Calendar.YEAR)
    val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or
        (if (sameYear) DateUtils.FORMAT_NO_YEAR else DateUtils.FORMAT_SHOW_YEAR)
    return DateUtils.formatDateTime(context, millis, flags)
}

private const val GRID_COLUMNS = 4
private const val GRID_ROWS_COLLAPSED = 2
private const val FILES_COLLAPSED = 3

private const val ALL_TAB = -1L

/**
 * "All" plus one tab per picked folder, and a + to add one. Long-pressing a folder tab offers to
 * open the folder or remove the tab.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentsTabRow(
    tabs: List<RecentsTab>,
    selected: Long,
    onSelect: (Long) -> Unit,
    onAdd: () -> Unit,
    onOpenFolder: (Long) -> Unit,
    onRemove: (Long) -> Unit,
) {
    val index = if (selected == ALL_TAB) 0 else tabs.indexOfFirst { it.handle == selected } + 1
    ScrollableTabRow(
        selectedTabIndex = index,
        edgePadding = 8.dp,
        divider = {},
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        RecentsTabLabel("All", selected == ALL_TAB, onClick = { onSelect(ALL_TAB) })
        tabs.forEach { tab ->
            var menu by remember { mutableStateOf(false) }
            Box {
                RecentsTabLabel(
                    tab.name,
                    selected == tab.handle,
                    onClick = { onSelect(tab.handle) },
                    onLongClick = { menu = true },
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Open folder") }, onClick = {
                        menu = false
                        onOpenFolder(tab.handle)
                    })
                    DropdownMenuItem(text = { Text("Remove tab") }, onClick = {
                        menu = false
                        onRemove(tab.handle)
                    })
                }
            }
        }
        Box(
            Modifier.clickable(onClick = onAdd).padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Add, "Add a folder tab", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentsTabLabel(label: String, selected: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    Box(
        Modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 180.dp),
        )
    }
}
