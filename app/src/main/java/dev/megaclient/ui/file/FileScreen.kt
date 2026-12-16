package dev.megaclient.ui.file

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.megaclient.AppGraph
import dev.megaclient.ui.common.FileType
import dev.megaclient.ui.common.isCode
import dev.megaclient.ui.common.rememberViewerSave
import dev.megaclient.ui.common.viewerSaveLabel
import dev.megaclient.ui.common.typeIcon
import dev.megaclient.ui.common.typeLabel
import dev.megaclient.ui.media.MediaDetails
import dev.megaclient.ui.media.MediaInfoSheet
import dev.megaclient.ui.media.loadMediaDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the screen shows for the file. */
private sealed interface Body {
    data object Loading : Body
    /** The file's text, split into lines. */
    data class Text(val lines: List<String>, val truncated: Boolean) : Body
    /** The type icon; [canShowText] offers loading a text file too big to load by itself. */
    data class Icon(val canShowText: Boolean) : Body
    data class Failed(val message: String) : Body
}

/**
 * A file that isn't a photo, video or song. A text file under [AUTO_TEXT_BYTES] is shown as text
 * straight away; a bigger one shows its type icon and a button to load it, since reading it
 * means downloading it, which uses transfer quota. Anything else shows an icon for its type.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileScreen(
    graph: AppGraph,
    handle: Long,
    onBack: () -> Unit,
    onOpenFolder: (Long) -> Unit,
    /** Set to show a file from private storage; it's read from there, with no connection needed. */
    privateId: String? = null,
) {
    val context = LocalContext.current
    val save = rememberViewerSave(graph)
    val privateEntry = remember(privateId) { privateId?.let(graph.privateFiles::byId) }
    var name by remember { mutableStateOf("") }
    var size by remember { mutableStateOf(0L) }
    var body by remember { mutableStateOf<Body>(Body.Loading) }
    var progress by remember { mutableFloatStateOf(0f) }
    // Set when the user asks to load a text file too big to load by itself.
    var textRequested by rememberSaveable { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var details by remember { mutableStateOf<MediaDetails?>(null) }

    LaunchedEffect(handle, textRequested, attempt) {
        if (privateEntry != null) {
            name = privateEntry.name
            size = privateEntry.size
            body = when {
                size == 0L -> Body.Text(listOf("This file is empty."), truncated = false)
                FileType.of(name) == FileType.Binary -> Body.Icon(canShowText = false)
                // Reading a private copy costs nothing, so any text file is shown.
                else -> runCatching { readText(graph.privateFiles.reader(privateEntry).stream(), size) }
                    .getOrElse { Body.Failed("Couldn't open the private copy: ${it.message}") } ?: Body.Icon(canShowText = false)
            }
            return@LaunchedEffect
        }
        graph.session.awaitReady()
        val node = graph.sdk.read { getNodeByHandle(handle)?.let { it.name.orEmpty() to it.size } }
        if (node == null) {
            body = Body.Failed("This file is no longer in your drive")
            return@LaunchedEffect
        }
        name = node.first
        size = node.second
        val type = FileType.of(name)
        val cached = graph.originals.cached(handle)
        val stored = graph.privateFiles.find(handle, size)
        body = when {
            size == 0L -> Body.Text(listOf("This file is empty."), truncated = false)
            // Already on the device: reading it costs nothing.
            cached != null && type != FileType.Binary ->
                runCatching { readText(graph.cacheCrypto.open(cached), size) }.getOrNull() ?: Body.Icon(canShowText = false)
            stored != null && type != FileType.Binary ->
                readText(graph.privateFiles.reader(stored).stream(), size) ?: Body.Icon(canShowText = false)
            type == FileType.Text && (size <= AUTO_TEXT_BYTES || textRequested) -> load(graph, handle) { progress = it }
            type == FileType.Text -> Body.Icon(canShowText = size <= MAX_TEXT_BYTES)
            // Unknown types are only checked when small enough to cost nothing worth noticing.
            type == FileType.Unknown && size <= AUTO_TEXT_BYTES -> load(graph, handle) { progress = it }
            else -> Body.Icon(canShowText = false)
        }
    }
    LaunchedEffect(showInfo) {
        if (showInfo && privateEntry == null) details = loadMediaDetails(graph, handle)
    }

    fun save() = save(handle, name, privateId)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(onClick = { save() }, enabled = name.isNotEmpty()) {
                        Icon(Icons.Outlined.Download, viewerSaveLabel(privateId))
                    }
                    if (privateEntry == null) IconButton(onClick = { showInfo = true }) { Icon(Icons.Outlined.Info, "Info") }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (val b = body) {
                Body.Loading -> Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    if (progress > 0f) {
                        Text("${(progress * 100).toInt()}%", Modifier.padding(top = 12.dp))
                    }
                }
                is Body.Text -> TextBody(b, monospace = isCode(name))
                is Body.Icon -> TypeCard(
                    name = name,
                    detail = "${typeLabel(name)} · ${Formatter.formatShortFileSize(context, size)}",
                    textButton = if (b.canShowText) {
                        "Show text (${Formatter.formatShortFileSize(context, size)})"
                    } else null,
                    onShowText = { textRequested = true },
                    onDownload = ::save,
                )
                is Body.Failed -> TypeCard(
                    name = name,
                    detail = b.message,
                    textButton = "Retry",
                    onShowText = { attempt++ },
                    onDownload = ::save,
                )
            }
        }
    }
    if (showInfo) {
        MediaInfoSheet(details, onDismiss = { showInfo = false }, onOpenFolder = {
            showInfo = false
            onOpenFolder(it)
        })
    }
}

@Composable
private fun TextBody(text: Body.Text, monospace: Boolean) {
    val style = if (monospace) {
        MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    } else {
        MaterialTheme.typography.bodyMedium
    }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
            // One item per line, so a long file lays out only what's on screen.
            itemsIndexed(text.lines) { _, line -> Text(line.ifEmpty { " " }, style = style) }
            if (text.truncated) {
                item {
                    Text(
                        "Only the first part of this file is shown. Download it to read the rest.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TypeCard(
    name: String,
    detail: String,
    textButton: String?,
    onShowText: () -> Unit,
    onDownload: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(120.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                typeIcon(name),
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
        Spacer(Modifier.height(24.dp))
        Text(name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(24.dp))
        FilledTonalButton(onClick = onDownload) {
            Icon(Icons.Outlined.Download, null, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text("Download")
        }
        if (textButton != null) {
            OutlinedButton(onClick = onShowText, modifier = Modifier.padding(top = 8.dp)) { Text(textButton) }
        }
    }
}

/** Downloads the file into the originals cache and reads it as text. */
private suspend fun load(graph: AppGraph, handle: Long, onProgress: (Float) -> Unit): Body = try {
    val file = graph.originals.get(handle, onProgress)
    readText(graph.cacheCrypto.open(file), graph.cacheCrypto.length(file)) ?: Body.Icon(canShowText = false)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Body.Failed("Couldn't load the file: ${e.message ?: e.javaClass.simpleName}")
}

/** The text of [input] ([length] bytes), or null if it doesn't look like text. Closes [input]. */
private suspend fun readText(input: java.io.InputStream, length: Long): Body.Text? = withContext(Dispatchers.IO) {
    val bytes = input.use { input ->
        val buffer = ByteArray(minOf(length, MAX_TEXT_BYTES).toInt())
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        buffer.copyOf(read)
    }
    if (!looksLikeText(bytes)) return@withContext null
    val text = bytes.decodeToString().removePrefix("﻿")
    Body.Text(text.lines().let { if (it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it }, length > MAX_TEXT_BYTES)
}

/** No NUL bytes, and almost every character decodes as printable UTF-8. */
private fun looksLikeText(bytes: ByteArray): Boolean {
    if (bytes.any { it == 0.toByte() }) return false
    val text = bytes.decodeToString()
    if (text.isEmpty()) return true
    val bad = text.count { it == '�' || (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') }
    return bad <= text.length / 100
}

/** Text files up to this size are loaded as soon as they're opened. */
private const val AUTO_TEXT_BYTES = 1024L

/** The most text loaded and shown; bigger text files show their start. */
private const val MAX_TEXT_BYTES = 5L * 1000 * 1000
