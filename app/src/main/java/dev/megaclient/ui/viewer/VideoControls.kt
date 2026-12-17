package dev.megaclient.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import dev.megaclient.ui.common.durationText
import kotlinx.coroutines.delay

/**
 * A video's controls, along the bottom so the picture's middle stays clear: play, back and
 * forward around the time, loop and sound, and the seek bar under them. While paused, back and
 * forward step one frame instead of [ViewerViewModel.SEEK_BACK_MS] and [ViewerViewModel.SEEK_FORWARD_MS].
 */
@Composable
internal fun VideoControls(
    player: Player,
    state: VideoState,
    muted: Boolean,
    onTouched: () -> Unit,
    onPlay: () -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onScrub: (Long) -> Unit,
    onScrubDone: (Long) -> Unit,
    onMute: () -> Unit,
    onLoop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var position by remember { mutableLongStateOf(player.currentPosition) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            delay(POLL_MS)
        }
    }
    // Where the seek bar is being dragged to, as a fraction.
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs
    val shown = scrubbing?.let { (it * duration).toLong() } ?: position
    val paused = !state.playing
    val touch = { action: () -> Unit -> { onTouched(); action() } }

    Column(
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .padding(start = 8.dp, end = 8.dp, top = 24.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                IconButton(onClick = touch(onPlay)) {
                    if (state.playing) Icon(Icons.Filled.Pause, "Pause", tint = Color.White)
                    else Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White)
                }
            }
            IconButton(onClick = touch(onBack)) {
                if (paused) Icon(Icons.Filled.SkipPrevious, "Back one frame", tint = Color.White)
                else SeekIcon(ViewerViewModel.SEEK_BACK_MS, forward = false)
            }
            Text(
                "${durationText(shown)} / ${durationText(duration)}",
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            IconButton(onClick = touch(onForward)) {
                if (paused) Icon(Icons.Filled.SkipNext, "Forward one frame", tint = Color.White)
                else SeekIcon(ViewerViewModel.SEEK_FORWARD_MS, forward = true)
            }
            Row(Modifier.weight(1f), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                IconButton(onClick = touch(onLoop)) {
                    if (state.loop) Icon(Icons.Filled.RepeatOne, "Stop repeating", tint = Color.White)
                    else Icon(Icons.Filled.Repeat, "Repeat", tint = Color.White.copy(alpha = 0.6f))
                }
                IconButton(onClick = touch(onMute)) {
                    if (muted) Icon(Icons.AutoMirrored.Filled.VolumeOff, "Unmute", tint = Color.White)
                    else Icon(Icons.AutoMirrored.Filled.VolumeUp, "Mute", tint = Color.White)
                }
            }
        }
        Slider(
            value = if (duration > 0) (shown.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = {
                onTouched()
                scrubbing = it
                onScrub((it * duration).toLong())
            },
            onValueChangeFinished = {
                scrubbing?.let { onScrubDone((it * duration).toLong()) }
                position = shown
                scrubbing = null
            },
            enabled = duration > 0,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f),
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        )
    }
}

/** The circular arrow with the seconds it jumps inside, turned to point forward for [forward]. */
@Composable
private fun SeekIcon(millis: Long, forward: Boolean) {
    val seconds = millis / 1000
    Box(contentAlignment = Alignment.Center) {
        Icon(
            Icons.Filled.Replay,
            if (forward) "Forward $seconds seconds" else "Back $seconds seconds",
            tint = Color.White,
            modifier = Modifier.graphicsLayer(scaleX = if (forward) -1f else 1f),
        )
        Text(
            "$seconds",
            color = Color.White,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

private const val POLL_MS = 200L
