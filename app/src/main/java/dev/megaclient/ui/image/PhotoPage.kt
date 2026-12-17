package dev.megaclient.ui.image

import androidx.compose.foundation.background
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import dev.megaclient.AppGraph
import dev.megaclient.sdk.PreviewQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * A photo in the media viewer. It shows the best image it has: its thumbnail (blurred), then its
 * preview, then the original. Previews don't count toward transfer quota; the original, which
 * does, is downloaded once into [AppGraph.originals], only while [active] (the page the pager has
 * settled on), and only if [fullQuality]. A private copy is the original, read from storage.
 */
@Composable
internal fun PhotoPage(
    graph: AppGraph,
    handle: Long,
    privateId: String?,
    active: Boolean,
    fullQuality: Boolean,
    onTap: () -> Unit,
    onZoomed: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var thumbnail by remember(handle) { mutableStateOf(graph.thumbnails.cached(handle)) }
    var preview by remember(handle) { mutableStateOf(graph.previews.cached(handle)) }
    // A File from the originals cache, or the decrypted bytes of a private copy.
    var original by remember(handle) { mutableStateOf<Any?>(graph.originals.cached(handle)) }
    // A copy in private storage is the original, with no download.
    val stored = remember(handle, privateId) {
        privateId?.let(graph.privateFiles::byId) ?: graph.privateFiles.findByHandle(handle)
    }
    var progress by remember(handle) { mutableFloatStateOf(0f) }
    var error by remember(handle) { mutableStateOf<String?>(null) }
    var drawn by remember(handle) { mutableStateOf(false) }
    var previewDrawn by remember(handle) { mutableStateOf(false) }
    var attempt by remember(handle) { mutableIntStateOf(0) }

    LaunchedEffect(stored) {
        if (stored == null || original != null) return@LaunchedEffect
        runCatching { withContext(Dispatchers.IO) { graph.privateFiles.reader(stored).use { it.readAll() } } }
            .onSuccess { original = it }
            .onFailure { e -> if (e is CancellationException) throw e else error = "Couldn't open the private copy: ${e.message}" }
    }

    LaunchedEffect(handle) {
        if (stored != null || thumbnail != null || preview != null || original != null) return@LaunchedEffect
        graph.session.awaitReady()
        thumbnail = runCatching { graph.thumbnails.get(handle) }.getOrNull()
    }
    // The photo on screen jumps the preview queue.
    LaunchedEffect(handle, active) {
        if (stored != null || preview != null || original != null) return@LaunchedEffect
        graph.session.awaitReady()
        preview = graph.previews.get(handle, if (active) PreviewQueue.NOW else PreviewQueue.NEAR)
    }
    // Leaving the photo before its original arrives cancels the download.
    LaunchedEffect(handle, active, fullQuality, attempt) {
        if (stored != null || !active || !fullQuality || original != null) return@LaunchedEffect
        error = null
        graph.session.awaitReady()
        runCatching { graph.originals.get(handle) { progress = it } }
            .onSuccess { original = it }
            .onFailure { e ->
                if (e is CancellationException) throw e
                error = "Couldn't load the image: ${e.message ?: e.javaClass.simpleName}"
            }
    }

    var scale by remember(handle) { mutableFloatStateOf(1f) }
    var offset by remember(handle) { mutableStateOf(Offset.Zero) }
    val zoomAnimation = rememberCoroutineScope()
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
        onZoomed(scale > 1f)
    }
    // A photo scrolled away comes back unzoomed.
    LaunchedEffect(active) {
        if (!active) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                // One-finger drags only pan a zoomed photo; otherwise they swipe the pager.
                .transformable(transform, canPan = { scale > 1f })
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onTap() },
                        // Zooms in on the tapped point, or back out to the whole photo.
                        onDoubleTap = { tap ->
                            val fromScale = scale
                            val fromOffset = offset
                            val toScale = if (scale > 1f) 1f else DOUBLE_TAP_ZOOM
                            // Keep the tapped point under the finger: scaling is about the centre.
                            val centre = Offset(size.width / 2f, size.height / 2f)
                            val toOffset = if (toScale == 1f) Offset.Zero else (tap - centre) * (1f - toScale)
                            onZoomed(toScale > 1f)
                            zoomAnimation.launch {
                                animate(0f, 1f, animationSpec = tween(DOUBLE_TAP_MS)) { t, _ ->
                                    scale = fromScale + (toScale - fromScale) * t
                                    offset = fromOffset + (toOffset - fromOffset) * t
                                }
                            }
                        },
                    )
                }
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
        ) {
            val standIn = thumbnail
            if (standIn != null && !drawn && !previewDrawn) {
                AsyncImage(
                    model = standIn,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    // Blur (Android 12+) makes the upscaled thumbnail read as a placeholder.
                    modifier = Modifier.fillMaxSize().blur(6.dp),
                )
            }
            val shownPreview = preview
            if (shownPreview != null && !drawn) {
                AsyncImage(
                    model = shownPreview,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    onSuccess = { previewDrawn = true },
                    modifier = Modifier.fillMaxSize(),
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
            original == null && preview == null && thumbnail == null -> Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator()
                if (progress > 0f) {
                    Text("${(progress * 100).toInt()}%", color = Color.White, modifier = Modifier.padding(top = 12.dp))
                }
            }
        }
        if (active && fullQuality && original == null && (thumbnail != null || preview != null) && message == null) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().statusBarsPadding(),
            )
        }
    }
}

private const val MAX_DIMENSION = 4096
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val DOUBLE_TAP_MS = 150

