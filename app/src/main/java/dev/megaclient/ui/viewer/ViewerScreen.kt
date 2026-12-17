package dev.megaclient.ui.viewer

import android.app.Activity
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import coil.compose.AsyncImage
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateVideoFrame
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.PreviewQueue
import dev.megaclient.ui.common.rememberViewerSave
import dev.megaclient.ui.common.viewerSaveLabel
import dev.megaclient.ui.image.PhotoPage
import dev.megaclient.ui.media.MediaDetails
import dev.megaclient.ui.media.MediaInfoSheet
import dev.megaclient.ui.media.MediaTopBar
import dev.megaclient.ui.media.loadMediaDetails
import kotlinx.coroutines.delay

/**
 * Photos and videos, swiping left and right through the folder in the order the folder is shown
 * in: swiping left goes on down the list. Previews are fetched for the items a few swipes either
 * way. A video plays when the pager settles on it; its controls sit at the bottom and leave the
 * middle of the picture clear.
 */
@Composable
fun ViewerScreen(graph: AppGraph, viewModel: ViewerViewModel, onBack: () -> Unit, onOpenFolder: (Long) -> Unit) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val video by viewModel.video.collectAsStateWithLifecycle()
    val muted by viewModel.muted.collectAsStateWithLifecycle()
    val policy by graph.mediaPolicy.collectAsStateWithLifecycle()
    val save = rememberViewerSave(graph)
    val private = viewModel.privateId != null

    // The item on screen, by key: it stays on screen when the folder's full list arrives.
    var shownKey by rememberSaveable { mutableStateOf(viewModel.privateId ?: viewModel.handle.toString()) }
    val pager = rememberPagerState(initialPage = items.indexOfFirst { it.key == shownKey }.coerceAtLeast(0)) { items.size }
    LaunchedEffect(items) {
        val index = items.indexOfFirst { it.key == shownKey }
        if (index >= 0 && index != pager.currentPage) pager.scrollToPage(index)
    }
    LaunchedEffect(pager.currentPage) { items.getOrNull(pager.currentPage)?.let { shownKey = it.key } }

    // Only the item the pager has settled on plays.
    val settled = items.getOrNull(pager.settledPage)
    LaunchedEffect(settled) { viewModel.show(settled) }

    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    // Bumped by every tap on the controls, so they stay up while being used.
    var touched by remember { mutableIntStateOf(0) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var details by remember { mutableStateOf<MediaDetails?>(null) }
    // Swiping is off while a photo is zoomed in, so a drag pans it.
    var zoomed by remember { mutableStateOf(false) }
    // Photos whose original the user asked for while full quality is off.
    var requested by remember { mutableStateOf(setOf<Long>()) }

    val current = items.getOrNull(pager.currentPage) ?: items.first()
    val onVideo = current.kind == FileKind.VIDEO && video.key == current.key

    // Previews for the items a few swipes either way.
    val prefetchOwner = remember { Any() }
    DisposableEffect(prefetchOwner) { onDispose { graph.previews.drop(prefetchOwner) } }
    LaunchedEffect(items, pager.currentPage) {
        if (private) return@LaunchedEffect
        val page = pager.currentPage
        val near = (1..NEIGHBOURS).flatMap { listOf(page + it, page - it) }.mapNotNull { items.getOrNull(it)?.handle }
        graph.previews.want(prefetchOwner, PreviewQueue.NEAR, near)
    }

    // Playing hides the controls after a moment, as long as nothing is being touched.
    LaunchedEffect(chromeVisible, current.key, onVideo, video.playing, touched) {
        if (chromeVisible && onVideo && video.playing) {
            delay(HIDE_AFTER_MS)
            chromeVisible = false
        }
    }
    LaunchedEffect(video.ended) { if (video.ended) chromeVisible = true }

    // Leaving the app pauses; the screen being rebuilt (a fold, a rotation) doesn't.
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = LocalContext.current as? Activity
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && activity?.isChangingConfigurations != true) viewModel.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(showInfo, current.key) {
        if (!showInfo) return@LaunchedEffect
        details = null
        details = if (current.kind == FileKind.VIDEO) {
            val player = viewModel.player
            loadMediaDetails(
                graph,
                current.handle,
                playerSize = player.videoSize.let { it.width to it.height }.takeIf { onVideo },
                playerDurationMs = player.duration.takeIf { onVideo && it != C.TIME_UNSET },
            )
        } else {
            val original = graph.originals.cached(current.handle)
            val stored = current.privateId?.let(graph.privateFiles::byId) ?: graph.privateFiles.findByHandle(current.handle)
            val local: (() -> java.io.InputStream)? = when {
                stored != null -> ({ graph.privateFiles.reader(stored).stream() })
                original != null -> ({ graph.cacheCrypto.open(original) })
                else -> null
            }
            loadMediaDetails(graph, current.handle, local = local)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            key = { items[it].key },
            userScrollEnabled = !zoomed,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val item = items[page]
            val active = pager.settledPage == page
            if (item.kind == FileKind.VIDEO) {
                VideoPage(
                    graph = graph,
                    item = item,
                    viewModel = viewModel,
                    state = video.takeIf { active && it.key == item.key },
                    onTap = { chromeVisible = !chromeVisible },
                )
            } else {
                PhotoPage(
                    graph = graph,
                    handle = item.handle,
                    privateId = item.privateId,
                    active = active,
                    fullQuality = policy.fullQuality || item.handle in requested,
                    onTap = { chromeVisible = !chromeVisible },
                    onZoomed = { if (pager.currentPage == page) zoomed = it },
                )
            }
        }

        MediaTopBar(
            visible = chromeVisible || (onVideo && video.error != null),
            title = current.name,
            onBack = onBack,
            onDownload = { save(current.handle, current.name, current.privateId) },
            downloadLabel = viewerSaveLabel(current.privateId),
            onInfo = if (private) null else ({ showInfo = true }),
            onFullQuality = if (current.kind == FileKind.IMAGE && !private && !policy.fullQuality &&
                current.handle !in requested && graph.originals.cached(current.handle) == null
            ) {
                { requested = requested + current.handle }
            } else null,
        )
        if (chromeVisible && onVideo) {
            VideoControls(
                player = viewModel.player,
                state = video,
                muted = muted,
                onTouched = { touched++ },
                onPlay = viewModel::togglePlay,
                onBack = viewModel::back,
                onForward = viewModel::forward,
                onScrub = viewModel::scrub,
                onScrubDone = viewModel::scrubDone,
                onMute = viewModel::toggleMute,
                onLoop = viewModel::toggleLoop,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        if (showInfo) {
            MediaInfoSheet(details, onDismiss = { showInfo = false }, onOpenFolder = {
                showInfo = false
                onOpenFolder(it)
            })
        }
    }
}

/**
 * A video: its still (a private copy's first frame, or MEGA's preview) until the player draws its
 * first frame, then the video. [state] is set only on the page that has the player.
 */
@Composable
private fun VideoPage(graph: AppGraph, item: ViewerItem, viewModel: ViewerViewModel, state: VideoState?, onTap: () -> Unit) {
    val entry = remember(item.privateId) { item.privateId?.let(graph.privateFiles::byId) }
    var still by remember(item.key) {
        mutableStateOf<Any?>(
            if (item.privateId != null) PrivateVideoFrame(item.privateId)
            else graph.previews.cached(item.handle) ?: graph.thumbnails.cached(item.handle),
        )
    }
    var stillIsPreview by remember(item.key) { mutableStateOf(item.privateId != null || graph.previews.cached(item.handle) != null) }
    LaunchedEffect(item.key) {
        if (stillIsPreview) return@LaunchedEffect
        graph.session.awaitReady()
        if (still == null) graph.thumbnails.runCatching { get(item.handle) }.getOrNull()?.let { still = it }
        graph.previews.get(item.handle, PreviewQueue.NEAR)?.let {
            still = it
            stillIsPreview = true
        }
    }

    // The picture's shape: the player's once it knows, else as measured when it was stored.
    val size = state?.size
    val aspect = when {
        size != null && size.width > 0 && size.height > 0 -> size.width * size.pixelWidthHeightRatio / size.height
        entry != null && entry.width > 0 && entry.height > 0 -> entry.width.toFloat() / entry.height
        else -> null
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentAlignment = Alignment.Center,
    ) {
        if (state != null && state.error == null) {
            val wider = aspect != null && aspect > maxWidth / maxHeight
            AndroidView(
                factory = { SurfaceView(it).also(viewModel.player::setVideoSurfaceView) },
                // Let go of the player at once, so the surface can't outlive the page.
                onRelease = { viewModel.player.clearVideoSurfaceView(it) },
                modifier = if (aspect == null) Modifier.fillMaxSize() else Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = !wider),
            )
        }
        // The still covers the surface until the video's first frame is drawn.
        if (state?.firstFrame != true && still != null) {
            AsyncImage(
                model = still,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().then(if (stillIsPreview) Modifier else Modifier.blur(6.dp)),
            )
        }
        when {
            state?.error != null -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.error, color = Color.White, textAlign = TextAlign.Center)
                TextButton(onClick = viewModel::retry) { Text("Retry") }
            }
            state != null && (state.buffering || (!state.firstFrame && still == null)) -> CircularProgressIndicator(color = Color.White)
        }
    }
}

private const val NEIGHBOURS = 3
private const val HIDE_AFTER_MS = 3000L
