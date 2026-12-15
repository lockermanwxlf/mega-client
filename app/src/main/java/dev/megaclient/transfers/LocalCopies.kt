package dev.megaclient.transfers

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mega.privacy.android.data.filewrapper.FileWrapper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Where downloaded files were saved, so a file already on the device can be played or copied
 * from there instead of fetched again (which would use transfer quota). An entry only counts
 * while the file is still there at the same size.
 */
class LocalCopies(private val file: File, private val scope: CoroutineScope) {
    @Serializable
    private data class Entry(val uri: String, val size: Long)

    private val json = Json { ignoreUnknownKeys = true }
    private val entries = ConcurrentHashMap<Long, Entry>()
    private var pendingSave: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (file.exists()) entries.putAll(json.decodeFromString<Map<Long, Entry>>(file.readText()))
            }.onFailure { Log.w(TAG, "Couldn't read the list of downloaded files", it) }
        }
    }

    /** Cheap: safe on the SDK's callback thread. */
    fun put(handle: Long, uri: String, size: Long) {
        entries[handle] = Entry(uri, size)
        scheduleSave()
    }

    /** The saved copy of [handle], if it's still there and [size] bytes long. Does I/O. */
    fun find(handle: Long, size: Long): String? {
        val entry = entries[handle] ?: return null
        val length = if (entry.size == size) FileWrapper.getFromUri(entry.uri)?.takeIf { !it.isFolder() }?.length() else null
        if (length == size) return entry.uri
        entries.remove(handle, entry)
        scheduleSave()
        return null
    }

    /** [find]'s result as a URI a player can open. */
    fun playable(handle: Long, size: Long): Uri? = find(handle, size)?.let {
        if (FileWrapper.isPath(it)) Uri.fromFile(File(it)) else Uri.parse(it)
    }

    fun clear() {
        entries.clear()
        scheduleSave()
    }

    private fun scheduleSave() {
        if (pendingSave?.isActive == true) return
        pendingSave = scope.launch(Dispatchers.IO) {
            delay(SAVE_DELAY_MS)
            runCatching {
                val tmp = File(file.path + ".tmp")
                tmp.writeText(json.encodeToString(HashMap(entries)))
                tmp.renameTo(file)
            }.onFailure { Log.w(TAG, "Couldn't save the list of downloaded files", it) }
        }
    }

    private companion object {
        const val TAG = "LocalCopies"
        const val SAVE_DELAY_MS = 2000L
    }
}
