package dev.megaclient.ui.notes

import android.content.ClipData
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import dev.megaclient.AppGraph
import dev.megaclient.notes.Note
import dev.megaclient.notes.PendingNote
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.NodeRow
import dev.megaclient.session.SessionState
import dev.megaclient.ui.common.AppOverflowMenu
import dev.megaclient.ui.common.rememberDownloader
import dev.megaclient.ui.drive.CenteredProgress
import dev.megaclient.ui.drive.NodeIcon
import dev.megaclient.ui.drive.SessionBanner
import dev.megaclient.util.Storage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Note to self: messages and files you send yourself, kept in a drive folder. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesScreen(
    graph: AppGraph,
    onOpenFolder: (Long) -> Unit,
    onOpenVideo: (handle: Long, parent: Long) -> Unit,
    onOpenImage: (Long) -> Unit,
    onOpenFile: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    val context = LocalContext.current
    val notes = graph.notes
    val state by notes.state.collectAsStateWithLifecycle()
    val session by graph.session.state.collectAsStateWithLifecycle()
    val transfers by graph.transfers.snapshot.collectAsStateWithLifecycle()
    val download = rememberDownloader(graph)
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable { mutableStateOf("") }
    val ready = session == SessionState.Ready

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        Storage.keepReadAccess(context, uris)
        notes.sendFiles(uris) { uri -> displayName(context, uri) }
    }

    fun open(note: Note) {
        val folder = state.folder ?: return
        when (note.kind) {
            FileKind.VIDEO, FileKind.AUDIO -> onOpenVideo(note.handle, folder)
            FileKind.IMAGE -> onOpenImage(note.handle)
            else -> onOpenFile(note.handle)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Note to self")
                        Text(
                            "Saved in your cloud drive",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    state.folder?.let { folder ->
                        IconButton(onClick = { onOpenFolder(folder) }) { Icon(Icons.Default.FolderOpen, "Show in drive") }
                    }
                    AppOverflowMenu(graph, onOpenSettings, onSignOut)
                },
            )
        },
    ) { padding ->
        // consumeWindowInsets: the Scaffold already padded for the system bars, which the
        // keyboard's inset includes.
        Column(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize().imePadding()) {
            SessionBanner(session, fromCache = state.fromCache, onRetry = graph.session::retry)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.notes.isEmpty() && state.pending.isEmpty() && state.loading && state.folder == null && !state.fromCache ->
                        CenteredProgress()
                    state.notes.isEmpty() && state.pending.isEmpty() -> EmptyNotes()
                    else -> Messages(
                        graph = graph,
                        notes = state.notes,
                        pending = state.pending,
                        progress = { id -> transfers.batches.firstOrNull { it.id == id } },
                        loadingMore = state.loadingMore,
                        onLoadMore = notes::loadMore,
                        onOpen = ::open,
                        onDownload = { download(it.handle, it.name) },
                        onDelete = { note ->
                            scope.launch {
                                runCatching { notes.delete(note.handle) }
                                    .onSuccess { Toast.makeText(context, "Moved to the rubbish bin", Toast.LENGTH_SHORT).show() }
                                    .onFailure { Toast.makeText(context, "Couldn't delete: ${it.message}", Toast.LENGTH_SHORT).show() }
                            }
                        },
                        onRetry = notes::retry,
                        onDiscard = notes::discard,
                    )
                }
            }
            Composer(
                draft = draft,
                enabled = ready,
                onDraftChange = { draft = it },
                onAttach = { pickFiles.launch(arrayOf("*/*")) },
                onSend = {
                    notes.send(draft)
                    draft = ""
                },
            )
        }
    }
}

@Composable
private fun EmptyNotes() {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Your notes", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.size(8.dp))
        Text(
            "Send yourself messages and files. They're kept in a \"Note to self\" folder in your cloud drive, " +
                "so they're on all your devices.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A row in the message list, which is drawn bottom-up (newest at the bottom). */
private sealed interface Item {
    val key: String

    data class Sent(val note: Note) : Item {
        override val key get() = "n${note.handle}"
    }

    data class Pending(val note: PendingNote) : Item {
        override val key get() = "p${note.id}"
    }

    data class Day(val label: String, val after: String) : Item {
        override val key get() = "d$label-$after"
    }
}

@Composable
private fun Messages(
    graph: AppGraph,
    notes: List<Note>,
    pending: List<PendingNote>,
    progress: (String) -> dev.megaclient.transfers.BatchView?,
    loadingMore: Boolean,
    onLoadMore: () -> Unit,
    onOpen: (Note) -> Unit,
    onDownload: (Note) -> Unit,
    onDelete: (Note) -> Unit,
    onRetry: (String) -> Unit,
    onDiscard: (String) -> Unit,
) {
    val context = LocalContext.current
    // Newest first, because the list is reversed. A day header goes after (above) each day's
    // oldest message.
    val items = remember(notes, pending) {
        val messages: List<Pair<Item, Long>> =
            pending.map { Item.Pending(it) to it.created } + notes.map { Item.Sent(it) to it.created }
        buildList {
            messages.forEachIndexed { i, (item, time) ->
                add(item)
                val day = dayLabel(time, context)
                val next = messages.getOrNull(i + 1)?.second
                if (next == null || dayLabel(next, context) != day) add(Item.Day(day, item.key))
            }
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(listState, items.size) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { last -> if (last >= items.size - 10) onLoadMore() }
    }
    // A new message (sent or pending) scrolls back to the bottom.
    LaunchedEffect(items.firstOrNull()?.key) { listState.animateScrollToItem(0) }

    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = Modifier.fillMaxSize(),
        // Reversed: messages stack up from the bottom, like a chat.
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
    ) {
        item(key = "bottom-space") { Spacer(Modifier.size(4.dp)) }
        items.forEach { item ->
            item(key = item.key) {
                when (item) {
                    is Item.Day -> Text(
                        item.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    is Item.Sent -> SentBubble(graph, item.note, onOpen, onDownload, onDelete)
                    is Item.Pending -> PendingBubble(item.note, item.note.batchId?.let(progress), onRetry, onDiscard)
                }
            }
        }
        if (loadingMore) {
            item(key = "loading-more") {
                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun Bubble(
    modifier: Modifier = Modifier,
    menu: (@Composable (close: () -> Unit) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
        Box {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp),
                modifier = modifier
                    .widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp))
                    .bubbleClicks(onClick = onClick, onLongClick = menu?.let { { menuOpen = true } }),
            ) { content() }
            if (menu != null) {
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) { menu { menuOpen = false } }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.bubbleClicks(onClick: (() -> Unit)?, onLongClick: (() -> Unit)?): Modifier =
    if (onClick == null && onLongClick == null) this
    else combinedClickable(onClick = onClick ?: {}, onLongClick = onLongClick)

@Composable
private fun SentBubble(
    graph: AppGraph,
    note: Note,
    onOpen: (Note) -> Unit,
    onDownload: (Note) -> Unit,
    onDelete: (Note) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val time = DateFormat.getTimeFormat(context).format(note.created * 1000)

    if (note.isText) {
        val text by produceState(graph.notes.cachedText(note.handle), note.handle) {
            if (value == null) value = graph.notes.text(note.handle)
        }
        Bubble(menu = { close ->
            DropdownMenuItem(text = { Text("Copy") }, enabled = text != null, onClick = {
                close()
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Note", text))) }
            })
            DropdownMenuItem(text = { Text("Delete") }, onClick = {
                close()
                onDelete(note)
            })
        }) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), horizontalAlignment = Alignment.End) {
                if (text != null) {
                    Text(text!!, style = MaterialTheme.typography.bodyLarge)
                } else {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                Timestamp(time)
            }
        }
        return
    }

    val menu: @Composable (() -> Unit) -> Unit = { close ->
        DropdownMenuItem(text = { Text("Download") }, onClick = {
            close()
            onDownload(note)
        })
        DropdownMenuItem(text = { Text("Delete") }, onClick = {
            close()
            onDelete(note)
        })
    }
    val media = note.kind == FileKind.IMAGE || note.kind == FileKind.VIDEO
    if (media && note.hasThumbnail) {
        val thumb by produceState(graph.thumbnails.cached(note.handle), note.handle) {
            if (value == null) value = graph.thumbnails.get(note.handle)
        }
        Bubble(menu = menu, onClick = { onOpen(note) }) {
            Box(Modifier.size(220.dp)) {
                AsyncImage(
                    model = thumb,
                    contentDescription = note.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (note.kind == FileKind.VIDEO) {
                    Icon(Icons.Default.PlayCircle, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(48.dp))
                }
                Surface(
                    color = Color.Black.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                ) {
                    Text(
                        time,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        return
    }

    Bubble(menu = menu, onClick = { onOpen(note) }) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NodeIcon(
                    NodeRow(note.handle, note.name, false, note.size, note.created, note.created, note.hasThumbnail, false),
                    graph.thumbnails,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.widthIn(max = 220.dp)) {
                    Text(note.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        Formatter.formatShortFileSize(context, note.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Timestamp(time)
        }
    }
}

@Composable
private fun PendingBubble(
    note: PendingNote,
    batch: dev.megaclient.transfers.BatchView?,
    onRetry: (String) -> Unit,
    onDiscard: (String) -> Unit,
) {
    Bubble(modifier = Modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            if (note.text != null) {
                Text(note.text, style = MaterialTheme.typography.bodyLarge)
            } else {
                Text(note.title ?: "Files", style = MaterialTheme.typography.bodyLarge)
                val fraction = batch?.takeIf { it.totalBytes > 0 }?.let { it.doneBytes.toFloat() / it.totalBytes }
                Spacer(Modifier.size(6.dp))
                if (fraction != null) {
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.width(200.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.width(200.dp))
                }
            }
            if (note.failed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ErrorOutline, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(4.dp))
                    Text("Not sent", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { onRetry(note.id) }) { Text("Retry") }
                    TextButton(onClick = { onDiscard(note.id) }) { Text("Delete") }
                }
            } else {
                Text(
                    "Sending…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.End).padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun Timestamp(time: String) {
    Text(
        time,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun Composer(
    draft: String,
    enabled: Boolean,
    onDraftChange: (String) -> Unit,
    onAttach: () -> Unit,
    onSend: () -> Unit,
) {
    Surface(tonalElevation = 2.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(onClick = onAttach, enabled = enabled) { Icon(Icons.Default.AttachFile, "Send files") }
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                placeholder = { Text("Note to self") },
                maxLines = 6,
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            )
            IconButton(onClick = onSend, enabled = enabled && draft.isNotBlank()) {
                Icon(Icons.AutoMirrored.Filled.Send, "Send")
            }
        }
    }
}

private fun dayLabel(seconds: Long, context: android.content.Context): String {
    val millis = seconds * 1000
    if (DateUtils.isToday(millis)) return "Today"
    if (DateUtils.isToday(millis + DateUtils.DAY_IN_MILLIS)) return "Yesterday"
    return DateUtils.formatDateTime(
        context, millis,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH,
    )
}

private fun displayName(context: android.content.Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: Uri.decode(uri.toString()).substringAfterLast('/').substringAfterLast(':')
