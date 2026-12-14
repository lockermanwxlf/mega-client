package dev.megaclient.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import java.io.File

/**
 * The SDK reads and writes real file paths. Picked documents are mapped back to paths when they
 * live on device storage; anything else is copied into the cache first.
 */
object Storage {
    fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

    fun allFilesAccessIntent(context: Context) = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )

    fun defaultDownloadDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "mega-client")

    /** Maps an OpenDocumentTree result to a filesystem path, for trees on device storage. */
    fun treeUriToPath(uri: Uri): String? {
        if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return documentIdToPath(DocumentsContract.getTreeDocumentId(uri))
    }

    /** Maps a picked document to a filesystem path, when it comes from device storage. */
    fun documentUriToPath(uri: Uri): String? {
        if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return documentIdToPath(DocumentsContract.getDocumentId(uri))
    }

    /** Copies a document that has no filesystem path into the cache, for a temporary upload. */
    fun copyToCache(context: Context, uri: Uri): File? {
        val name = displayName(context, uri) ?: "upload"
        val dir = File(context.cacheDir, "uploads/${System.nanoTime()}").apply { mkdirs() }
        val target = File(dir, name)
        val input = context.contentResolver.openInputStream(uri) ?: return null
        input.use { src -> target.outputStream().use { src.copyTo(it) } }
        return target
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    // Document ids look like "primary:DCIM/Camera" or "1A2B-3C4D:Movies".
    private fun documentIdToPath(id: String): String? {
        val volume = id.substringBefore(':', "")
        if (volume.isEmpty()) return null
        val relative = id.substringAfter(':', "")
        val root = if (volume.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory().path
        } else {
            "/storage/$volume"
        }
        return if (relative.isEmpty()) root else "$root/$relative"
    }

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
}
