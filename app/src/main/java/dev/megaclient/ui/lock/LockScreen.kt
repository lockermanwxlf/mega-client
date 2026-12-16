package dev.megaclient.ui.lock

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import dev.megaclient.session.AppLock
import dev.megaclient.session.SessionVault
import kotlinx.coroutines.launch

/** Covers the whole app until the user passes the system prompt. Opens the prompt by itself. */
@Composable
fun LockScreen(lock: AppLock, vault: SessionVault) {
    val activity = LocalContext.current as FragmentActivity
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var keyLost by remember { mutableStateOf(false) }
    var prompting by remember { mutableStateOf(false) }

    fun unlock() {
        if (prompting) return
        prompting = true
        scope.launch {
            when (val result = activity.unlockSession(vault, "Unlock MEGA client", null)) {
                is UnlockResult.Unlocked -> lock.unlocked(result.secrets)
                UnlockResult.Cancelled -> message = null
                is UnlockResult.Failed -> message = result.message
                UnlockResult.KeyLost -> keyLost = true
            }
            prompting = false
        }
    }

    LaunchedEffect(Unit) { unlock() }
    // Back leaves the app rather than reaching the screens underneath.
    BackHandler { activity.finish() }

    Surface(
        Modifier
            .fillMaxSize()
            // Swallows every touch so nothing underneath can be used.
            .pointerInput(Unit) { awaitEachGesture { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
    ) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(16.dp))
            Text("MEGA client is locked", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.size(8.dp))
            if (keyLost) {
                Text(
                    "Your phone's screen lock was removed, so the saved sign-in can't be opened any more. Sign in again to continue.",
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(24.dp))
                Button(onClick = { lock.forget() }) { Text("Sign in again") }
            } else {
                Text(
                    message ?: "Use your fingerprint, face or screen lock to open it.",
                    textAlign = TextAlign.Center,
                    color = if (message != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(24.dp))
                Button(onClick = ::unlock, enabled = !prompting) { Text("Unlock") }
                TextButton(onClick = { activity.finish() }) { Text("Close") }
            }
        }
    }
}
