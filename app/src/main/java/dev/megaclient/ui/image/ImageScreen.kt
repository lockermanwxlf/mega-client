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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.ui.common.rememberDownloader
import dev.megaclient.ui.media.MediaDetails
import dev.megaclient.ui.media.MediaInfoSheet
import dev.megaclient.ui.media.MediaTopBar
import dev.megaclient.ui.media.loadMediaDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

/** A photo in the viewer's pager. */
private data class Photo(val handle: Long, val name: String)

/**
 * Photos, swiping left and right through the folder's photos in the drive's sort order. Each
 * photo shows the best image it has: its thumbnail (blurred), then its preview, then the
 * original. Previews are fetched for the photos a few swipes either way; they don't count toward
 * transfer quota. The original, which does, is downloaded once into [AppGraph.originals], only
 * when the pager settles on the photo, and only if the connection's settings allow it (the HD
 * button loads it otherwise).
 */
@Composable
fun ImageScreen(graph: AppGraph, handle: Long, onBack: () -> Unit, onOpenFolder: (Long) -> Unit) {
    val download = rememberDownloader(graph)
    var photos by remember(handle) { mutableStateOf(listOf(Photo(handle, ""))) }
    val pager = rememberPagerState { photos.size }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var details by remember { mutableStateOf<MediaDetails?>(null) }
    // Swiping to the next photo is off while the current one is zoomed in, so a drag pans it.
    var zoomed by remember { mutableStateOf(false) }
    val policy by graph.mediaPolicy.collectAsStateWithLifecycle()
    // Photos whose original the user asked for while full quality is off.
    var requested by remember { mutableStateOf(setOf<Long>()) }

    // Previews for the photos a few swipes either way.
    val prefetchOwner = remember { Any() }
    DisposableEffect(prefetchOwner) { onDispose { graph.previews.drop(prefetchOwner) } }
    LaunchedEffect(photos, pager.currentPage) {
        val page = pager.currentPage
        val near = (1..NEIGHBOURS).flatMap { listOf(page + it, page - it) }
            .mapNotNull { photos.getOrNull(it)?.handle }
        graph.previews.want(prefetchOwner, PreviewQueue.NEAR, near)
    }

    LaunchedEffect(handle) {
        graph.session.awaitReady()
        val siblings = runCatching { siblingPhotos(graph, handle) }.getOrNull()
        val index = siblings?.indexOfFirst { it.handle == handle } ?: -1
        if (siblings != null && index >= 0) {
            photos = siblings
            pager.scrollToPage(index)
        } else {
            photos = listOf(Photo(handle, graph.sdk.read { getNodeByHandle(handle)?.name } ?: ""))
        }
    }

    val current = photos.getOrNull(pager.currentPage) ?: photos.first()
    LaunchedEffect(showInfo, current.handle) {
        if (!showInfo) return@LaunchedEffect
        details = null
        details = loadMediaDetails(graph, current.handle, local = graph.originals.cached(current.handle))
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            key = { photos[it].handle },
            userScrollEnabled = !zoomed,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            PhotoPage(
                graph = graph,
                handle = photos[page].handle,
                // Only the photo the pager has settled on downloads its original.
                active = pager.settledPage == page,
                fullQuality = policy.fullQuality || photos[page].handle in requested,
                onTap = { chromeVisible = !chromeVisible },
                onZoomed = { if (pager.currentPage == page) zoomed = it },
            )
        }

        MediaTopBar(
            visible = chromeVisible,
            title = current.name,
            onBack = onBack,
            onDownload = { download(current.handle, current.name) },
            onInfo = { showInfo = true },
            onFullQuality = if (!policy.fullQuality && current.handle !in requested &&
                graph.originals.cached(current.handle) == null
            ) {
                { requested = requested + current.handle }
            } else null,
        )
        if (showInfo) {
            MediaInfoSheet(details, onDismiss = { showInfo = false }, onOpenFolder = {
                showInfo = false
                onOpenFolder(it)
            })
        }
    }
}

@Composable
private fun PhotoPage(
    graph: AppGraph,
    handle: Long,
    active: Boolean,
    fullQuality: Boolean,
    onTap: () -> Unit,
    onZoomed: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var thumbnail by remember(handle) { mutableStateOf(graph.thumbnails.cached(handle)) }
    var preview by remember(handle) { mutableStateOf(graph.previews.cached(handle)) }
    var original by remember(handle) { mutableStateOf(graph.originals.cached(handle)) }
    var progress by remember(handle) { mutableFloatStateOf(0f) }
    var error by remember(handle) { mutableStateOf<String?>(null) }
    var drawn by remember(handle) { mutableStateOf(false) }
    var previewDrawn by remember(handle) { mutableStateOf(false) }
    var attempt by remember(handle) { mutableIntStateOf(0) }

    LaunchedEffect(handle) {
        if (thumbnail != null || preview != null || original != null) return@LaunchedEffect
        graph.session.awaitReady()
        thumbnail = runCatching { graph.thumbnails.get(handle) }.getOrNull()
    }
    // The photo on screen jumps the preview queue.
    LaunchedEffect(handle, active) {
        if (preview != null || original != null) return@LaunchedEffect
        graph.session.awaitReady()
        preview = graph.previews.get(handle, if (active) PreviewQueue.NOW else PreviewQueue.NEAR)
    }
    // Leaving the photo before its original arrives cancels the download.
    LaunchedEffect(handle, active, fullQuality, attempt) {
        if (!active || !fullQuality || original != null) return@LaunchedEffect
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

/** The photos in [handle]'s folder, in the drive's sort order. */
private suspend fun siblingPhotos(graph: AppGraph, handle: Long): List<Photo> {
    val order = graph.settings.sortOrder.value.sdkOrder
    return graph.sdk.read {
        val parent = getNodeByHandle(handle)?.let { getParentNode(it) } ?: return@read emptyList()
        val filter = MegaSearchFilter.createInstance().apply {
            byLocationHandle(parent.handle)
            byCategory(MegaApiJava.FILE_TYPE_PHOTO)
        }
        getChildren(filter, order, null, MegaSearchPage.createInstance(0, MAX_PHOTOS))
            .map { Photo(it.handle, it.name ?: "") }
    }
}

private const val MAX_DIMENSION = 4096
private const val NEIGHBOURS = 3
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val DOUBLE_TAP_MS = 150
private const val MAX_PHOTOS = 5000L
