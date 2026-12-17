package dev.megaclient.ui.common

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.megaclient.AppGraph
import dev.megaclient.BuildConfig
import dev.megaclient.util.Storage

/**
 * Returns a function that downloads a node into the download folder. The first time (or when
 * the folder's access was lost) it asks the user to pick the folder, then continues.
 */
@Composable
fun rememberDownloader(graph: AppGraph): (handle: Long, name: String) -> Unit {
    val many = rememberBatchDownloader(graph)
    return remember(many) { { handle, name -> many(listOf(handle), name, null) } }
}

/**
 * Like [rememberDownloader], for several nodes at once (files and folders) downloaded as one
 * transfer. With modifiedSince (Unix seconds), only files modified since then are downloaded.
 *
 * This is the one place that decides where a download goes: private storage when that setting
 * is on, otherwise the phone's download folder. Every download in the app goes through here.
 */
@Composable
fun rememberBatchDownloader(graph: AppGraph): (handles: List<Long>, title: String, modifiedSince: Long?) -> Unit {
    val context = LocalContext.current

    fun start(handles: List<Long>, title: String, modifiedSince: Long?, folder: String) {
        val cached = handles.singleOrNull()?.let { graph.originals.cached(it) }
        if (cached != null && modifiedSince == null) {
            // Already on the device (viewed at full quality): copy it, no transfer quota used.
            graph.scope.launch {
                val saved = runCatching { graph.cacheCrypto.open(cached) }
                    .map { Storage.saveStream(context, folder, it, title) }
                    .getOrDefault(false)
                withContext(Dispatchers.Main) {
                    val message = if (saved) "Saved to ${Storage.folderLabel(folder)}" else "Couldn't save $title"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        graph.transfers.download(handles, folder, title, modifiedSince)
        Toast.makeText(context, "Downloading to ${Storage.folderLabel(folder)}", Toast.LENGTH_SHORT).show()
    }

    val withFolder = rememberDownloadFolder(graph)

    return remember(graph, withFolder) {
        download@{ handles, title, modifiedSince ->
            if (graph.settings.downloadToPrivate.value) {
                if (graph.privateFiles.available.value) {
                    graph.transfers.download(handles, dev.megaclient.transfers.TransferEngine.PRIVATE_TARGET, title, modifiedSince)
                    Toast.makeText(context, "Saving to private storage", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Private storage opens once you're signed in", Toast.LENGTH_SHORT).show()
                }
                return@download
            }
            withFolder { folder -> start(handles, title, modifiedSince, folder) }
        }
    }
}

/**
 * Returns a function that runs an action with the phone's download folder. When there's no
 * folder yet, or access to it was lost, the user picks one first (it becomes the download
 * folder) and the action runs then. Everything that saves to the phone goes through here.
 */
@Composable
fun rememberDownloadFolder(graph: AppGraph): (action: (folder: String) -> Unit) -> Unit {
    val context = LocalContext.current
    // The action waiting for a folder to be picked. Rotation doesn't recreate the activity.
    var pending by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val action = pending
        pending = null
        if (uri == null || action == null) return@rememberLauncherForActivityResult
        Storage.setDownloadFolder(context, graph.settings, uri)
        action(uri.toString())
    }
    return remember(graph, pickFolder) {
        { action ->
            val folder = Storage.usableDownloadFolder(context, graph.settings)
            if (folder != null) {
                action(folder)
            } else {
                pending = action
                Toast.makeText(context, "Choose a folder for downloads", Toast.LENGTH_SHORT).show()
                pickFolder.launch(null)
            }
        }
    }
}

/**
 * The save button of the photo, video and file viewers. A file opened from private storage is
 * saved to the phone's download folder (that's what saving it means there); anything else is
 * downloaded like any other download.
 */
@Composable
fun rememberViewerSave(graph: AppGraph): (handle: Long, name: String, privateId: String?) -> Unit {
    val download = rememberDownloader(graph)
    val export = dev.megaclient.ui.privatefiles.rememberExporter(graph)
    return remember(download, export) {
        { handle, name, privateId ->
            val entry = privateId?.let(graph.privateFiles::byId)
            if (entry != null) export(listOf(entry)) else download(handle, name)
        }
    }
}

/** The viewers' save button's label, matching [rememberViewerSave]. */
fun viewerSaveLabel(privateId: String?) = if (privateId != null) "Save to phone folder" else "Download"

/** Opens a node from the drive in its viewer (a folder in the drive); provided by the navigation host. */
fun interface NodeOpener {
    /**
     * [parent] is the folder it's in, which a song plays through. [shown] is the list it was
     * tapped in, in the order shown, where that isn't the folder in the drive's order: the viewer
     * swipes through its photos and videos.
     */
    fun open(handle: Long, kind: dev.megaclient.sdk.FileKind, parent: Long, shown: List<dev.megaclient.sdk.NodeRow>?)
}

val LocalOpenNode = androidx.compose.runtime.staticCompositionLocalOf<NodeOpener> { NodeOpener { _, _, _, _ -> } }

/** Opens the private files screen; provided by the navigation host. */
val LocalOpenPrivateFiles = androidx.compose.runtime.staticCompositionLocalOf<() -> Unit> { {} }

/** The ⋮ menu shared by the main screens: update check, settings, sign out. */
@Composable
fun AppOverflowMenu(graph: AppGraph, onOpenSettings: () -> Unit, onSignOut: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val openPrivateFiles = LocalOpenPrivateFiles.current
    // With private downloads on, private files have their own tab instead.
    val privateTab by graph.settings.downloadToPrivate.collectAsStateWithLifecycle()
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "More") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (BuildConfig.UPDATES_ENABLED) {
                DropdownMenuItem(text = { Text("Check for updates") }, onClick = {
                    open = false
                    graph.updater.check()
                })
            }
            if (!privateTab) {
                DropdownMenuItem(text = { Text("Private files") }, onClick = {
                    open = false
                    openPrivateFiles()
                })
            }
            DropdownMenuItem(text = { Text("Settings") }, onClick = {
                open = false
                onOpenSettings()
            })
            DropdownMenuItem(text = { Text("Sign out") }, onClick = {
                open = false
                onSignOut()
            })
        }
    }
}

/** "0:07", "12:03", "1:02:03". */
fun durationText(millis: Long): String {
    val total = (millis + 500) / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
