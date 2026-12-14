package dev.megaclient.sdk

import kotlinx.serialization.Serializable
import nz.mega.sdk.MegaNode

/** A plain copy of what a listing row needs. Built from a MegaNode without touching the SDK lock. */
@Serializable
data class NodeRow(
    val handle: Long,
    val name: String,
    val isFolder: Boolean,
    val size: Long,
    val modified: Long,
    /** When it was added to the drive (seconds); 0 in snapshots saved before this was kept. */
    val created: Long = 0,
    val hasThumbnail: Boolean,
    val hasPreview: Boolean,
) {
    val kind: FileKind get() = if (isFolder) FileKind.FOLDER else FileKind.of(name)
}

fun MegaNode.toRow() = NodeRow(
    handle = handle,
    name = name ?: "",
    isFolder = isFolder,
    size = if (isFolder) 0 else size,
    modified = modificationTime,
    created = creationTime,
    hasThumbnail = hasThumbnail(),
    hasPreview = hasPreview(),
)

enum class FileKind {
    FOLDER, VIDEO, IMAGE, AUDIO, DOCUMENT, ARCHIVE, OTHER;

    companion object {
        private val video = setOf("mp4", "m4v", "mkv", "mov", "webm", "avi", "wmv", "flv", "3gp", "ts", "mts", "m2ts", "mpg", "mpeg")
        private val image = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff", "avif", "dng", "cr2", "nef", "arw")
        private val audio = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "wma", "alac")
        private val document = setOf("pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "csv", "rtf", "epub")
        private val archive = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst")

        fun of(name: String): FileKind {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                in video -> VIDEO
                in image -> IMAGE
                in audio -> AUDIO
                in document -> DOCUMENT
                in archive -> ARCHIVE
                else -> OTHER
            }
        }
    }
}
