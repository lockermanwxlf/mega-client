package dev.megaclient.session

import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps the MEGA session (what dumpSession returns, which signs in without the password) out of
 * plain sight. It is never written as text: it is encrypted with a key held by Android's
 * Keystore, which can't be copied out of the phone, so reading the app's files gives nothing usable.
 *
 * - Lock off: an AES key that needs no unlocking, so the app signs in by itself on start.
 * - Lock on: an RSA key pair whose private half only works right after the user passes the
 *   system prompt (fingerprint, face, or the phone's PIN, pattern or password). The public half
 *   needs nothing, so a new sign-in can be stored locked without asking first. The session is
 *   encrypted with a random AES key, and that key is encrypted with the public key.
 */
/**
 * What the vault keeps: the session, and the key that encrypts the app's own files (derived from
 * the account's master key, so it can be made again by signing in). Both are sealed together, so
 * one unlock opens both.
 */
/**
 * What the vault keeps: the session, the storage key (made from the master key, see
 * SessionManager), and the key the SDK's databases for this session are encrypted with (random;
 * it only has to last as long as the session).
 */
class Secrets(val session: String, val storageKey: ByteArray?, val databaseKey: String? = null) {
    fun encode(): String = listOf(
        session,
        storageKey?.let { Base64.encodeToString(it, Base64.NO_WRAP) }.orEmpty(),
        databaseKey.orEmpty(),
    ).joinToString("\n").trimEnd('\n')

    fun withStorageKey(key: ByteArray) = Secrets(session, key, databaseKey)

    fun withDatabaseKey(key: String) = Secrets(session, storageKey, key)

    companion object {
        fun decode(text: String): Secrets {
            val parts = text.split('\n', limit = 3)
            return Secrets(
                parts[0],
                parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) },
                parts.getOrNull(2)?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

class SessionVault(private val prefs: SharedPreferences) {
    private val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /** Whether the lock is on. It stays on across sign-outs, so the next sign-in is locked too. */
    val lockEnabled: Boolean get() = prefs.getBoolean(KEY_LOCK, false)

    val hasSession: Boolean get() = prefs.contains(KEY_PLAIN) || prefs.contains(KEY_LOCKED) || prefs.contains(KEY_LEGACY)

    /** Whether reading the session needs the system prompt first. */
    val needsUnlock: Boolean get() = prefs.contains(KEY_LOCKED)

    /** Stores [secrets] the way the lock setting says. */
    fun write(secrets: Secrets) {
        if (lockEnabled) writeLocked(secrets.encode()) else writePlain(secrets.encode())
    }

    /** The session when the lock is off. Sessions saved by older versions as text are encrypted here. */
    fun readPlain(): Secrets? {
        prefs.getString(KEY_LEGACY, null)?.let { legacy ->
            write(Secrets(legacy, null))
            prefs.edit().remove(KEY_LEGACY).commit()
            if (lockEnabled) return null
            return Secrets(legacy, null)
        }
        val blob = prefs.getString(KEY_PLAIN, null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        val buffer = ByteBuffer.wrap(blob)
        val iv = ByteArray(buffer.get().toInt()).also(buffer::get)
        val sealed = ByteArray(buffer.remaining()).also(buffer::get)
        val cipher = Cipher.getInstance(AES_GCM).apply { init(Cipher.DECRYPT_MODE, plainKey(), GCMParameterSpec(128, iv)) }
        return Secrets.decode(String(cipher.doFinal(sealed), Charsets.UTF_8))
    }

    /**
     * A cipher for [openLocked]. From Android 11 it is handed to the system prompt, which
     * authorises this one use; before that the key accepts any unlock from the last few seconds,
     * so call this after the prompt succeeds. Throws KeyPermanentlyInvalidatedException if the
     * phone's screen lock was removed since the key was made.
     */
    fun unlockCipher(): Cipher {
        val key = keyStore.getKey(LOCKED_ALIAS, null) as? PrivateKey ?: throw IllegalStateException("No lock key")
        return Cipher.getInstance(RSA_OAEP).apply { init(Cipher.DECRYPT_MODE, key, OAEP) }
    }

    /** Decrypts the locked session with a cipher the user has just unlocked. */
    fun openLocked(unlocked: Cipher): Secrets {
        val blob = prefs.getString(KEY_LOCKED, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: throw IllegalStateException("No locked session")
        val buffer = ByteBuffer.wrap(blob)
        val wrapped = ByteArray(buffer.short.toInt()).also(buffer::get)
        val iv = ByteArray(buffer.get().toInt()).also(buffer::get)
        val sealed = ByteArray(buffer.remaining()).also(buffer::get)
        val aes = SecretKeySpec(unlocked.doFinal(wrapped), "AES")
        val cipher = Cipher.getInstance(AES_GCM).apply { init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, iv)) }
        return Secrets.decode(String(cipher.doFinal(sealed), Charsets.UTF_8))
    }

    /** Turns the lock on and stores [secrets] (if signed in) behind it. */
    fun enableLock(secrets: Secrets?) {
        prefs.edit().putBoolean(KEY_LOCK, true).commit()
        if (secrets != null) writeLocked(secrets.encode())
    }

    /** Turns the lock off and stores [secrets] (if signed in) under the key that needs no unlocking. */
    fun disableLock(secrets: Secrets?) {
        prefs.edit().putBoolean(KEY_LOCK, false).commit()
        if (secrets != null) writePlain(secrets.encode())
        prefs.edit().remove(KEY_LOCKED).commit()
        if (keyStore.containsAlias(LOCKED_ALIAS)) keyStore.deleteEntry(LOCKED_ALIAS)
    }

    /** Forgets the session (the lock setting stays). */
    fun clear() {
        prefs.edit().remove(KEY_PLAIN).remove(KEY_LOCKED).remove(KEY_LEGACY).commit()
    }

    private fun writePlain(session: String) {
        val cipher = Cipher.getInstance(AES_GCM).apply { init(Cipher.ENCRYPT_MODE, plainKey()) }
        val sealed = cipher.doFinal(session.toByteArray(Charsets.UTF_8))
        val blob = ByteBuffer.allocate(1 + cipher.iv.size + sealed.size)
            .put(cipher.iv.size.toByte()).put(cipher.iv).put(sealed).array()
        prefs.edit().putString(KEY_PLAIN, Base64.encodeToString(blob, Base64.NO_WRAP)).remove(KEY_LOCKED).commit()
    }

    private fun writeLocked(session: String) {
        val aes = ByteArray(32).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(AES_GCM).apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes, "AES")) }
        val sealed = cipher.doFinal(session.toByteArray(Charsets.UTF_8))
        // Encrypting with the public key never needs the user; the copy outside the Keystore
        // avoids its authorisation checks for that half.
        val stored = keyStore.getCertificate(LOCKED_ALIAS)?.publicKey ?: newLockKey()
        val public = KeyFactory.getInstance(stored.algorithm).generatePublic(X509EncodedKeySpec(stored.encoded))
        val wrapped = Cipher.getInstance(RSA_OAEP).apply { init(Cipher.ENCRYPT_MODE, public, OAEP) }.doFinal(aes)
        aes.fill(0)
        val blob = ByteBuffer.allocate(2 + wrapped.size + 1 + cipher.iv.size + sealed.size)
            .putShort(wrapped.size.toShort()).put(wrapped)
            .put(cipher.iv.size.toByte()).put(cipher.iv).put(sealed).array()
        prefs.edit().putString(KEY_LOCKED, Base64.encodeToString(blob, Base64.NO_WRAP)).remove(KEY_PLAIN).commit()
    }

    private fun plainKey(): SecretKey {
        (keyStore.getKey(PLAIN_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(PLAIN_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private fun newLockKey(): java.security.PublicKey {
        val spec = KeyGenParameterSpec.Builder(LOCKED_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
            .setUserAuthenticationRequired(true)
            // The phone's PIN opens it anyway, so a newly added fingerprint isn't a reason to lose it.
            .setInvalidatedByBiometricEnrollment(false)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                } else {
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(LEGACY_UNLOCK_SECONDS)
                }
            }
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE).apply { initialize(spec) }
            .generateKeyPair().public
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val PLAIN_ALIAS = "session"
        const val LOCKED_ALIAS = "session-locked"
        const val AES_GCM = "AES/GCM/NoPadding"
        const val RSA_OAEP = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"
        val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
        const val LEGACY_UNLOCK_SECONDS = 15

        /** Where versions before encryption kept the session as text. */
        const val KEY_LEGACY = "session"
        const val KEY_PLAIN = "session_sealed"
        const val KEY_LOCKED = "session_locked"
        const val KEY_LOCK = "lock_enabled"
    }
}
