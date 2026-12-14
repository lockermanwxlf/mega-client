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
    val context = LocalContext.current

    fun start(handle: Long, name: String, folder: String) {
        val cached = graph.originals.cached(handle)
        if (cached != null) {
            // Already on the device (viewed at full quality): copy it, no transfer quota used.
            graph.scope.launch {
                val saved = Storage.saveCopy(context, folder, cached, name)
                withContext(Dispatchers.Main) {
                    val message = if (saved) "Saved to ${Storage.folderLabel(folder)}" else "Couldn't save $name"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        graph.transfers.download(listOf(handle), folder, name)
        Toast.makeText(context, "Downloading to ${Storage.folderLabel(folder)}", Toast.LENGTH_SHORT).show()
    }

    // The item waiting for a download folder to be picked; saved across configuration changes.
    var pendingHandle by rememberSaveable { mutableStateOf<Long?>(null) }
    var pendingName by rememberSaveable { mutableStateOf("") }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val handle = pendingHandle
        pendingHandle = null
        if (uri == null || handle == null) return@rememberLauncherForActivityResult
        Storage.setDownloadFolder(context, graph.settings, uri)
        start(handle, pendingName, uri.toString())
    }

    return remember(graph) {
        { handle, name ->
            val folder = Storage.usableDownloadFolder(context, graph.settings)
            if (folder != null) {
                start(handle, name, folder)
            } else {
                pendingHandle = handle
                pendingName = name
                Toast.makeText(context, "Choose a folder for downloads", Toast.LENGTH_SHORT).show()
                pickFolder.launch(null)
            }
        }
    }
}

/** The ⋮ menu shared by the main screens: update check, settings, sign out. */
@Composable
fun AppOverflowMenu(graph: AppGraph, onOpenSettings: () -> Unit, onSignOut: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "More") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (BuildConfig.UPDATES_ENABLED) {
                DropdownMenuItem(text = { Text("Check for updates") }, onClick = {
                    open = false
                    graph.updater.check()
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
