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

    /** Where the session is kept, encrypted. */
    val vault = SessionVault(prefs)

    /** The session once read or unlocked; only ever in memory. */
    @Volatile
    var current: String? = null
        private set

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
        val session = current ?: return
        if (connectJob?.isActive == true || _state.value == SessionState.Ready) return
        connectJob = scope.launch {
            _state.value = SessionState.Connecting("Signing in", null)
            try {
                if (prefs.getBoolean(KEY_EPHEMERAL, false)) {
                    sdk.call { resumeCreateAccountEphemeralPlusPlus(session, it) }
                } else {
                    sdk.call { fastLogin(session, it) }
                }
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
    fun unlocked(session: String) {
        current = session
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
        current = session
        vault.write(session)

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
        val session = if (existing != null) {
            sdk.request(start = { resumeCreateAccountEphemeralPlusPlus(existing, it) }) { it.sessionKey } ?: existing
        } else {
            sdk.request(start = { createEphemeralAccountPlusPlus("mega-client", "dev", it) }) { it.sessionKey }
        }
        current = session
        vault.write(session)
        prefs.edit().putBoolean(KEY_EPHEMERAL, true).apply()
        loadNodes()
        return session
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

    private fun clearLocalState() {
        vault.clear()
        current = null
        prefs.edit().remove(KEY_EPHEMERAL).apply()
        snapshots.clear()
        snapshots.rootHandle = null
        _rootHandle.value = null
        sdk.resetNodesCurrent()
    }

    private companion object {
        const val TAG = "SessionManager"
        const val KEY_EPHEMERAL = "ephemeral"
    }
}
