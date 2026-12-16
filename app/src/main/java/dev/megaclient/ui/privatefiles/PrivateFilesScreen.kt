package dev.megaclient.ui.privatefiles

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.produceState
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import coil.compose.AsyncImage
import dev.megaclient.privatefiles.PrivateImage
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateEntry
import dev.megaclient.sdk.FileKind
import dev.megaclient.ui.drive.kindIcon

/** A row in the private files list: a subfolder, or a file. */
private sealed interface Row {
    val key: String
    val name: String

    data class Folder(override val name: String, val path: String, val count: Int) : Row {
        override val key get() = "folder:$path"
    }

    data class File(val entry: PrivateEntry) : Row {
        override val key get() = entry.id
        override val name get() = entry.name
    }
}

/** A folder with photos or videos, shown in the gallery by [cover]: its newest photo, else its newest video. */
private data class Album(val path: String, val name: String, val cover: PrivateEntry, val newest: Long) {
    val key get() = "album:$path"
}

/**
 * The files saved in private storage, by folder ([path], "" at the top). They open in the app's
 * own viewers, decrypted as they're read, and work without a connection. As a gallery (a choice
 * in ⋮, kept), only photos and videos show: the folders holding them as albums, and an [album]
 * (opened with [onOpenAlbum]) as a grid. [onBack] is null where this is a tab's first screen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PrivateFilesScreen(
    graph: AppGraph,
    path: String,
    onBack: (() -> Unit)?,
    onOpenFolder: (String) -> Unit,
    onOpen: (PrivateEntry) -> Unit,
    album: Boolean = false,
    onOpenAlbum: (String) -> Unit = onOpenFolder,
) {
    val context = LocalContext.current
    val entries by graph.privateFiles.entries.collectAsStateWithLifecycle()
    val available by graph.privateFiles.available.collectAsStateWithLifecycle()
    val export = rememberExporter(graph)
    val gallery by graph.settings.privateGallery.collectAsStateWithLifecycle()
    val rows = remember(entries, path) { rowsIn(entries, path) }
    val albums = remember(entries, path, gallery, album) { if (gallery && !album) albumsIn(entries, path) else emptyList() }
    val albumFiles = remember(entries, path, gallery, album) { if (gallery && album) albumFiles(entries, path) else emptyList() }
    var selected by rememberSaveable(stateSaver = KeySetSaver) { mutableStateOf(emptySet<String>()) }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    var confirmDelete by remember { mutableStateOf<List<PrivateEntry>?>(null) }

    /** The files a selection covers, folders included with everything in them. */
    fun selectedEntries(): List<PrivateEntry> {
        val folders = rows.filterIsInstance<Row.Folder>().filter { it.key in selected }.map { it.path }
        return entries.filter { e ->
            e.id in selected || folders.any { e.path == it || e.path.startsWith("$it/") } ||
                ("album:${e.path}" in selected && e.complete && FileKind.of(e.name) in GALLERY_KINDS)
        }
    }

    fun toggle(key: String) {
        selected = if (key in selected) selected - key else selected + key
    }

    fun toggle(row: Row) = toggle(row.key)

    confirmDelete?.let { doomed ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(if (doomed.size == 1) "Delete ${doomed[0].name}?" else "Delete ${doomed.size} files?") },
            text = { Text("They're removed from this phone only. Your MEGA drive keeps them.") },
            confirmButton = {
                TextButton(onClick = {
                    graph.privateFiles.delete(doomed.map { it.id })
                    confirmDelete = null
                    selected = emptySet()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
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
                        IconButton(onClick = {
                            selected = when {
                                gallery && album -> albumFiles.mapTo(HashSet()) { it.id }
                                gallery -> albums.mapTo(HashSet()) { it.key }
                                else -> rows.mapTo(HashSet()) { it.key }
                            }
                        }) {
                            Icon(Icons.Default.SelectAll, "Select all")
                        }
                        IconButton(onClick = {
                            export(selectedEntries())
                            selected = emptySet()
                        }) { Icon(Icons.Default.Download, "Save to phone folder") }
                        IconButton(onClick = { confirmDelete = selectedEntries().takeIf { it.isNotEmpty() } }) {
                            Icon(Icons.Default.Delete, "Delete")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                )
            } else {
                TopAppBar(
                    title = { Text(path.substringAfterLast('/').ifEmpty { "Private files" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                        }
                    },
                    actions = {
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Gallery view") },
                                    trailingIcon = { Checkbox(checked = gallery, onCheckedChange = null) },
                                    onClick = {
                                        menu = false
                                        selected = emptySet()
                                        graph.settings.setPrivateGallery(!gallery)
                                    },
                                )
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                !available -> Message("Private storage opens once you're signed in.")
                rows.isEmpty() && path.isEmpty() -> Message(
                    "Nothing saved here yet.\n\nIn Drive, long-press files or folders and tap the private storage " +
                        "button to keep encrypted copies that only this app can open, even offline.",
                )
                rows.isEmpty() -> Message("This folder is empty")
                gallery && album && albumFiles.isEmpty() -> Message("No photos or videos here")
                gallery && album -> PhotoGrid(
                    graph = graph,
                    files = albumFiles,
                    selected = selected,
                    onClick = { entry -> if (selecting) toggle(entry.id) else onOpen(entry) },
                    onLongClick = { entry -> toggle(entry.id) },
                )
                gallery && albums.isEmpty() -> Message("No photos or videos here")
                gallery -> AlbumGrid(
                    graph = graph,
                    albums = albums,
                    selected = selected,
                    onClick = { a -> if (selecting) toggle(a.key) else onOpenAlbum(a.path) },
                    onLongClick = { a -> toggle(a.key) },
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(rows, key = { it.key }) { row ->
                        val isSelected = row.key in selected
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                .combinedClickable(
                                    onClick = {
                                        when {
                                            selecting -> toggle(row)
                                            row is Row.Folder -> onOpenFolder(row.path)
                                            row is Row.File && row.entry.complete -> onOpen(row.entry)
                                        }
                                    },
                                    onLongClick = { toggle(row) },
                                )
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val kind = if (row is Row.Folder) FileKind.FOLDER else FileKind.of(row.name)
                            Icon(
                                if (isSelected) Icons.Default.CheckCircle else kindIcon(kind),
                                contentDescription = null,
                                modifier = Modifier.size(40.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                val subtitle = when (row) {
                                    is Row.Folder -> if (row.count == 1) "1 file" else "${row.count} files"
                                    is Row.File -> buildString {
                                        append(Formatter.formatShortFileSize(context, row.entry.size))
                                        if (!row.entry.complete) append(" · Not finished downloading")
                                        else if (row.entry.modified > 0) {
                                            append(" · ")
                                            append(DateUtils.getRelativeTimeSpanString(row.entry.modified * 1000))
                                        }
                                    }
                                }
                                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The gallery's albums: a rounded cover (the newest photo or video) over the folder's name. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumGrid(
    graph: AppGraph,
    albums: List<Album>,
    selected: Set<String>,
    onClick: (Album) -> Unit,
    onLongClick: (Album) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(108.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(albums, key = { it.key }) { album ->
            val isSelected = album.key in selected
            Column(
                Modifier.combinedClickable(onClick = { onClick(album) }, onLongClick = { onLongClick(album) }),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp)),
                ) {
                    GalleryThumbnail(graph, album.cover)
                    if (isSelected) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = "Selected",
                            tint = Color.White,
                            modifier = Modifier.align(Alignment.TopStart).padding(8.dp).size(24.dp),
                        )
                    }
                }
                Text(
                    album.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

/** An album's photos and videos, newest first, in square tiles. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoGrid(
    graph: AppGraph,
    files: List<PrivateEntry>,
    selected: Set<String>,
    onClick: (PrivateEntry) -> Unit,
    onLongClick: (PrivateEntry) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(files, key = { it.id }) { entry ->
            val isSelected = entry.id in selected
            Box(
                Modifier
                    .aspectRatio(1f)
                    .combinedClickable(onClick = { onClick(entry) }, onLongClick = { onLongClick(entry) }),
            ) {
                GalleryThumbnail(graph, entry)
                if (FileKind.of(entry.name) == FileKind.VIDEO) {
                    Icon(
                        Icons.Default.PlayCircle,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.align(Alignment.Center).size(32.dp),
                    )
                }
                if (isSelected) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "Selected",
                        tint = Color.White,
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp).size(24.dp),
                    )
                }
            }
        }
    }
}

/**
 * A photo is drawn from its private copy, so it shows offline and needs nothing from MEGA. A
 * video uses the thumbnail MEGA keeps for it (cached encrypted), or its icon without one.
 */
@Composable
private fun GalleryThumbnail(graph: AppGraph, entry: PrivateEntry) {
    val kind = FileKind.of(entry.name)
    val model by produceState<Any?>(
        if (kind == FileKind.IMAGE) PrivateImage(entry.id) else graph.thumbnails.cached(entry.handle),
        entry.id,
    ) {
        if (value == null) value = runCatching { graph.thumbnails.get(entry.handle) }.getOrNull()
    }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(kindIcon(kind), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (model != null) {
            AsyncImage(model = model, contentDescription = entry.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun Message(text: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
        Spacer(Modifier.size(16.dp))
        Text(text, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Subfolders first, then files, each by name. */
private fun rowsIn(entries: List<PrivateEntry>, path: String): List<Row> {
    val prefix = if (path.isEmpty()) "" else "$path/"
    val folders = HashMap<String, Int>()
    val files = ArrayList<Row.File>()
    for (entry in entries) {
        when {
            entry.path == path -> files += Row.File(entry)
            entry.path.startsWith(prefix) || (path.isEmpty() && entry.path.isNotEmpty()) -> {
                val child = entry.path.removePrefix(prefix).substringBefore('/')
                folders[child] = (folders[child] ?: 0) + 1
            }
        }
    }
    return folders.entries.sortedBy { it.key.lowercase() }.map { Row.Folder(it.key, prefix + it.key, it.value) } +
        files.sortedBy { it.name.lowercase() }
}

/**
 * Every folder at or below [path] that holds photos or videos, as an album (folders inside folders
 * too, side by side, as phone galleries show them), the one with the newest first.
 */
private fun albumsIn(entries: List<PrivateEntry>, path: String): List<Album> {
    val prefix = if (path.isEmpty()) "" else "$path/"
    return entries
        .filter { it.complete && (it.path == path || it.path.startsWith(prefix)) && FileKind.of(it.name) in GALLERY_KINDS }
        .groupBy { it.path }
        .map { (folder, files) ->
            // A photo always has a cover image; a video may not (it uses MEGA's thumbnail).
            val cover = files.filter { FileKind.of(it.name) == FileKind.IMAGE }.maxByOrNull { it.modified } ?: files.maxBy { it.modified }
            Album(folder, folder.substringAfterLast('/').ifEmpty { "Private files" }, cover, files.maxOf { it.modified })
        }
        .sortedByDescending { it.newest }
}

/** The photos and videos directly in [path], newest first. */
private fun albumFiles(entries: List<PrivateEntry>, path: String): List<PrivateEntry> =
    entries.filter { it.complete && it.path == path && FileKind.of(it.name) in GALLERY_KINDS }.sortedByDescending { it.modified }

private val GALLERY_KINDS = setOf(FileKind.IMAGE, FileKind.VIDEO)

/** The private entries next to [entry] (same folder) of the same broad kind, by name: a viewer's playlist. */
fun siblingsOf(entries: List<PrivateEntry>, entry: PrivateEntry, kinds: Set<FileKind>): List<PrivateEntry> =
    entries.filter { it.complete && it.path == entry.path && FileKind.of(it.name) in kinds }.sortedBy { it.name.lowercase() }

private val KeySetSaver = Saver<Set<String>, ArrayList<String>>(save = { ArrayList(it) }, restore = { it.toSet() })
