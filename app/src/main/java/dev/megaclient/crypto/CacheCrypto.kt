package dev.megaclient.crypto

import android.util.Base64
import android.util.Log
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.io.InputStream

/** A file in one of the caches, encrypted by [CacheCrypto]. Coil shows one like a File. */
data class SealedFile(val file: File)

/**
 * Encrypts what the app caches (thumbnails, previews, opened photos and text, folder listings,
 * recents, notes, the video cache) with a key derived from the storage key. Like private
 * storage, it survives the phone's lock key being lost: signing in again makes the same key.
 *
 * Until the key is known (locked, or signed out) nothing can be cached or read back, and callers
 * act as if the cache were empty.
 */
class CacheCrypto(private val storageKey: () -> StateFlow<ByteArray?>) {
    @Volatile
    private var derivedFrom: ByteArray? = null

    @Volatile
    private var derived: ByteArray? = null

    /** The cache key, or null if the storage key isn't known yet. */
    fun key(): ByteArray? = derive(storageKey().value)

    /** The cache key, waiting for sign-in or unlock if need be. */
    suspend fun awaitKey(): ByteArray = derive(storageKey().filterNotNull().first())!!

    private fun derive(storage: ByteArray?): ByteArray? {
        if (storage == null) return null
        if (derivedFrom !== storage) {
            derived = Hkdf.derive(storage, "cache v1")
            derivedFrom = storage
        }
        return derived
    }

    fun write(file: File, data: ByteArray): Boolean {
        val key = key() ?: return false
        return runCatching { SegmentedFile.writeSmall(file, key, data) }
            .onFailure { Log.w(TAG, "Couldn't write ${file.name}", it) }
            .isSuccess
    }

    fun read(file: File): ByteArray? {
        if (!file.exists()) return null
        val key = key() ?: return null
        return runCatching { SegmentedFile.readSmall(file, key) }
            .onFailure { Log.w(TAG, "Couldn't read ${file.name}", it) }
            .getOrNull()
    }

    fun writeText(file: File, text: String) = write(file, text.toByteArray(Charsets.UTF_8))

    fun readText(file: File): String? = read(file)?.toString(Charsets.UTF_8)

    /** Encrypts [plain] into [target] and deletes [plain]. False (and both gone) if it can't. */
    fun seal(plain: File, target: File): Boolean {
        try {
            val key = key() ?: return false
            val partial = File(target.path + ".sealing")
            plain.inputStream().use { input -> writeStream(partial, key, input, plain.length()) }
            return partial.renameTo(target)
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't encrypt ${plain.name}", e)
            return false
        } finally {
            plain.delete()
        }
    }

    /**
     * [text] encrypted (AES-GCM, random nonce) as one base64 line, for files written a line at a
     * time. Throws if the key isn't known.
     */
    fun sealLine(text: String): String {
        val key = key() ?: throw IOException("The cache is locked")
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return Base64.encodeToString(nonce + cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    /** A line from [sealLine], decrypted; throws if it can't be. */
    fun openLine(line: String): String {
        val key = key() ?: throw IOException("The cache is locked")
        val bytes = Base64.decode(line, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, NONCE))
        return String(cipher.doFinal(bytes, NONCE, bytes.size - NONCE), Charsets.UTF_8)
    }

    /** A stream of a cached file's contents; throws if it can't be opened. */
    fun open(sealed: SealedFile): InputStream =
        SegmentedFile.open(sealed.file, key() ?: throw IOException("The cache is locked")).stream()

    /** The unencrypted length of a cached file, or -1 if it can't be read. */
    fun length(sealed: SealedFile): Long {
        val key = key() ?: return -1
        return runCatching { SegmentedFile.open(sealed.file, key).use { it.length } }.getOrDefault(-1)
    }

    companion object {
        private const val TAG = "CacheCrypto"
        private const val NONCE = 12
        private val random = java.security.SecureRandom()

        /** Writes [length] bytes of [input] to [file], encrypted segment by segment. */
        fun writeStream(file: File, key: ByteArray, input: InputStream, length: Long, onProgress: (Long) -> Unit = {}) {
            SegmentedFile.create(file, key, length).use { writer ->
                val buffer = ByteArray(SegmentedFile.SEGMENT)
                var done = 0L
                var index = 0L
                while (done < length) {
                    val want = minOf(SegmentedFile.SEGMENT.toLong(), length - done).toInt()
                    var filled = 0
                    while (filled < want) {
                        val n = input.read(buffer, filled, want - filled)
                        if (n < 0) throw IOException("Ended early")
                        filled += n
                    }
                    writer.writeSegment(index++, buffer, filled)
                    done += filled
                    onProgress(done)
                }
                writer.sync()
            }
        }
    }
}
