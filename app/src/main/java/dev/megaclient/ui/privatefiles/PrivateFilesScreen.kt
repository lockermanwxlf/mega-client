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

/**
 * The files saved in private storage, by folder ([path], "" at the top). They open in the app's
 * own viewers, decrypted as they're read, and work without a connection.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PrivateFilesScreen(
    graph: AppGraph,
    path: String,
    onBack: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpen: (PrivateEntry) -> Unit,
) {
    val context = LocalContext.current
    val entries by graph.privateFiles.entries.collectAsStateWithLifecycle()
    val available by graph.privateFiles.available.collectAsStateWithLifecycle()
    val export = rememberExporter(graph)
    val rows = remember(entries, path) { rowsIn(entries, path) }
    var selected by rememberSaveable(stateSaver = KeySetSaver) { mutableStateOf(emptySet<String>()) }
    val selecting = selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    var confirmDelete by remember { mutableStateOf<List<PrivateEntry>?>(null) }

    /** The files a selection covers, folders included with everything in them. */
    fun selectedEntries(): List<PrivateEntry> = rows.filter { it.key in selected }.flatMap { row ->
        when (row) {
            is Row.File -> listOf(row.entry)
            is Row.Folder -> entries.filter { it.path == row.path || it.path.startsWith(row.path + "/") }
        }
    }

    fun toggle(row: Row) {
        selected = if (row.key in selected) selected - row.key else selected + row.key
    }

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
                        IconButton(onClick = { selected = rows.mapTo(HashSet()) { it.key } }) {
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
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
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

/** The private entries next to [entry] (same folder) of the same broad kind, by name: a viewer's playlist. */
fun siblingsOf(entries: List<PrivateEntry>, entry: PrivateEntry, kinds: Set<FileKind>): List<PrivateEntry> =
    entries.filter { it.complete && it.path == entry.path && FileKind.of(it.name) in kinds }.sortedBy { it.name.lowercase() }

private val KeySetSaver = Saver<Set<String>, ArrayList<String>>(save = { ArrayList(it) }, restore = { it.toSet() })
