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
import androidx.compose.runtime.saveable.rememberSaveable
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

    // The download waiting for a folder to be picked; saved across configuration changes.
    var pendingHandles by rememberSaveable { mutableStateOf<LongArray?>(null) }
    var pendingTitle by rememberSaveable { mutableStateOf("") }
    var pendingSince by rememberSaveable { mutableStateOf<Long?>(null) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val handles = pendingHandles
        pendingHandles = null
        if (uri == null || handles == null) return@rememberLauncherForActivityResult
        Storage.setDownloadFolder(context, graph.settings, uri)
        start(handles.toList(), pendingTitle, pendingSince, uri.toString())
    }

    return remember(graph) {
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
            val folder = Storage.usableDownloadFolder(context, graph.settings)
            if (folder != null) {
                start(handles, title, modifiedSince, folder)
            } else {
                pendingHandles = handles.toLongArray()
                pendingTitle = title
                pendingSince = modifiedSince
                Toast.makeText(context, "Choose a folder for downloads", Toast.LENGTH_SHORT).show()
                pickFolder.launch(null)
            }
        }
    }
}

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
