package dev.megaclient.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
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
                            withContext(Dispatchers.IO) { vault.disableLock(result.session) }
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
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = enabled, enabled = !busy, onValueChange = ::setEnabled, role = Role.Switch)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("App lock", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Ask for your fingerprint, face or screen lock PIN to open the app. Your sign-in stays " +
                    "encrypted until you unlock, and the app is hidden in recent apps.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.size(16.dp))
        Switch(checked = enabled, onCheckedChange = null, enabled = !busy)
    }
    if (enabled) {
        Text(
            "Lock again when you leave the app",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Column(Modifier.selectableGroup()) {
            LOCK_AFTER.forEach { (ms, label) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(selected = ms == lockAfter, onClick = { graph.settings.setLockAfter(ms) }, role = Role.RadioButton)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = ms == lockAfter, onClick = null)
                    Spacer(Modifier.size(16.dp))
                    Text(label, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
