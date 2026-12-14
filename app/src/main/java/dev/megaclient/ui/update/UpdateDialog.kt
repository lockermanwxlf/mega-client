package dev.megaclient.ui.update

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.update.AppRelease
import dev.megaclient.update.UpdateState
import dev.megaclient.update.Updater

/** Shows the update check's progress and result; nothing while it's idle. */
@Composable
fun UpdateDialog(updater: Updater) {
    val state by updater.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Coming back from the "install unknown apps" settings screen continues the update.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) updater.onPermissionScreenClosed()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val current = "You have ${updater.currentVersion}."
    when (val s = state) {
        UpdateState.Idle -> Unit
        UpdateState.Checking -> Progress("Checking for updates", null)
        UpdateState.UpToDate -> Message("You're up to date", current, updater::dismiss)
        is UpdateState.Available -> AlertDialog(
            onDismissRequest = updater::dismiss,
            title = { Text("Update available") },
            text = { ReleaseText(s.release, current, context) },
            confirmButton = { TextButton(onClick = { updater.install(s.release) }) { Text("Update") } },
            dismissButton = { TextButton(onClick = updater::dismiss) { Text("Later") } },
        )
        is UpdateState.Downloading -> Progress("Downloading ${s.release.versionName}", s.progress)
        is UpdateState.Installing -> Progress("Installing ${s.release.versionName}", null)
        is UpdateState.NeedsPermission -> AlertDialog(
            onDismissRequest = updater::dismiss,
            title = { Text("Allow updates") },
            text = {
                Text(
                    "To install updates itself, mega-client needs permission to install apps. " +
                        "Turn on \"Allow from this source\", then come back. You only need to do this once.",
                )
            },
            confirmButton = {
                TextButton(onClick = { context.startActivity(updater.permissionIntent()) }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = updater::dismiss) { Text("Cancel") } },
        )
        is UpdateState.Failed -> AlertDialog(
            onDismissRequest = updater::dismiss,
            title = { Text("Update") },
            text = { Text(s.message) },
            confirmButton = {
                if (s.release != null) {
                    TextButton(onClick = { updater.install(s.release) }) { Text("Try again") }
                } else {
                    TextButton(onClick = updater::check) { Text("Try again") }
                }
            },
            dismissButton = { TextButton(onClick = updater::dismiss) { Text("Close") } },
        )
    }
}

@Composable
private fun ReleaseText(release: AppRelease, current: String, context: android.content.Context) {
    Column {
        Text(
            "${release.versionName}${if (release.preview) " (preview)" else ""} · " +
                Formatter.formatShortFileSize(context, release.apkSize),
            style = MaterialTheme.typography.bodyLarge,
        )
        if (release.notes.isNotBlank()) {
            Text(release.notes, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        Text(
            current,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun Progress(title: String, progress: Float?) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(title) },
        text = {
            if (progress == null) {
                CircularProgressIndicator()
            } else {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun Message(title: String, text: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onClose) { Text("OK") } },
    )
}
