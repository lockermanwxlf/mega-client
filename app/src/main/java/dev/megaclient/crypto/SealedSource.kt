package dev.megaclient.crypto

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import mega.privacy.android.data.filewrapper.ChildMetadata
import mega.privacy.android.data.filewrapper.FileWrapper
import java.io.File
import java.io.IOException

/**
 * An encrypted file ([CacheCrypto]) the SDK can upload without it ever being decrypted to disk.
 * The SDK opens files to upload through [FileWrapper]; this one hands it a proxy file descriptor
 * whose reads are decrypted as they're made.
 */
class SealedSource private constructor(
    private val file: File,
    private val crypto: CacheCrypto,
    private val storage: StorageManager,
) : FileWrapper() {

    override fun getUri(): String = uriFor(file)

    override fun getName(): String = file.name

    override fun isFolder(): Boolean = false

    override fun length(): Long = crypto.length(SealedFile(file)).coerceAtLeast(0)

    override fun getPath(): String? = null

    override fun getFileDescriptor(write: Boolean): Int? {
        if (write) return -1
        val key = crypto.key() ?: return -1
        return try {
            val reader = SegmentedFile.open(file, key)
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, Callback(reader), handler).detachFd()
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't open ${file.name}", e)
            -1
        }
    }

    override fun getChildrenUris(): List<String> = emptyList()

    override fun getChildrenWithMetadata(): List<ChildMetadata>? = null

    override fun getChildByName(name: String): String? = null

    override fun createChildFile(name: String, isFolder: Boolean): FileWrapper? = null

    override fun getParentFile(): FileWrapper? = null

    /** The SDK deletes a temporary source once it's uploaded. */
    override fun deleteFile(): Boolean = file.delete()

    override fun deleteFolderIfEmpty(): Boolean = false

    override fun renameOverwrite(parent: String, newName: String, overwrite: Boolean): FileWrapper? = null

    override fun moveDocument(sourceParent: String, targetParent: String): FileWrapper? = null

    /** Reads are decrypted as they're made; called on [handler]'s thread, one at a time. */
    private class Callback(private val reader: SegmentedFile.Reader) : ProxyFileDescriptorCallback() {
        override fun onGetSize(): Long = reader.length

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            var done = 0
            try {
                while (done < size) {
                    val n = reader.read(offset + done, data, done, size - done)
                    if (n <= 0) break
                    done += n
                }
            } catch (e: IOException) {
                Log.w(TAG, "Read failed", e)
                throw ErrnoException("onRead", OsConstants.EIO)
            }
            return done
        }

        override fun onRelease() = reader.close()
    }

    companion object {
        private const val TAG = "SealedSource"

        private val handler by lazy { Handler(HandlerThread("SealedSource").apply { start() }.looper) }

        /** The URI the SDK is given for [file]. */
        fun uriFor(file: File): String = FileWrapper.APP_PREFIX + "sealed" + file.absolutePath

        /** Lets the SDK open the URIs [uriFor] makes. Call once at startup. */
        fun register(context: Context, crypto: CacheCrypto) {
            val storage = context.getSystemService(StorageManager::class.java)
            val prefix = FileWrapper.APP_PREFIX + "sealed"
            FileWrapper.appSources = { uri ->
                if (uri.startsWith(prefix)) {
                    File(uri.removePrefix(prefix)).takeIf { it.isFile }?.let { SealedSource(it, crypto, storage) }
                } else {
                    null
                }
            }
        }
    }
}
