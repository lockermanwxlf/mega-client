package dev.megaclient.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.MainActivity
import dev.megaclient.ui.lock.PromptResult
import dev.megaclient.ui.lock.UnlockResult
import dev.megaclient.ui.lock.hasScreenLock
import dev.megaclient.ui.lock.systemPrompt
import dev.megaclient.ui.lock.unlockSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LOCK_AFTER = listOf(
    0L to "Immediately",
    60_000L to "After 1 minute",
    5 * 60_000L to "After 5 minutes",
    30 * 60_000L to "After 30 minutes",
)

/** The app lock switch, and how soon the app locks again after leaving it. */
@Composable
fun SecuritySettings(graph: AppGraph) {
    val activity = LocalContext.current as FragmentActivity
    val scope = rememberCoroutineScope()
    val vault = graph.session.vault
    var enabled by remember { mutableStateOf(vault.lockEnabled) }
    var busy by remember { mutableStateOf(false) }
    val lockAfter by graph.settings.lockAfter.collectAsStateWithLifecycle()

    fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    fun setEnabled(on: Boolean) {
        if (busy) return
        if (on && !hasScreenLock(activity)) {
            toast("Set a screen lock (PIN, pattern or password) in your phone's settings first")
            return
        }
        busy = true
        scope.launch {
            try {
                if (on) {
                    // Checks the prompt works on this phone before relying on it.
                    when (val result = activity.systemPrompt("Turn on app lock", "Confirm it's you", null)) {
                        is PromptResult.Success -> {
                            withContext(Dispatchers.IO) { vault.enableLock(graph.session.current) }
                            enabled = true
                        }
                        is PromptResult.Failed -> toast(result.message)
                        PromptResult.Cancelled -> Unit
                    }
                } else {
                    // Turning it off needs the lock opened, the same as opening the app.
                    when (val result = activity.unlockSession(vault, "Turn off app lock", "Confirm it's you")) {
                        is UnlockResult.Unlocked -> {
                            withContext(Dispatchers.IO) { vault.disableLock(result.secrets) }
                            enabled = false
                        }
                        is UnlockResult.Failed -> toast(result.message)
                        UnlockResult.KeyLost -> {
                            // The locked copy is unreadable; the session in memory still works.
                            withContext(Dispatchers.IO) { vault.disableLock(graph.session.current) }
                            enabled = false
                        }
                        UnlockResult.Cancelled -> Unit
                    }
                }
            } catch (e: Exception) {
                toast("Couldn't change the app lock: ${e.message}")
            } finally {
                busy = false
                (activity as? MainActivity)?.hideFromRecentsIfLocked()
            }
        }
    }

    SectionTitle("Security")
    SwitchRow(
        title = "App lock",
        detail = "Ask for your fingerprint, face or screen lock PIN to open the app. Your sign-in stays " +
            "encrypted until you unlock, and the app is hidden in recent apps.",
        checked = enabled,
        enabled = !busy,
        onChange = ::setEnabled,
    )
    if (enabled) {
        Text(
            "Lock again when you leave the app",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Column(Modifier.selectableGroup()) {
            LOCK_AFTER.forEach { (ms, label) ->
                RadioRow(label, selected = ms == lockAfter, onClick = { graph.settings.setLockAfter(ms) })
            }
        }
    }
}
