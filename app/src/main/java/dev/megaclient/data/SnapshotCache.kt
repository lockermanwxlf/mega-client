package dev.megaclient.data

import dev.megaclient.sdk.NodeRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class FolderSnapshot(
    val handle: Long,
    val title: String,
    val rows: List<NodeRow>,
    val savedAt: Long,
)

/**
 * Last-seen listings of recently opened folders, so the app can draw something real on cold
 * start before the SDK has finished logging in (stale-while-revalidate). Only the first page of
 * each folder is kept, which keeps this small even for huge folders.
 */
class SnapshotCache(private val dir: File, private val crypto: dev.megaclient.crypto.CacheCrypto) {
    private val json = Json { ignoreUnknownKeys = true }
    private val rootFile = File(dir, "root")

    init {
        dir.mkdirs()
        // Listings saved before they were encrypted.
        dir.listFiles { f -> f.name.endsWith(".json") }?.forEach { it.delete() }
    }

    /** The account's root handle, remembered so the root listing can be shown before login finishes. */
    var rootHandle: Long?
        get() = rootFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
        set(value) {
            if (value == null) rootFile.delete() else writeAtomically(rootFile, value.toString())
        }

    suspend fun load(handle: Long): FolderSnapshot? = withContext(Dispatchers.IO) {
        val text = crypto.readText(fileFor(handle)) ?: return@withContext null
        runCatching { json.decodeFromString<FolderSnapshot>(text) }.getOrNull()
    }

    suspend fun save(handle: Long, title: String, rows: List<NodeRow>) = withContext(Dispatchers.IO) {
        val snapshot = FolderSnapshot(handle, title, rows.take(MAX_ROWS), System.currentTimeMillis())
        crypto.writeText(fileFor(handle), json.encodeToString(snapshot))
        prune()
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun prune() {
        val files = dir.listFiles { f -> f.name.endsWith(".mcs") } ?: return
        if (files.size <= MAX_FOLDERS) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FOLDERS).forEach { it.delete() }
    }

    private fun fileFor(handle: Long) = File(dir, "$handle.mcs")

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(target)
    }

    private companion object {
        const val MAX_ROWS = 300
        const val MAX_FOLDERS = 200
    }
}
