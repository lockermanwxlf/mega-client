package dev.megaclient.transfers

import dev.megaclient.settings.ExistingFileAction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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

class BatchStore(private val dir: File) {
    val json = Json { ignoreUnknownKeys = true }

    init {
        dir.mkdirs()
    }

    fun loadAll(): List<BatchRecord> =
        dir.listFiles { f -> f.name.endsWith(".json") }
            ?.mapNotNull { runCatching { json.decodeFromString<BatchRecord>(it.readText()) }.getOrNull() }
            ?.sortedBy { it.createdAt }
            .orEmpty()

    fun save(record: BatchRecord) {
        val target = File(dir, "${record.id}.json")
        val tmp = File(dir, "${record.id}.json.tmp")
        tmp.writeText(json.encodeToString(record))
        tmp.renameTo(target)
    }

    fun delete(id: String) {
        File(dir, "$id.json").delete()
        planFile(id).delete()
    }

    fun planFile(id: String) = File(dir, "$id.plan")

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}
