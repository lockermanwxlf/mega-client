package dev.megaclient.privatefiles

import android.util.Log
import dev.megaclient.crypto.Hkdf
import dev.megaclient.crypto.SegmentedFile
import dev.megaclient.session.SessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID

/** A file kept in private storage. [path] is its folder there ("" at the top, "a/b" below). */
@Serializable
data class PrivateEntry(
    val id: String,
    val handle: Long,
    val name: String,
    val size: Long,
    /** The file's modification time in MEGA, in Unix seconds. */
    val modified: Long,
    val path: String,
    val added: Long,
    val complete: Boolean = false,
    /** While downloading: the parts already written (see [PrivateDownloader]). */
    val doneParts: List<Int> = emptyList(),
)

/**
 * Downloads kept inside the app, encrypted with the storage key (see [SessionManager.storageKey]),
 * instead of in a folder other apps can read. Each account has its own folder, named by a hash
 * of its key; the list of files (names included) is itself encrypted. Until the key is known
 * (locked, or signed out) nothing here can be read.
 */
class PrivateFiles(private val base: File, session: SessionManager, private val scope: CoroutineScope) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    @Volatile
    private var dir: File? = null

    @Volatile
    private var dataKey: ByteArray? = null
    private var indexKey: ByteArray? = null

    private val _entries = MutableStateFlow<List<PrivateEntry>>(emptyList())

    /** Everything stored, downloads in progress included. Empty until the key is known. */
    val entries: StateFlow<List<PrivateEntry>> = _entries.asStateFlow()

    private val _available = MutableStateFlow(false)

    /** Whether the storage key is known, so files can be stored and read. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private var saveJob: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            session.storageKey.map { it?.toList() }.distinctUntilChanged().collect { key ->
                if (key == null) close() else open(key.toByteArray())
            }
        }
    }

    private fun open(storageKey: ByteArray) = synchronized(lock) {
        val folder = File(base, Hkdf.hmac(storageKey, "account folder".toByteArray()).take(8).joinToString("") { "%02x".format(it) })
        folder.mkdirs()
        dir = folder
        dataKey = Hkdf.derive(storageKey, "private files")
        indexKey = Hkdf.derive(storageKey, "private index")
        _entries.value = try {
            indexFile(folder).takeIf { it.exists() }
                ?.let { json.decodeFromString<List<PrivateEntry>>(String(SegmentedFile.readSmall(it, indexKey!!), Charsets.UTF_8)) }
                .orEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Private files list can't be read", e)
            emptyList()
        }
        _available.value = true
    }

    private fun close() = synchronized(lock) {
        saveNow()
        dir = null
        dataKey = null
        indexKey = null
        _entries.value = emptyList()
        _available.value = false
    }

    private fun indexFile(folder: File) = File(folder, "index.mcs")

    private fun dataFile(id: String): File = File(dir ?: throw IOException("Private storage is locked"), "$id.mcs")

    private fun key(): ByteArray = dataKey ?: throw IOException("Private storage is locked")

    /** The complete stored copy of [handle] with this [size], if there is one. */
    fun find(handle: Long, size: Long): PrivateEntry? =
        _entries.value.firstOrNull { it.complete && it.handle == handle && it.size == size }

    /** The complete stored copy of [handle], whatever its size. */
    fun findByHandle(handle: Long): PrivateEntry? = _entries.value.firstOrNull { it.complete && it.handle == handle }

    fun byId(id: String): PrivateEntry? = _entries.value.firstOrNull { it.id == id }

    /** Opens a stored file for reading. Close it when done. */
    fun reader(entry: PrivateEntry): SegmentedFile.Reader = SegmentedFile.open(dataFile(entry.id), key())

    /**
     * The entry to download [handle] into [path]: the unfinished one from before (to resume it)
     * or a new one.
     */
    fun begin(handle: Long, name: String, size: Long, modified: Long, path: String): PrivateEntry = synchronized(lock) {
        _entries.value.firstOrNull { !it.complete && it.handle == handle && it.path == path && it.size == size }
            ?.let { return it }
        val entry = PrivateEntry(UUID.randomUUID().toString(), handle, name, size, modified, path, System.currentTimeMillis())
        update { it + entry }
        entry
    }

    /** A writer for [entry]'s file: the one started before if parts are done, or a new one. */
    fun writer(entry: PrivateEntry): SegmentedFile.Writer {
        val file = dataFile(entry.id)
        if (entry.doneParts.isNotEmpty() && file.exists()) {
            runCatching { return SegmentedFile.reopen(file, key()) }
        }
        if (entry.doneParts.isNotEmpty()) setParts(entry.id, emptyList())
        return SegmentedFile.create(file, key(), entry.size)
    }

    fun setParts(id: String, parts: List<Int>) = update { list -> list.map { if (it.id == id) it.copy(doneParts = parts) else it } }

    fun partDone(id: String, part: Int) = update { list ->
        list.map { if (it.id == id && part !in it.doneParts) it.copy(doneParts = it.doneParts + part) else it }
    }

    fun completed(id: String) = update { list -> list.map { if (it.id == id) it.copy(complete = true, doneParts = emptyList()) else it } }

    /** Deletes these files (finished or not). */
    fun delete(ids: Collection<String>) {
        val gone = ids.toSet()
        update { list -> list.filter { it.id !in gone } }
        for (id in gone) runCatching { dataFile(id).delete() }
    }

    /** Bytes used on the device by this account's files. */
    fun bytesUsed(): Long = dir?.listFiles()?.sumOf { it.length() } ?: 0L

    /** Deletes every account's private files, including ones that can't be opened now. */
    fun deleteEverything() = synchronized(lock) {
        _entries.value = emptyList()
        base.listFiles()?.forEach { it.deleteRecursively() }
        dir?.mkdirs()
        saveNow()
    }

    private fun update(change: (List<PrivateEntry>) -> List<PrivateEntry>) {
        synchronized(lock) { _entries.value = change(_entries.value) }
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(SAVE_DELAY_MS)
            synchronized(lock) { saveNow() }
        }
    }

    /** Caller holds [lock]. */
    private fun saveNow() {
        val folder = dir ?: return
        val key = indexKey ?: return
        runCatching {
            SegmentedFile.writeSmall(indexFile(folder), key, json.encodeToString(_entries.value).toByteArray(Charsets.UTF_8))
        }.onFailure { Log.e(TAG, "Saving the private files list failed", it) }
    }

    private companion object {
        const val TAG = "PrivateFiles"
        const val SAVE_DELAY_MS = 1000L
    }
}
