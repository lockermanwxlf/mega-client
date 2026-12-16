package dev.megaclient.session

import android.os.SystemClock
import dev.megaclient.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the app is showing its lock screen. It locks on start when the lock is on, and again
 * when the app comes back after being away for at least the chosen time.
 */
class AppLock(private val session: SessionManager, private val settings: Settings) {
    private val _locked = MutableStateFlow(session.vault.lockEnabled && session.vault.hasSession)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private var leftAt = 0L

    /** The app went out of view (not a rotation). */
    fun onLeave() {
        leftAt = SystemClock.elapsedRealtime()
    }

    /** The app came back into view. */
    fun onReturn() {
        val away = if (leftAt == 0L) 0L else SystemClock.elapsedRealtime() - leftAt
        leftAt = 0L
        if (session.vault.lockEnabled && session.hasSession && away >= settings.lockAfter.value) _locked.value = true
    }

    /** The lock screen read the session; signs in with it if needed and shows the app. */
    fun unlocked(sessionKey: String) {
        session.unlocked(sessionKey)
        _locked.value = false
    }

    /** The saved session can't be opened any more (the screen lock was removed): sign in again. */
    fun forget() {
        session.forgetSaved()
        _locked.value = false
    }
}
