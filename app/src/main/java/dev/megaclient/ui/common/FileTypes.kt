package dev.megaclient.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InstallDesktop
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.ui.graphics.vector.ImageVector
import dev.megaclient.sdk.FileKind

/*
 * What the app knows about file types, by name: whether a file reads as text, its icon and its
 * label. Every screen that shows a file uses these.
 */

/** The icon for anything in a list: a folder, or a file by [typeIcon]. */
fun fileIcon(name: String, isFolder: Boolean = false): ImageVector =
    if (isFolder) Icons.Default.Folder else typeIcon(name)

internal enum class FileType {
    Text, Binary, Unknown;

    companion object {
        fun of(name: String): FileType {
            val ext = extension(name)
            return when {
                ext in textExtensions || name.lowercase() in textNames -> Text
                ext in binaryExtensions -> Binary
                else -> Unknown
            }
        }
    }
}

internal fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

private val codeExtensions = setOf(
    "json", "xml", "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env", "html", "htm",
    "css", "scss", "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "kts", "java", "py", "rb", "go",
    "rs", "c", "h", "cpp", "hpp", "cc", "cs", "swift", "m", "php", "sh", "bash", "zsh", "fish",
    "bat", "cmd", "ps1", "sql", "gradle", "lua", "pl", "r", "dart", "scala", "vue", "svelte",
    "diff", "patch", "log",
)
private val textExtensions = codeExtensions + setOf(
    "txt", "text", "md", "markdown", "csv", "tsv", "srt", "vtt", "ass", "ssa", "nfo", "tex", "rst",
    "org", "adoc", "cue", "m3u", "m3u8", "pls", "url", "desktop",
)
private val textNames = setOf("readme", "license", "makefile", "dockerfile", ".gitignore", "changelog")
private val binaryExtensions = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "epub", "mobi",
    "azw3", "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "tgz", "apk", "aab", "xapk", "exe",
    "msi", "dmg", "pkg", "deb", "rpm", "appimage", "dll", "so", "bin", "iso", "img", "jar", "class",
    "db", "sqlite", "ttf", "otf", "woff", "woff2", "psd", "ai", "sketch", "blend", "obj", "stl",
    "torrent", "key", "numbers", "pages",
)

internal fun isCode(name: String) = extension(name) in codeExtensions

/** The icon for a file, by its type where that's known, else by its kind. */
internal fun typeIcon(name: String): ImageVector = when (extension(name)) {
    "pdf" -> Icons.Default.PictureAsPdf
    "doc", "docx", "odt", "rtf", "pages" -> Icons.Default.Description
    "xls", "xlsx", "ods", "csv", "tsv", "numbers" -> Icons.Default.TableChart
    "ppt", "pptx", "odp", "key" -> Icons.Default.Slideshow
    "epub", "mobi", "azw3" -> Icons.AutoMirrored.Filled.MenuBook
    "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "tgz" -> Icons.Default.FolderZip
    "apk", "aab", "xapk" -> Icons.Default.Android
    "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage" -> Icons.Default.InstallDesktop
    "iso", "img" -> Icons.Default.Album
    "db", "sqlite" -> Icons.Default.Storage
    "ttf", "otf", "woff", "woff2" -> Icons.Default.FontDownload
    in codeExtensions -> Icons.Default.Code
    in textExtensions -> Icons.AutoMirrored.Filled.Article
    else -> when (FileKind.of(name)) {
        FileKind.VIDEO -> Icons.Default.Movie
        FileKind.IMAGE -> Icons.Default.Image
        FileKind.AUDIO -> Icons.Default.AudioFile
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
}

internal fun typeLabel(name: String): String = when (val ext = extension(name)) {
    "pdf" -> "PDF document"
    "doc", "docx", "odt", "rtf", "pages" -> "Document"
    "xls", "xlsx", "ods", "numbers" -> "Spreadsheet"
    "csv", "tsv" -> "Spreadsheet (text)"
    "ppt", "pptx", "odp", "key" -> "Presentation"
    "epub", "mobi", "azw3" -> "E-book"
    "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "tgz" -> "Archive"
    "apk", "aab", "xapk" -> "Android app"
    "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage" -> "Installer"
    "iso", "img" -> "Disk image"
    "db", "sqlite" -> "Database"
    "ttf", "otf", "woff", "woff2" -> "Font"
    in codeExtensions -> "${ext.uppercase()} file"
    in textExtensions -> "Text"
    "" -> "File"
    else -> "${ext.uppercase()} file"
}

