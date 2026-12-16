package dev.megaclient.session

import android.content.Context
import android.util.Log
import dev.megaclient.data.SnapshotCache
import dev.megaclient.sdk.SdkException
import dev.megaclient.sdk.SdkGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import nz.mega.sdk.DatabaseKey
import nz.mega.sdk.MegaError

sealed interface SessionState {
    data object SignedOut : SessionState

    /** Logging in or loading the node tree. [progress] is set during a full download of the tree. */
    data class Connecting(val stage: String, val progress: Float?) : SessionState

    data object Ready : SessionState

    data class Failed(val message: String) : SessionState
}

sealed interface LoginResult {
    data object Success : LoginResult
    data object NeedsTwoFactor : LoginResult
    data class Error(val message: String) : LoginResult
}

/**
 * Owns the login session. The UI never waits on this to draw: screens show cached snapshots and
 * observe [state] to know when live data is available.
 */
class SessionManager(
    context: Context,
    private val sdk: SdkGateway,
    private val snapshots: SnapshotCache,
    private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    /** The SDK's own files (see SdkGateway). */
    private val sdkDir = java.io.File(context.filesDir, "sdk")

    /** Where the session is kept, encrypted. */
    val vault = SessionVault(prefs)

    /** The session and storage key once read or unlocked; only ever in memory. */
    @Volatile
    var current: Secrets? = null
        private set

    private val _storageKey = MutableStateFlow<ByteArray?>(null)

    /**
     * The key for the app's encrypted files: known once the vault is read or unlocked (offline
     * too), or after signing in, when it's made from the account's master key.
     */
    val storageKey: StateFlow<ByteArray?> = _storageKey.asStateFlow()

    private val _state = MutableStateFlow<SessionState>(
        if (vault.hasSession) SessionState.Connecting("Signing in", null) else SessionState.SignedOut,
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _rootHandle = MutableStateFlow(snapshots.rootHandle)

    /** Known before login completes when a previous session saved it. */
    val rootHandle: StateFlow<Long?> = _rootHandle.asStateFlow()

    private var connectJob: Job? = null

    val hasSession: Boolean get() = vault.hasSession

    suspend fun awaitReady() {
        state.first { it == SessionState.Ready }
    }

    /**
     * Resumes a saved session in the background. Safe to call repeatedly. With the lock on this
     * waits for [unlocked].
     */
    fun resume() {
        if (current == null && !vault.needsUnlock) {
            current = try {
                vault.readPlain()
            } catch (e: Exception) {
                // The key is gone (the app's Keystore entries were reset): the session can't be read.
                Log.w(TAG, "Saved session can't be read", e)
                clearLocalState()
                _state.value = SessionState.SignedOut
                null
            }
        }
        val saved = current ?: return
        saved.storageKey?.let { _storageKey.value = it }
        if (connectJob?.isActive == true || _state.value == SessionState.Ready) return
        val secrets = useDatabaseKey(saved)
        val session = secrets.session
        connectJob = scope.launch {
            _state.value = SessionState.Connecting("Signing in", null)
            try {
                if (prefs.getBoolean(KEY_EPHEMERAL, false)) {
                    sdk.call { resumeCreateAccountEphemeralPlusPlus(session, it) }
                } else {
                    sdk.call { fastLogin(session, it) }
                }
                ensureStorageKey()
                loadNodes()
            } catch (e: SdkException) {
                Log.w(TAG, "Session resume failed", e)
                if (e.code == MegaError.API_ESID || e.code == MegaError.API_EBLOCKED) {
                    clearLocalState()
                    _state.value = SessionState.SignedOut
                } else {
                    _state.value = SessionState.Failed(e.message ?: "Could not connect")
                }
            }
        }
    }

    /** The session read after the lock screen; signs in with it if not already. */
    fun unlocked(secrets: Secrets) {
        current = secrets
        resume()
    }

    /** Drops the saved session without contacting the server, and shows sign-in. */
    fun forgetSaved() {
        connectJob?.cancel()
        clearLocalState()
        _state.value = SessionState.SignedOut
    }

    fun retry() {
        if (_state.value is SessionState.Failed) resume()
    }

    suspend fun login(email: String, password: String, pin: String?): LoginResult {
        val databaseKey = startNewDatabases()
        try {
            if (pin == null) {
                sdk.call { login(email, password, it) }
            } else {
                sdk.call { multiFactorAuthLogin(email, password, pin, it) }
            }
        } catch (e: SdkException) {
            return when (e.code) {
                MegaError.API_EMFAREQUIRED -> LoginResult.NeedsTwoFactor
                MegaError.API_ENOENT -> LoginResult.Error("Wrong email or password.")
                MegaError.API_EFAILED, MegaError.API_EEXPIRED -> LoginResult.Error("Wrong two-factor code.")
                MegaError.API_ETOOMANY -> LoginResult.Error("Too many attempts. Try again later.")
                MegaError.API_EINCOMPLETE -> LoginResult.Error("This account has not been confirmed yet.")
                else -> LoginResult.Error(e.message ?: "Login failed.")
            }
        }

        val session = sdk.read { dumpSession() } ?: return LoginResult.Error("Login failed.")
        current = Secrets(session, null, databaseKey)
        ensureStorageKey()

        connectJob = scope.launch {
            try {
                loadNodes()
            } catch (e: SdkException) {
                _state.value = SessionState.Failed(e.message ?: "Could not load your files")
            }
        }
        return LoginResult.Success
    }

    /**
     * Debug builds only (see DevAccountActivity): signs in to a throwaway anonymous ephemeral++
     * account, resuming [existing] if given or creating a new one. Returns its session id.
     */
    suspend fun signInEphemeral(existing: String?): String {
        val databaseKey = startNewDatabases()
        val session = if (existing != null) {
            sdk.request(start = { resumeCreateAccountEphemeralPlusPlus(existing, it) }) { it.sessionKey } ?: existing
        } else {
            sdk.request(start = { createEphemeralAccountPlusPlus("mega-client", "dev", it) }) { it.sessionKey }
        }
        current = Secrets(session, null, databaseKey)
        ensureStorageKey()
        prefs.edit().putBoolean(KEY_EPHEMERAL, true).apply()
        loadNodes()
        return session
    }

    /**
     * Makes the storage key from the account's master key (signed in, so the SDK has it) and
     * saves it with the session. The same account always gives the same key, so files encrypted
     * with it open again after the saved copy is lost (when the phone's screen lock is removed).
     */
    private suspend fun ensureStorageKey() {
        val secrets = current ?: return
        var updated = secrets
        if (secrets.storageKey == null) {
            val master = runCatching { sdk.read { exportMasterKey() } }.getOrNull()
            if (master != null) updated = secrets.withStorageKey(storageKeyFrom(master))
            else Log.w(TAG, "No master key to make the storage key from")
        }
        // A new sign-in is saved here too, with its key when there is one.
        if (updated !== secrets || !vault.hasSession) {
            current = updated
            vault.write(updated)
        }
        updated.storageKey?.let { _storageKey.value = it }
    }

    private suspend fun loadNodes() {
        _state.value = SessionState.Connecting("Loading your files", null)
        sdk.request(
            onUpdate = { request ->
                val total = request.totalBytes
                if (total > 0) {
                    val fraction = (request.transferredBytes.toFloat() / total).coerceIn(0f, 1f)
                    _state.value = SessionState.Connecting("Downloading your file tree", fraction)
                }
            },
            start = { fetchNodes(it) },
        ) { }

        val root = sdk.read { rootNode?.handle }
        snapshots.rootHandle = root
        _rootHandle.value = root
        _state.value = SessionState.Ready
    }

    /** Ends the session on the server and removes everything stored locally for it. */
    suspend fun logout() {
        connectJob?.cancel()
        runCatching { sdk.call { logout(it) } }
        clearLocalState()
        _state.value = SessionState.SignedOut
    }

    /**
     * Gives the SDK the key its databases for [secrets]' session are encrypted with, before it
     * opens them. A session saved before they were encrypted gets a key now, and its old,
     * unencrypted databases are deleted (the SDK fetches the file tree again, once).
     */
    private fun useDatabaseKey(secrets: Secrets): Secrets {
        val key = secrets.databaseKey
        if (key != null) {
            DatabaseKey.set(key)
            return secrets
        }
        val updated = secrets.withDatabaseKey(startNewDatabases())
        current = updated
        vault.write(updated)
        return updated
    }

    /**
     * Before signing in (or resuming a session saved before databases were encrypted): deletes
     * databases left from earlier sessions, makes a new database key and gives it to the SDK.
     */
    private fun startNewDatabases(): String {
        deleteAccountDatabases()
        val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        DatabaseKey.set(key)
        return key
    }

    /**
     * The SDK's databases for signed-in sessions: its file tree, transfers and status caches, and
     * the file service's. Not its preferences, or the file service's one for no account, which
     * aren't encrypted (see the SDK patch encrypt-databases.patch). Only while none are open.
     */
    private fun deleteAccountDatabases() {
        sdkDir.listFiles { f -> f.isFile && f.name.startsWith("megaclient_statecache") && "_prefs." !in f.name }
            ?.forEach { it.delete() }
        java.io.File(sdkDir, "file-service").listFiles { f -> f.isDirectory && !f.name.startsWith("public") }
            ?.forEach { it.deleteRecursively() }
    }

    private fun clearLocalState() {
        vault.clear()
        current = null
        _storageKey.value = null
        prefs.edit().remove(KEY_EPHEMERAL).apply()
        snapshots.clear()
        snapshots.rootHandle = null
        _rootHandle.value = null
        sdk.resetNodesCurrent()
    }

    companion object {
        private const val TAG = "SessionManager"

        /** The local storage key for an account, from its master key as exportMasterKey gives it. */
        fun storageKeyFrom(masterKey: String): ByteArray {
            // MEGA's base64 is URL-safe without padding; decode to the 16 key bytes.
            val bytes = android.util.Base64.decode(masterKey.trim(), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            return dev.megaclient.crypto.Hkdf.derive(bytes, "dev.megaclient local storage v1", "dev.megaclient".toByteArray())
        }

        private const val KEY_EPHEMERAL = "ephemeral"
    }
}
