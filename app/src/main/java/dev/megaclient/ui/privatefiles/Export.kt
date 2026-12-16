package dev.megaclient.ui.privatefiles

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateEntry
import dev.megaclient.util.Storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Returns a function that saves decrypted copies of private files into the download folder on
 * the phone (asking for the folder first if there isn't one), for opening in other apps.
 */
@Composable
fun rememberExporter(graph: AppGraph): (List<PrivateEntry>) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<List<PrivateEntry>?>(null) }

    fun export(entries: List<PrivateEntry>, folder: String) {
        Toast.makeText(context, "Saving ${entries.size} to ${Storage.folderLabel(folder)}…", Toast.LENGTH_SHORT).show()
        graph.scope.launch(Dispatchers.IO) {
            val saved = entries.count { entry ->
                runCatching {
                    Storage.saveStream(context, folder, graph.privateFiles.reader(entry).stream(), entry.name)
                }.getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                val message = when {
                    saved == entries.size -> if (saved == 1) "Saved ${entries[0].name} to ${Storage.folderLabel(folder)}"
                    else "Saved $saved files to ${Storage.folderLabel(folder)}"
                    else -> "Saved $saved of ${entries.size} files"
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        val entries = pending
        pending = null
        if (uri == null || entries == null) return@rememberLauncherForActivityResult
        Storage.setDownloadFolder(context, graph.settings, uri)
        export(entries, uri.toString())
    }

    return remember(graph) {
        { entries ->
            val complete = entries.filter { it.complete }
            val folder = Storage.usableDownloadFolder(context, graph.settings)
            when {
                complete.isEmpty() -> Unit
                folder != null -> export(complete, folder)
                else -> {
                    pending = complete
                    Toast.makeText(context, "Choose a folder to save to", Toast.LENGTH_SHORT).show()
                    pickFolder.launch(null)
                }
            }
        }
    }
}
