package dev.megaclient.ui.image

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import dev.megaclient.AppGraph
import dev.megaclient.ui.common.rememberDownloader
import dev.megaclient.ui.media.MediaDetails
import dev.megaclient.ui.media.MediaInfoSheet
import dev.megaclient.ui.media.MediaTopBar
import dev.megaclient.ui.media.loadMediaDetails

/**
 * Shows an image at full quality: the original file, downloaded once into [AppGraph.originals]
 * and reused after that. MEGA's preview isn't fetched. While the original downloads, the
 * thumbnail stands in, blurred, if the folder list already cached it (no extra request).
 */
@Composable
fun ImageScreen(graph: AppGraph, handle: Long, onBack: () -> Unit, onOpenFolder: (Long) -> Unit) {
    val context = LocalContext.current
    val download = rememberDownloader(graph)
    var name by remember(handle) { mutableStateOf("") }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var details by remember(handle) { mutableStateOf<MediaDetails?>(null) }
    val thumbnail = remember(handle) { graph.thumbnails.cached(handle) }
    var original by remember(handle) { mutableStateOf(graph.originals.cached(handle)) }
    var progress by remember(handle) { mutableFloatStateOf(0f) }
    var error by remember(handle) { mutableStateOf<String?>(null) }
    var drawn by remember(handle) { mutableStateOf(false) }
    var attempt by remember(handle) { mutableIntStateOf(0) }

    LaunchedEffect(handle) {
        graph.session.awaitReady()
        name = graph.sdk.read { getNodeByHandle(handle)?.name } ?: ""
    }
    LaunchedEffect(showInfo, original) {
        if (showInfo) details = loadMediaDetails(graph, handle, local = original)
    }

    LaunchedEffect(handle, attempt) {
        if (original != null) return@LaunchedEffect
        error = null
        graph.session.awaitReady()
        runCatching { graph.originals.get(handle) { progress = it } }
            .onSuccess { original = it }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = "Couldn't load the image: ${e.message ?: e.javaClass.simpleName}"
            }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier
                .fillMaxSize()
                .transformable(transform)
                .pointerInput(Unit) { detectTapGestures(onTap = { chromeVisible = !chromeVisible }) }
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
        ) {
            if (thumbnail != null && !drawn) {
                AsyncImage(
                    model = thumbnail,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    // Blur (Android 12+) makes the upscaled thumbnail read as a placeholder.
                    modifier = Modifier.fillMaxSize().blur(6.dp),
                )
            }
            original?.let { file ->
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(file)
                        // Sharp when zoomed in, but bounded: a 50-megapixel photo at full size
                        // would need ~200 MB of memory.
                        .size(MAX_DIMENSION)
                        .precision(Precision.INEXACT)
                        .crossfade(250)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    onSuccess = { drawn = true },
                    onError = { error = "This image format can't be shown" },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        val message = error
        when {
            message != null -> Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(message, color = Color.White)
                if (original == null) TextButton(onClick = { attempt++ }) { Text("Retry") }
            }
            original == null && thumbnail == null -> Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
                if (progress > 0f) Text("${(progress * 100).toInt()}%", color = Color.White, modifier = Modifier.padding(top = 12.dp))
            }
        }
        if (original == null && thumbnail != null && message == null) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().statusBarsPadding(),
            )
        }
        MediaTopBar(
            visible = chromeVisible,
            title = name,
            onBack = onBack,
            onDownload = { download(handle, name) },
            onInfo = { showInfo = true },
        )
        if (showInfo) {
            MediaInfoSheet(details, onDismiss = { showInfo = false }, onOpenFolder = {
                showInfo = false
                onOpenFolder(it)
            })
        }
    }
}

private const val MAX_DIMENSION = 4096
