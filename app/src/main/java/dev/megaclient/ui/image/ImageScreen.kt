package dev.megaclient.ui.image

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import dev.megaclient.AppGraph
import kotlinx.coroutines.launch
import java.io.File

/**
 * Shows an image's preview (MEGA's larger rendition, a node attribute fetched outside the
 * transfer queue). Until it arrives, the small thumbnail stands in for it, blurred, with a
 * loading bar; the preview then fades in over it. The thumbnail is usually already cached from
 * the folder list, so something is on screen from the first frame.
 */
@Composable
fun ImageScreen(graph: AppGraph, handle: Long, onBack: () -> Unit) {
    val context = LocalContext.current
    var thumbnail by remember(handle) { mutableStateOf(graph.thumbnails.cached(handle)) }
    var preview by remember(handle) { mutableStateOf(graph.previews.cached(handle)) }
    var previewLookupDone by remember(handle) { mutableStateOf(preview != null) }
    var previewDrawn by remember(handle) { mutableStateOf(false) }

    LaunchedEffect(handle) {
        if (preview != null) return@LaunchedEffect
        graph.session.awaitReady()
        if (thumbnail == null) launch { thumbnail = runCatching { graph.thumbnails.get(handle) }.getOrNull() }
        preview = runCatching { graph.previews.get(handle) }.getOrNull()
        previewLookupDone = true
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    val loadingPreview = !previewDrawn && (!previewLookupDone || preview != null)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier
                .fillMaxSize()
                .transformable(transform)
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
        ) {
            val standIn = thumbnail
            if (standIn != null && !previewDrawn) {
                AsyncImage(
                    model = standIn,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    // Blur (Android 12+) makes the upscaled thumbnail read as a placeholder.
                    modifier = Modifier.fillMaxSize().then(if (loadingPreview) Modifier.blur(6.dp) else Modifier),
                )
            }
            preview?.let { file ->
                AsyncImage(
                    model = ImageRequest.Builder(context).data(file).crossfade(250).build(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    onSuccess = { previewDrawn = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        when {
            loadingPreview && thumbnail == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            previewLookupDone && preview == null && thumbnail == null ->
                Text("No preview available", color = Color.White, modifier = Modifier.align(Alignment.Center))
        }
        if (loadingPreview && thumbnail != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth().statusBarsPadding())
        }
        IconButton(onClick = onBack, modifier = Modifier.statusBarsPadding().padding(4.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
        }
    }
}
