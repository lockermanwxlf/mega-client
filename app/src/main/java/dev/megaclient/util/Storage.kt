package dev.megaclient.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import dev.megaclient.settings.Settings

/**
 * Local files are reached through the Storage Access Framework: the user picks the download
 * folder (and the files and folders to upload), and the app keeps a lasting grant to them. No
 * broad storage permission is needed.
 */
object Storage {
    private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /** The download folder's tree URI, if one is set and the app may still write to it. */
    fun usableDownloadFolder(context: Context, settings: Settings): String? {
        val folder = settings.downloadFolder.value ?: return null
        val granted = context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == folder && it.isReadPermission && it.isWritePermission
        }
        return folder.takeIf { granted }
    }

    /** Keeps lasting access to a folder picked as the download folder, and gives up the old one's. */
    fun setDownloadFolder(context: Context, settings: Settings, tree: Uri) {
        val resolver = context.contentResolver
        resolver.takePersistableUriPermission(tree, READ_WRITE)
        val old = settings.downloadFolder.value
        settings.setDownloadFolder(tree.toString())
        if (old != null && old != tree.toString()) {
            runCatching { resolver.releasePersistableUriPermission(Uri.parse(old), READ_WRITE) }
        }
    }

    /** Keeps read access to picked documents or folders until their upload has finished. */
    fun keepReadAccess(context: Context, uris: List<Uri>) {
        for (uri in uris) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /** A short, readable name for a picked folder, such as "Download/MEGA" or "SD card: Movies". */
    fun folderLabel(treeUri: String): String {
        val uri = Uri.parse(treeUri)
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return treeUri
        if (uri.authority != "com.android.externalstorage.documents") return id.substringAfterLast('/')
        val volume = id.substringBefore(':')
        val relative = id.substringAfter(':', "")
        return when {
            volume.equals("primary", ignoreCase = true) -> relative.ifEmpty { "Internal storage" }
            relative.isEmpty() -> "SD card"
            else -> "SD card: $relative"
        }
    }

    /**
     * Copies [file] into the download folder [treeUri] as [name] (the folder renames it if the
     * name is taken). Returns false if the folder can't be written.
     */
    /** Writes [input] as a new file named [name] in the folder [treeUri]. Closes [input]. */
    fun saveStream(context: Context, treeUri: String, input: java.io.InputStream, name: String): Boolean = runCatching {
        input.use { source ->
            val tree = Uri.parse(treeUri)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            val target = DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
                ?: return@runCatching false
            context.contentResolver.openOutputStream(target)!!.use { out -> source.copyTo(out, 256 * 1024) }
            true
        }
    }.getOrDefault(false)

    fun saveCopy(context: Context, treeUri: String, file: java.io.File, name: String): Boolean = runCatching {
        val tree = Uri.parse(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val target = DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
            ?: return@runCatching false
        context.contentResolver.openOutputStream(target)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        true
    }.getOrDefault(false)
}
