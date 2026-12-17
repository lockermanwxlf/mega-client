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
    /**
     * A photo's or video's size as shown (turned upright), measured once it's stored, and a
     * video's length in milliseconds. 0 until measured; -1 if it couldn't be.
     */
    val width: Int = 0,
    val height: Int = 0,
    val duration: Long = 0,
)

/**
 * Downloads kept inside the app, encrypted with the storage key (see [SessionManager.storageKey]),
 * instead of in a folder other apps can read. Each account has its own folder, named by a hash
 * of its key; the list of files (names included) is itself encrypted. Until the key is known
 * (locked, or signed out) nothing here can be read.
 *
 * A file being downloaded lives in the folder's [SINK_FOLDER] subfolder, where the SDK's
 * transfer queue hands its bytes to [PrivateSink]; once complete it moves up next to the others.
 */
class PrivateFiles(private val base: File, session: SessionManager, private val scope: CoroutineScope) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    @Volatile
    private var dir: File? = null

    @Volatile
    private var dataKey: ByteArray? = null
    private var indexKey: ByteArray? = null

    @Volatile
    private var partialKey: ByteArray? = null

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
        File(folder, SINK_FOLDER).mkdirs()
        dir = folder
        dataKey = Hkdf.derive(storageKey, "private files")
        indexKey = Hkdf.derive(storageKey, "private index")
        partialKey = Hkdf.derive(storageKey, "private partial segments")
        val loaded = try {
            indexFile(folder).takeIf { it.exists() }
                ?.let { json.decodeFromString<List<PrivateEntry>>(String(SegmentedFile.readSmall(it, indexKey!!), Charsets.UTF_8)) }
                .orEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Private files list can't be read", e)
            emptyList()
        }
        // A download is complete once its file is moved into place; the list saying so is
        // written a moment later, so the app may have stopped in between.
        val healed = loaded.map { entry ->
            if (!entry.complete && isWhole(folder, entry.id)) entry.copy(complete = true) else entry
        }
        _entries.value = healed
        _available.value = true
        if (healed != loaded) saveNow()
    }

    /** Whether [id]'s file is in place with every segment written. */
    private fun isWhole(folder: File, id: String): Boolean {
        val file = File(folder, "$id.mcs")
        if (!file.exists() || File(File(folder, SINK_FOLDER), id).exists()) return false
        return runCatching { SegmentedFile.reopen(file, dataKey!!).use { it.isWhole() } }.getOrDefault(false)
    }

    private fun close() = synchronized(lock) {
        saveNow()
        dir = null
        dataKey = null
        indexKey = null
        partialKey = null
        _entries.value = emptyList()
        _available.value = false
    }

    private fun indexFile(folder: File) = File(folder, "index.mcs")

    private fun folder(): File = dir ?: throw IOException("Private storage is locked")

    private fun dataFile(id: String): File = File(folder(), "$id.mcs")

    /** A video's first frame, encrypted, shown as its preview. */
    internal fun frameFile(id: String): File = File(folder(), "$id.frame")

    /** Records what [PrivateMedia] measured of [id]. */
    internal fun setMeasured(id: String, width: Int, height: Int, duration: Long) = update { list ->
        list.map { if (it.id == id) it.copy(width = width, height = height, duration = duration) else it }
    }

    /** Where [id] is written while it downloads. */
    internal fun sinkFile(id: String): File = File(File(folder(), SINK_FOLDER), id)

    /** Where [PrivateSink] keeps [id]'s partly received segments while it downloads. */
    internal fun partialFile(id: String): File = File(File(folder(), SINK_FOLDER), "$id.partial")

    /**
     * The folder to give the SDK as a download's target, with the entry's id as the file name,
     * so the transfer queue hands the bytes to [PrivateSink]. Null while locked.
     */
    fun sinkFolder(): String? = dir?.let { File(it, SINK_FOLDER).path + "/" }

    internal fun key(): ByteArray = dataKey ?: throw IOException("Private storage is locked")

    internal fun partialKey(): ByteArray = partialKey ?: throw IOException("Private storage is locked")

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

    /** Moves [id]'s finished file into place and marks it complete. */
    internal fun completed(id: String) {
        if (!sinkFile(id).renameTo(dataFile(id))) throw IOException("Couldn't move $id into place")
        partialFile(id).delete()
        update { list -> list.map { if (it.id == id) it.copy(complete = true) else it } }
    }

    /** Deletes these files (finished or not). */
    fun delete(ids: Collection<String>) {
        val gone = ids.toSet()
        update { list -> list.filter { it.id !in gone } }
        for (id in gone) {
            runCatching { dataFile(id).delete() }
            runCatching { sinkFile(id).delete() }
            runCatching { partialFile(id).delete() }
            runCatching { frameFile(id).delete() }
        }
    }

    /** Bytes used on the device by this account's files, downloads in progress included. */
    fun bytesUsed(): Long = dir?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    /** Deletes every account's private files, including ones that can't be opened now. */
    fun deleteEverything() = synchronized(lock) {
        _entries.value = emptyList()
        base.listFiles()?.forEach { it.deleteRecursively() }
        dir?.let { File(it, SINK_FOLDER).mkdirs() }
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

    companion object {
        private const val TAG = "PrivateFiles"
        private const val SAVE_DELAY_MS = 1000L

        /** The SDK hands over, rather than writes, downloads into a folder by this name. */
        const val SINK_FOLDER = "mega-client-sink"
    }
}
