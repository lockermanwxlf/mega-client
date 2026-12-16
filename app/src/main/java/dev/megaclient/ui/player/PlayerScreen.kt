package dev.megaclient.ui.player

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import android.view.View
import androidx.media3.common.C
import dev.megaclient.AppGraph
import dev.megaclient.ui.common.rememberDownloader
import dev.megaclient.ui.media.MediaDetails
import dev.megaclient.ui.media.MediaInfoSheet
import dev.megaclient.ui.media.MediaTopBar
import dev.megaclient.ui.media.loadMediaDetails
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.RepeatModeUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(graph: AppGraph, viewModel: PlayerViewModel, onBack: () -> Unit, onOpenFolder: (Long) -> Unit) {
    val error by viewModel.error.collectAsStateWithLifecycle()
    val current by viewModel.current.collectAsStateWithLifecycle()
    val download = rememberDownloader(graph)
    val export = dev.megaclient.ui.privatefiles.rememberExporter(graph)
    val private = viewModel.privateId != null
    // The bar follows the player's own controls: a tap shows both, and both hide together.
    var controlsVisible by remember { mutableStateOf(true) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var details by remember { mutableStateOf<MediaDetails?>(null) }
    LaunchedEffect(showInfo, current) {
        if (!showInfo) return@LaunchedEffect
        details = null
        val player = viewModel.player
        details = loadMediaDetails(
            graph,
            current.first,
            playerSize = player.videoSize.let { it.width to it.height },
            playerDurationMs = player.duration.takeIf { it != C.TIME_UNSET },
        )
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    player = viewModel.player
                    setShowNextButton(true)
                    setShowPreviousButton(true)
                    // Off moves on through the folder; one repeats the video playing now.
                    setRepeatToggleModes(RepeatModeUtil.REPEAT_TOGGLE_MODE_ONE)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    setControllerAnimationEnabled(false)
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { controlsVisible = it == View.VISIBLE },
                    )
                }
            },
            // Detach at once so the video surface can't outlive the screen.
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        MediaTopBar(
            visible = controlsVisible || error != null,
            title = current.second,
            onBack = onBack,
            onDownload = {
                val stored = if (private) graph.privateFiles.findByHandle(current.first) else null
                if (stored != null) export(listOf(stored)) else download(current.first, current.second)
            },
            onInfo = if (private) null else ({ showInfo = true }),
        )
        if (showInfo) {
            MediaInfoSheet(details, onDismiss = { showInfo = false }, onOpenFolder = {
                showInfo = false
                onOpenFolder(it)
            })
        }
        error?.let {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(it, color = Color.White, textAlign = TextAlign.Center)
                TextButton(onClick = viewModel::retry) { Text("Retry") }
            }
        }
    }
}
