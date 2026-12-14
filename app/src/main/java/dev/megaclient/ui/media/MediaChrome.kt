package dev.megaclient.ui.media

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Hd
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * The bar over a photo or video: back, the file's name, download and info. It fades in and out
 * with [visible]; while it's hidden the system bars are hidden too, so the media has the whole
 * screen.
 */
@Composable
fun MediaTopBar(
    visible: Boolean,
    title: String,
    onBack: () -> Unit,
    onDownload: (() -> Unit)?,
    onInfo: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Shown when the photo on screen is a preview and its original isn't loaded automatically. */
    onFullQuality: (() -> Unit)? = null,
) {
    ImmersiveWhileHidden(hidden = !visible)
    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(start = 4.dp, end = 4.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Text(
                title,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
            )
            if (onFullQuality != null) {
                IconButton(onClick = onFullQuality) { Icon(Icons.Outlined.Hd, "Load full quality", tint = Color.White) }
            }
            if (onDownload != null) {
                IconButton(onClick = onDownload) { Icon(Icons.Outlined.Download, "Download", tint = Color.White) }
            }
            if (onInfo != null) {
                IconButton(onClick = onInfo) { Icon(Icons.Outlined.Info, "Info", tint = Color.White) }
            }
        }
    }
}

/** Hides the status and navigation bars while [hidden]; a swipe from the edge shows them briefly. */
@Composable
private fun ImmersiveWhileHidden(hidden: Boolean) {
    val activity = LocalContext.current as? Activity ?: return
    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
    LaunchedEffect(hidden) {
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hidden) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(controller) {
        // Light status bar icons over the black background; put back the theme's on leaving.
        val lightBars = controller.isAppearanceLightStatusBars
        controller.isAppearanceLightStatusBars = false
        onDispose {
            controller.isAppearanceLightStatusBars = lightBars
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
