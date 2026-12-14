package dev.megaclient.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.megaclient.AppGraph
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaNode
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

private data class PickerFolder(val handle: Long, val name: String)

/**
 * A full-screen folder browser starting at the cloud drive's root. [confirmLabel] names the
 * button that picks the folder being shown; the root itself can't be picked.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderPickerDialog(
    graph: AppGraph,
    title: String,
    confirmLabel: String,
    onPick: (handle: Long, name: String) -> Unit,
    onDismiss: () -> Unit,
) {
    // The folders opened so far; the last one is shown.
    var path by remember { mutableStateOf(listOf<PickerFolder>()) }
    var children by remember { mutableStateOf<List<PickerFolder>?>(null) }

    LaunchedEffect(Unit) {
        graph.session.awaitReady()
        val root = graph.sdk.read { rootNode?.handle } ?: return@LaunchedEffect
        path = listOf(PickerFolder(root, "Cloud drive"))
    }
    val current = path.lastOrNull()
    LaunchedEffect(current?.handle) {
        val folder = current ?: return@LaunchedEffect
        children = null
        children = graph.sdk.read {
            val filter = MegaSearchFilter.createInstance().apply {
                byLocationHandle(folder.handle)
                byNodeType(MegaNode.TYPE_FOLDER)
            }
            getChildren(filter, MegaApiJava.ORDER_DEFAULT_ASC, null, MegaSearchPage.createInstance(0, MAX_FOLDERS))
                .map { PickerFolder(it.handle, it.name ?: "") }
        }
    }

    fun up() {
        if (path.size > 1) path = path.dropLast(1) else onDismiss()
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BackHandler { up() }
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = ::up) {
                            if (path.size > 1) Icon(Icons.AutoMirrored.Filled.ArrowBack, "Up")
                            else Icon(Icons.Default.Close, "Cancel")
                        }
                    },
                    title = {
                        Column {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Text(
                                path.joinToString(" / ") { it.name },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                            )
                        }
                    },
                )
            },
            bottomBar = {
                Column(Modifier.navigationBarsPadding()) {
                    HorizontalDivider()
                    Button(
                        onClick = { current?.let { onPick(it.handle, it.name) } },
                        enabled = path.size > 1,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Text(
                            if (path.size > 1) "$confirmLabel “${current?.name}”" else "Open a folder to pick it",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                val list = children
                when {
                    list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    list.isEmpty() -> Text(
                        "No folders inside",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        items(list, key = { it.handle }) { folder ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { path = path + folder }
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(16.dp))
                                Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val MAX_FOLDERS = 2000L
