package dev.megaclient.ui.settings

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.account.TransferUsage
import dev.megaclient.account.transferUsage
import dev.megaclient.session.SessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MB = 1000L * 1000
private const val GB = 1000 * MB
private val videoLimits = listOf(500 * MB, 1 * GB, 2 * GB, 5 * GB, 10 * GB, 20 * GB)
private val photoLimits = listOf(250 * MB, 500 * MB, 1 * GB, 2 * GB, 5 * GB)

private data class CacheSizes(val video: Long, val photos: Long, val previews: Long, val thumbnails: Long)

/** Space used by the app's caches, their limits, and buttons to empty them. */
@Composable
fun StorageSettings(graph: AppGraph) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val videoLimit by graph.settings.videoCacheLimit.collectAsStateWithLifecycle()
    val photoLimit by graph.settings.photoCacheLimit.collectAsStateWithLifecycle()
    var sizes by remember { mutableStateOf<CacheSizes?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<String?>(null) }
    var privateBytes by remember { mutableStateOf<Long?>(null) }
    var confirmDeletePrivate by remember { mutableStateOf(false) }
    val privateEntries by graph.privateFiles.entries.collectAsStateWithLifecycle()
    LaunchedEffect(refresh, privateEntries) {
        privateBytes = withContext(Dispatchers.IO) { graph.privateFiles.bytesUsed() }
    }

    LaunchedEffect(refresh, videoLimit, photoLimit) {
        sizes = withContext(Dispatchers.IO) {
            CacheSizes(graph.videoCache.size, graph.originals.size(), graph.previewsSize(), graph.thumbnails.size())
        }
    }

    fun clear(action: suspend () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) { action() }
            refresh++
        }
    }

    fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "…"

    SectionTitle("Storage on this device")
    CacheRow(
        title = "Private files",
        detail = "${size(privateBytes)} · ${privateEntries.count { it.complete }} files you saved to private storage, encrypted",
        onClick = null,
        onClear = { confirmDeletePrivate = true },
        clearLabel = "Delete",
    )
    if (confirmDeletePrivate) {
        AlertDialog(
            onDismissRequest = { confirmDeletePrivate = false },
            title = { Text("Delete all private files?") },
            text = {
                Text(
                    "Everything saved to private storage on this phone is deleted, including files saved by " +
                        "other accounts. Your MEGA drive keeps its copies.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeletePrivate = false
                    clear { graph.privateFiles.deleteEverything() }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDeletePrivate = false }) { Text("Cancel") } },
        )
    }
    CacheRow(
        title = "Video cache",
        detail = "${size(sizes?.video)} of ${size(videoLimit)} · the parts of videos already loaded, " +
            "so rewatching or seeking back uses no transfer quota",
        onClick = { editing = "video" },
        onClear = { clear { graph.videoCache.clear() } },
    )
    CacheRow(
        title = "Full-quality photos",
        detail = "${size(sizes?.photos)} of ${size(photoLimit)} · photos and text files you've opened, so opening " +
            "them again uses no transfer quota",
        onClick = { editing = "photos" },
        onClear = { clear { graph.originals.clear() } },
    )
    CacheRow(
        title = "Previews",
        detail = "${size(sizes?.previews)} · photos at screen size, fetched ahead; the oldest are " +
            "removed past 500 MB",
        onClick = null,
        onClear = { clear { graph.clearPreviews() } },
    )
    CacheRow(
        title = "Thumbnails",
        detail = "${size(sizes?.thumbnails)} · small previews in folder lists",
        onClick = null,
        onClear = { clear { graph.thumbnails.clear() } },
    )

    when (editing) {
        "video" -> LimitDialog("Video cache limit", videoLimits, videoLimit, ::size, onDismiss = { editing = null }) {
            editing = null
            scope.launch(Dispatchers.IO) { graph.setVideoCacheLimit(it) }
        }
        "photos" -> LimitDialog("Photo cache limit", photoLimits, photoLimit, ::size, onDismiss = { editing = null }) {
            editing = null
            scope.launch { graph.setPhotoCacheLimit(it) }
        }
    }
}

/** How much transfer quota has been used, as MEGA reports it. */
@Composable
fun TransferQuotaSettings(graph: AppGraph) {
    val context = LocalContext.current
    val session by graph.session.state.collectAsStateWithLifecycle()
    var usage by remember { mutableStateOf<TransferUsage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(session is SessionState.Ready, refresh) {
        if (session !is SessionState.Ready) return@LaunchedEffect
        error = null
        runCatching { graph.sdk.transferUsage() }
            .onSuccess { usage = it }
            .onFailure { error = it.message ?: "Couldn't get the account's usage" }
    }

    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    SectionTitle("Transfer quota")
    Row(
        Modifier.fillMaxWidth().clickable { refresh++ }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            val u = usage
            when {
                error != null -> Text(error!!, style = MaterialTheme.typography.bodyMedium)
                u == null -> Text("Loading…", style = MaterialTheme.typography.bodyMedium)
                u.max > 0 -> {
                    Text("${size(u.used)} used of ${size(u.max)}", style = MaterialTheme.typography.bodyLarge)
                    LinearProgressIndicator(
                        progress = { (u.used.toFloat() / u.max).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                }
                else -> Text(
                    "${size(u.recentBytes)} transferred in the last ${u.recentHours} hours",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Text(
                "Downloads, streaming and full-quality photos count; previews and thumbnails don't. Tap to refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 24.dp, end = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun CacheRow(title: String, detail: String, onClick: (() -> Unit)?, onClear: () -> Unit, clearLabel: String = "Clear") {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onClear) { Text(clearLabel) }
    }
}

@Composable
private fun LimitDialog(
    title: String,
    options: List<Long>,
    current: Long,
    label: (Long) -> String,
    onDismiss: () -> Unit,
    onPick: (Long) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup()) {
                options.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = option == current, onClick = { onPick(option) }, role = Role.RadioButton)
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = option == current, onClick = null)
                        Spacer(Modifier.size(16.dp))
                        Text(label(option))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
