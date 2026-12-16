package mega.privacy.android.data.filewrapper

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

// The MEGA SDK's Android filesystem layer (megasdk/src/android/androidFileSystem.cpp) reaches its
// files through a Java class it looks up by this exact package and class name, and by the method
// names and JNI signatures below. When the class is present, every file the SDK touches goes
// through it: plain paths as well as content:// URIs. This lets downloads go straight into a folder
// the user picked with the Storage Access Framework, and uploads read picked documents directly,
// without the all-files-access permission. This is our own implementation of that contract.
//
// The SDK calls these on its own threads and clears any Java exception, but each method still
// catches its own failures and reports them the way the native side expects (null, false or -1).

/** One entry of [FileWrapper.getChildrenWithMetadata]; the SDK reads these fields by name. */
class ChildMetadata(
    @JvmField val uri: String,
    @JvmField val name: String,
    @JvmField val isFolder: Boolean,
    @JvmField val size: Long,
    @JvmField val lastModified: Long,
    /** A filesystem path for the entry, or "" when there is none. */
    @JvmField val path: String,
)

/** A file or folder: a plain filesystem path, or a document behind a content:// URI. */
abstract class FileWrapper {
    /** The string the SDK uses to find this entry again: the path, or the document URI. */
    abstract fun getUri(): String

    abstract fun getName(): String

    abstract fun isFolder(): Boolean

    /** The size in bytes of a file; 0 for a folder. Used by the app, not the SDK. */
    abstract fun length(): Long

    /** A filesystem path for this entry, when one is known. */
    abstract fun getPath(): String?

    /** An open descriptor the caller owns and closes; -1 if missing, -2 if access was refused. */
    abstract fun getFileDescriptor(write: Boolean): Int?

    abstract fun getChildrenUris(): List<String>

    /** All children in one query, or null if this folder can't be listed. */
    abstract fun getChildrenWithMetadata(): List<ChildMetadata>?

    /** The URI of the named child, or null if there is none. */
    abstract fun getChildByName(name: String): String?

    /** The named child, created (as a file or a folder) if it doesn't exist yet. */
    abstract fun createChildFile(name: String, isFolder: Boolean): FileWrapper?

    abstract fun getParentFile(): FileWrapper?

    abstract fun deleteFile(): Boolean

    abstract fun deleteFolderIfEmpty(): Boolean

    /**
     * Renames this entry to [newName] inside [parent] (its current folder). Without [overwrite]
     * it fails when that name is taken; with it, a file already there is replaced.
     */
    abstract fun renameOverwrite(parent: String, newName: String, overwrite: Boolean): FileWrapper?

    /** Moves this entry from the folder [sourceParent] into [targetParent], keeping its name. */
    abstract fun moveDocument(sourceParent: String, targetParent: String): FileWrapper?

    /**
     * Walks [names] down from this folder and returns the URI of the last one. Missing entries
     * are created when [create] is set: folders on the way, and the last one as a folder only if
     * [lastIsFolder]. Returns null if an entry is missing and may not be created.
     */
    fun createNestedPath(names: List<String>, create: Boolean, lastIsFolder: Boolean): String? = guard("createNestedPath") {
        var current: FileWrapper = this
        names.forEachIndexed { index, name ->
            val existing = current.getChildByName(name)?.let { getFromUri(it) }
            current = when {
                existing != null -> existing
                !create -> return@guard null
                else -> current.createChildFile(name, index < names.lastIndex || lastIsFolder) ?: return@guard null
            }
        }
        current.getUri()
    }

    override fun toString(): String = getUri()

    companion object {
        private const val TAG = "FileWrapper"
        private const val CONTENT_PREFIX = "content://"

        private lateinit var appContext: Context

        internal val resolver: ContentResolver get() = appContext.contentResolver

        /** Call once at startup, before the SDK touches any file. */
        fun init(context: Context) {
            appContext = context.applicationContext
        }

        /**
         * Opens the app's own sources (URIs that start with [APP_PREFIX]): files the app keeps
         * encrypted, given to the SDK to upload. Set by the app at startup.
         */
        @Volatile
        var appSources: ((String) -> FileWrapper?)? = null

        /** URIs for [appSources]. A content:// URI, so the SDK doesn't treat it as a path. */
        const val APP_PREFIX = "content://dev.megaclient.app/"

        /** The entry at [uri] (a path or a content:// URI), or null if it doesn't exist. */
        @JvmStatic
        fun getFromUri(uri: String): FileWrapper? = guard("getFromUri") {
            if (uri.startsWith(APP_PREFIX)) {
                appSources?.invoke(uri)
            } else if (isPath(uri)) {
                File(uri).takeIf { it.exists() }?.let { PathFile(it) }
            } else {
                SafDocument.open(Uri.parse(uri))
            }
        }

        /** True for a filesystem path, false for a content:// URI. */
        @JvmStatic
        fun isPath(uri: String): Boolean = !uri.startsWith(CONTENT_PREFIX)

        internal inline fun <T> guard(what: String, fallback: T, block: () -> T): T = try {
            block()
        } catch (e: FileNotFoundException) {
            fallback
        } catch (e: Exception) {
            Log.w(TAG, "$what failed", e)
            fallback
        }

        internal inline fun <T> guard(what: String, block: () -> T?): T? = guard(what, null, block)

        internal fun mimeTypeFor(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"

        internal fun descriptor(open: () -> ParcelFileDescriptor?): Int = try {
            open()?.detachFd() ?: -1
        } catch (e: SecurityException) {
            Log.w(TAG, "Access refused", e)
            -2
        } catch (e: FileNotFoundException) {
            -1
        } catch (e: Exception) {
            Log.w(TAG, "Open failed", e)
            -1
        }
    }
}

/** A plain filesystem path. */
private class PathFile(private val file: File) : FileWrapper() {
    override fun getUri(): String = file.path

    override fun getName(): String = file.name

    override fun isFolder(): Boolean = file.isDirectory

    override fun length(): Long = if (file.isFile) file.length() else 0

    override fun getPath(): String = file.path

    override fun getFileDescriptor(write: Boolean): Int? = descriptor {
        val mode = if (write) {
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
        } else {
            ParcelFileDescriptor.MODE_READ_ONLY
        }
        ParcelFileDescriptor.open(file, mode)
    }

    override fun getChildrenUris(): List<String> = file.listFiles()?.map { it.path }.orEmpty()

    override fun getChildrenWithMetadata(): List<ChildMetadata>? = file.listFiles()?.map {
        ChildMetadata(it.path, it.name, it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified(), it.path)
    }

    override fun getChildByName(name: String): String? = File(file, name).takeIf { it.exists() }?.path

    override fun createChildFile(name: String, isFolder: Boolean): FileWrapper? = guard("createChildFile") {
        val child = File(file, name)
        val ok = child.exists() || if (isFolder) child.mkdir() else child.createNewFile()
        if (ok) PathFile(child) else null
    }

    override fun getParentFile(): FileWrapper? = file.parentFile?.takeIf { it.exists() }?.let { PathFile(it) }

    override fun deleteFile(): Boolean = file.isFile && file.delete()

    override fun deleteFolderIfEmpty(): Boolean = file.isDirectory && file.list()?.isEmpty() == true && file.delete()

    override fun renameOverwrite(parent: String, newName: String, overwrite: Boolean): FileWrapper? = guard("rename") {
        val dir = parent.takeIf { isPath(it) && it.isNotEmpty() }?.let(::File) ?: file.parentFile ?: return@guard null
        moveTo(File(dir, newName), overwrite)
    }

    override fun moveDocument(sourceParent: String, targetParent: String): FileWrapper? = guard("move") {
        if (!isPath(targetParent)) return@guard null
        moveTo(File(targetParent, file.name), overwrite = false)
    }

    private fun moveTo(target: File, overwrite: Boolean): FileWrapper? {
        if (target.exists()) {
            if (!overwrite || target.isDirectory) return null
        }
        // rename(2) replaces an existing file atomically.
        return if (file.renameTo(target)) PathFile(target) else null
    }
}

/**
 * A document from a Storage Access Framework provider. Documents inside a picked tree can be
 * listed, created, renamed and deleted; a single picked document can only be read.
 */
private class SafDocument(
    private val uri: Uri,
    private val name: String,
    private val mimeType: String?,
) : FileWrapper() {
    private val documentId: String? = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
    private val inTree: Boolean = DocumentsContract.isTreeUri(uri) && documentId != null
    private val onDeviceStorage: Boolean = uri.authority == EXTERNAL_STORAGE

    override fun getUri(): String = uri.toString()

    override fun getName(): String = name

    override fun isFolder(): Boolean = mimeType == Document.MIME_TYPE_DIR

    override fun length(): Long = if (isFolder()) 0 else guard("length", 0L) {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
        } ?: 0L
    }

    override fun getPath(): String? = if (onDeviceStorage) documentId?.let(::devicePath) else null

    override fun getFileDescriptor(write: Boolean): Int? = descriptor {
        if (isFolder()) {
            // A folder can't be opened through the provider; its real path can, when known.
            getPath()?.let { ParcelFileDescriptor.open(File(it), ParcelFileDescriptor.MODE_READ_ONLY) }
        } else {
            resolver.openFileDescriptor(uri, if (write) "rw" else "r")
        }
    }

    override fun getChildrenUris(): List<String> = getChildrenWithMetadata()?.map { it.uri }.orEmpty()

    override fun getChildrenWithMetadata(): List<ChildMetadata>? = guard("getChildrenWithMetadata") {
        if (!inTree || !isFolder()) return@guard null
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, documentId)
        resolver.query(children, CHILD_COLUMNS, null, null, null)?.use { cursor ->
            val result = ArrayList<ChildMetadata>(cursor.count)
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val isFolder = cursor.getString(2) == Document.MIME_TYPE_DIR
                result += ChildMetadata(
                    uri = DocumentsContract.buildDocumentUriUsingTree(uri, id).toString(),
                    name = cursor.getString(1) ?: continue,
                    isFolder = isFolder,
                    size = if (isFolder || cursor.isNull(3)) 0 else cursor.getLong(3),
                    lastModified = if (cursor.isNull(4)) 0 else cursor.getLong(4),
                    path = (if (onDeviceStorage) devicePath(id) else null).orEmpty(),
                )
            }
            result
        }
    }

    override fun getChildByName(name: String): String? = guard("getChildByName") {
        if (!inTree) return@guard null
        if (onDeviceStorage) {
            // Device storage document ids are paths, so the child's id is known without listing.
            val child = DocumentsContract.buildDocumentUriUsingTree(uri, childId(documentId!!, name))
            return@guard if (exists(child)) child.toString() else null
        }
        getChildrenWithMetadata()?.firstOrNull { it.name == name }?.uri
    }

    override fun createChildFile(name: String, isFolder: Boolean): FileWrapper? = guard("createChildFile") {
        if (!inTree) return@guard null
        getChildByName(name)?.let { return@guard getFromUri(it) }
        val mime = if (isFolder) Document.MIME_TYPE_DIR else mimeTypeFor(name)
        val created = DocumentsContract.createDocument(resolver, uri, mime, name) ?: return@guard null
        open(created)
    }

    override fun getParentFile(): FileWrapper? = guard("getParentFile") {
        val id = documentId ?: return@guard null
        if (!inTree || id == DocumentsContract.getTreeDocumentId(uri)) return@guard null
        val parentId = if (onDeviceStorage) {
            parentId(id) ?: return@guard null
        } else {
            DocumentsContract.findDocumentPath(resolver, uri)?.path?.let { it.getOrNull(it.size - 2) }
                ?: return@guard null
        }
        open(DocumentsContract.buildDocumentUriUsingTree(uri, parentId))
    }

    override fun deleteFile(): Boolean = guard("deleteFile", false) {
        !isFolder() && DocumentsContract.deleteDocument(resolver, uri)
    }

    override fun deleteFolderIfEmpty(): Boolean = guard("deleteFolderIfEmpty", false) {
        isFolder() && getChildrenWithMetadata()?.isEmpty() == true && DocumentsContract.deleteDocument(resolver, uri)
    }

    override fun renameOverwrite(parent: String, newName: String, overwrite: Boolean): FileWrapper? = guard("rename") {
        if (!inTree) return@guard null
        if (newName == name) return@guard this
        val parentDoc = (if (isPath(parent)) null else getFromUri(parent)) ?: getParentFile()
        val existing = parentDoc?.getChildByName(newName)
        if (existing != null) {
            if (!overwrite) return@guard null
            // The provider would pick a new name ("name (1)") rather than replace, so the file
            // already there goes first.
            val old = getFromUri(existing) ?: return@guard null
            if (old.isFolder() || !old.deleteFile()) return@guard null
        }
        val renamed = DocumentsContract.renameDocument(resolver, uri, newName) ?: uri
        open(renamed)
    }

    override fun moveDocument(sourceParent: String, targetParent: String): FileWrapper? = guard("move") {
        if (!inTree || isPath(sourceParent) || isPath(targetParent)) return@guard null
        val moved = DocumentsContract.moveDocument(resolver, uri, Uri.parse(sourceParent), Uri.parse(targetParent))
            ?: return@guard null
        open(moved)
    }

    companion object {
        private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

        private val CHILD_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        /** The document at [uri], or null if it doesn't exist or can't be read. */
        fun open(uri: Uri): SafDocument? {
            // A picked tree's own URI names the tree, not a document in it.
            // (tree URIs are ".../tree/<id>", documents in one ".../tree/<id>/document/<id>").
            val document = if (DocumentsContract.isTreeUri(uri) && uri.pathSegments.size < 4) {
                DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            } else {
                uri
            }
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val row = runCatching {
                resolver.query(document, columns, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) to cursor.getString(1) else null
                }
            }.getOrElse {
                // Some providers only serve the OpenableColumns.
                resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) to null else null
                }
            } ?: return null
            val mime = row.second ?: runCatching { resolver.getType(document) }.getOrNull()
            return SafDocument(document, row.first ?: document.lastPathSegment.orEmpty(), mime)
        }

        private fun exists(document: Uri): Boolean = runCatching {
            resolver.query(document, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() }
        }.getOrNull() == true

        // Device storage document ids look like "primary:Download/mega" or "1A2B-3C4D:Movies".

        private fun childId(parent: String, name: String) = if (parent.endsWith(':')) "$parent$name" else "$parent/$name"

        private fun parentId(id: String): String? {
            val relative = id.substringAfter(':', "")
            if (relative.isEmpty()) return null
            val slash = id.lastIndexOf('/')
            return if (slash > id.indexOf(':')) id.substring(0, slash) else id.substringBefore(':') + ":"
        }

        fun devicePath(id: String): String? {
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
    }
}
