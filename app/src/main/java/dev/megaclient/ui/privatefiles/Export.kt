package dev.megaclient.ui.privatefiles

import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateEntry
import dev.megaclient.ui.common.rememberDownloadFolder
import dev.megaclient.util.Storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Returns a function that saves decrypted copies of private files into the download folder on
 * the phone (see [rememberDownloadFolder]), for opening in other apps.
 */
@Composable
fun rememberExporter(graph: AppGraph): (List<PrivateEntry>) -> Unit {
    val context = LocalContext.current

    fun export(entries: List<PrivateEntry>, folder: String) {
        Toast.makeText(context, "Saving ${entries.size} to ${Storage.folderLabel(folder)}…", Toast.LENGTH_SHORT).show()
        graph.scope.launch(Dispatchers.IO) {
            val saved = entries.count { entry ->
                runCatching {
                    Storage.saveStream(context, folder, graph.privateFiles.reader(entry).stream(), entry.name)
                }.onFailure { Log.w("Export", "Saving ${entry.name} failed", it) }.getOrDefault(false)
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

    val withFolder = rememberDownloadFolder(graph)
    return remember(graph, withFolder) {
        { entries ->
            val complete = entries.filter { it.complete }
            if (complete.isNotEmpty()) withFolder { folder -> export(complete, folder) }
        }
    }
}
