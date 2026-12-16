package dev.megaclient.transfers

import dev.megaclient.settings.ExistingFileAction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import dev.megaclient.crypto.CacheCrypto
import java.io.File

@Serializable
enum class BatchKind { UPLOAD, DOWNLOAD }

@Serializable
enum class BatchPhase {
    /** Walking the source tree, creating folders and writing the plan. */
    PREPARING,

    /** Handing plan entries to the SDK a window at a time. */
    TRANSFERRING,
    DONE,
    CANCELLED,
    FAILED;

    val isFinished: Boolean get() = this == DONE || this == CANCELLED || this == FAILED
}

/**
 * One user-visible transfer (a folder, or a set of picked files). Persisted so it survives
 * restarts: on resume the engine continues from [cursor] in the plan file.
 */
@Serializable
data class BatchRecord(
    val id: String,
    val kind: BatchKind,
    val title: String,
    /** Upload: local paths. Download: node handles. */
    val sources: List<String>,
    /** Upload: remote parent handle. Download: local directory. */
    val target: String,
    val temporarySources: Boolean = false,
    /** Download only: what to do about files already in the destination (fixed at creation). */
    val existingFiles: ExistingFileAction = ExistingFileAction.SKIP,
    /** Download only: if set (Unix seconds), files modified before then are left out. */
    val modifiedSince: Long? = null,
    val phase: BatchPhase = BatchPhase.PREPARING,
    val totalFiles: Long = 0,
    val totalBytes: Long = 0,
    /** Number of plan entries already handed to the SDK. */
    val cursor: Long = 0,
    val completedFiles: Long = 0,
    val failedFiles: Long = 0,
    val completedBytes: Long = 0,
    /** Download only: files left out because an identical copy was already there. */
    val skippedFiles: Long = 0,
    val skippedBytes: Long = 0,
    val error: String? = null,
    /** Download only: files being written from bytes already on the device, not by the SDK. */
    val local: List<PlanEntry> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
)

/**
 * One file to transfer. Upload: [src] is a local path and [dst] the remote parent handle.
 * Download: [src] is the node handle and [dst] the local directory.
 */
@Serializable
data class PlanEntry(
    @SerialName("s") val src: String,
    @SerialName("d") val dst: String,
    @SerialName("z") val size: Long,
    @SerialName("t") val temporary: Boolean = false,
)

/**
 * Transfers and their plans, encrypted with [crypto] (names and paths are in them). Records are
 * whole encrypted files; plans are written a line at a time, each line encrypted on its own.
 */
class BatchStore(private val dir: File, private val crypto: CacheCrypto) {
    val json = Json { ignoreUnknownKeys = true }

    init {
        dir.mkdirs()
    }

    /**
     * Every saved transfer; needs the key. Ones saved unencrypted by an earlier version are
     * encrypted now; ones that can't be read (another account's) are dropped.
     */
    fun loadAll(): List<BatchRecord> {
        val records = ArrayList<BatchRecord>()
        for (file in dir.listFiles().orEmpty()) {
            when {
                file.name.endsWith(".mcs") -> {
                    val record = crypto.readText(file)?.let { runCatching { json.decodeFromString<BatchRecord>(it) }.getOrNull() }
                    if (record != null) records += record else delete(file.name.removeSuffix(".mcs"))
                }
                file.name.endsWith(".json") -> {
                    runCatching { json.decodeFromString<BatchRecord>(file.readText()) }.getOrNull()?.let {
                        records += it
                        save(it)
                        sealPlan(planFile(it.id))
                    }
                    file.delete()
                }
            }
        }
        return records.sortedBy { it.createdAt }
    }

    fun save(record: BatchRecord) {
        crypto.writeText(File(dir, "${record.id}.mcs"), json.encodeToString(record))
    }

    fun delete(id: String) {
        File(dir, "$id.mcs").delete()
        File(dir, "$id.json").delete()
        planFile(id).delete()
    }

    fun planFile(id: String) = File(dir, "$id.plan")

    /** A plan line: an entry, encrypted. */
    fun encodeEntry(entry: PlanEntry): String = crypto.sealLine(json.encodeToString(PlanEntry.serializer(), entry))

    fun decodeEntry(line: String): PlanEntry = json.decodeFromString(PlanEntry.serializer(), crypto.openLine(line))

    /** Encrypts a plan written unencrypted by an earlier version, line by line. */
    private fun sealPlan(plan: File) {
        if (!plan.exists()) return
        val sealed = File(plan.path + ".sealing")
        runCatching {
            sealed.bufferedWriter().use { out ->
                plan.useLines { lines ->
                    lines.forEach { line ->
                        out.write(if (line.startsWith("{")) crypto.sealLine(line) else line)
                        out.newLine()
                    }
                }
            }
            sealed.renameTo(plan)
        }.onFailure { sealed.delete() }
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}
