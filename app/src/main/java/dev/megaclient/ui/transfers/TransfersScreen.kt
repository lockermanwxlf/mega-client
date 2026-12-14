package dev.megaclient.ui.transfers

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.transfers.BatchKind
import dev.megaclient.transfers.BatchPhase
import dev.megaclient.transfers.BatchView
import dev.megaclient.transfers.LiveTransferView
import dev.megaclient.transfers.TransferEngine
import dev.megaclient.ui.drive.CenteredText
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersScreen(engine: TransferEngine, onBack: (() -> Unit)?) {
    val snapshot by engine.snapshot.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Transfers") },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(onClick = { scope.launch { runCatching { engine.setPaused(!snapshot.paused) } } }) {
                        if (snapshot.paused) Icon(Icons.Default.PlayArrow, "Resume all")
                        else Icon(Icons.Default.Pause, "Pause all")
                    }
                    if (snapshot.batches.any { it.phase.isFinished }) {
                        TextButton(onClick = engine::clearFinished) { Text("Clear") }
                    }
                },
            )
        },
    ) { padding ->
        if (snapshot.batches.isEmpty()) {
            Column(Modifier.padding(padding)) { CenteredText("No transfers") }
            return@Scaffold
        }
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            items(snapshot.batches, key = { it.id }) { batch ->
                BatchItem(batch, onCancel = { scope.launch { engine.cancel(batch.id) } })
                HorizontalDivider()
            }
            if (snapshot.live.isNotEmpty()) {
                item(key = "live-header") {
                    Text(
                        "Transferring now",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
                items(snapshot.live, key = { "live-${it.tag}" }) { LiveItem(it) }
            }
        }
    }
}

@Composable
private fun BatchItem(batch: BatchView, onCancel: () -> Unit) {
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (batch.kind == BatchKind.UPLOAD) Icons.Default.Upload else Icons.Default.Download,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            Text(batch.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            val status = when (batch.phase) {
                BatchPhase.PREPARING -> batch.detail ?: "Preparing"
                BatchPhase.TRANSFERRING -> buildString {
                    append("${batch.doneFiles} / ${batch.totalFiles} files · ${size(batch.doneBytes)} of ${size(batch.totalBytes)}")
                    if (batch.bytesPerSecond > 0) append(" · ${size(batch.bytesPerSecond)}/s")
                    if (batch.failedFiles > 0) append(" · ${batch.failedFiles} failed")
                    if (batch.skippedFiles > 0) append(" · ${batch.skippedFiles} already downloaded")
                }
                BatchPhase.DONE -> when {
                    batch.totalFiles == 0L && batch.skippedFiles > 0 ->
                        "Already downloaded · ${batch.skippedFiles} " + if (batch.skippedFiles == 1L) "file" else "files"
                    else -> buildString {
                        append("Done · ${batch.doneFiles} files · ${size(batch.doneBytes)}")
                        if (batch.skippedFiles > 0) append(" · ${batch.skippedFiles} already downloaded, skipped")
                        batch.error?.let { append(" · $it") }
                    }
                }
                BatchPhase.CANCELLED -> "Cancelled"
                BatchPhase.FAILED -> "Failed" + (batch.error?.let { ": $it" } ?: "")
            }
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!batch.phase.isFinished) {
                Spacer(Modifier.size(6.dp))
                if (batch.phase == BatchPhase.TRANSFERRING && batch.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { (batch.doneBytes.toFloat() / batch.totalBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        if (!batch.phase.isFinished) {
            IconButton(onClick = onCancel) { Icon(Icons.Default.Close, "Cancel") }
        }
    }
}

@Composable
private fun LiveItem(item: LiveTransferView) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(
            "${Formatter.formatShortFileSize(context, item.transferred)} of ${Formatter.formatShortFileSize(context, item.total)}" +
                " · ${Formatter.formatShortFileSize(context, item.bytesPerSecond)}/s",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (item.total > 0) {
            LinearProgressIndicator(
                progress = { (item.transferred.toFloat() / item.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
    }
}
