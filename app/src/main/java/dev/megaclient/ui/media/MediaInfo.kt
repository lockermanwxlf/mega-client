package dev.megaclient.ui.media

import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.megaclient.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** What the info sheet shows about a photo or video. Unknown values are null. */
data class MediaDetails(
    val handle: Long,
    val name: String,
    val size: Long,
    /** When the file was last modified, as uploaded (seconds). */
    val modified: Long?,
    /** When it was added to the drive (seconds). */
    val added: Long?,
    val width: Int?,
    val height: Int?,
    val durationSeconds: Int?,
    val taken: String?,
    val camera: String?,
    val folderHandle: Long?,
    val folderName: String?,
    val folderPath: String?,
)

/**
 * Collects [handle]'s details. Dimensions come from MEGA's media attributes (set for videos),
 * else from [local] (the downloaded original of a photo, which also gives the camera and the
 * date taken), else from [playerSize] (what the player decoded).
 */
suspend fun loadMediaDetails(
    graph: AppGraph,
    handle: Long,
    local: (() -> java.io.InputStream)? = null,
    playerSize: Pair<Int, Int>? = null,
    playerDurationMs: Long? = null,
): MediaDetails? {
    val base = graph.sdk.read {
        val node = getNodeByHandle(handle) ?: return@read null
        val parent = getParentNode(node)
        val isRoot = parent != null && parent.handle == rootNode?.handle
        MediaDetails(
            handle = handle,
            name = node.name ?: "",
            size = node.size,
            modified = node.modificationTime.takeIf { it > 0 },
            added = node.creationTime.takeIf { it > 0 },
            width = node.width.takeIf { it > 0 },
            height = node.height.takeIf { it > 0 },
            durationSeconds = node.duration.takeIf { it > 0 },
            taken = null,
            camera = null,
            folderHandle = parent?.handle,
            folderName = if (isRoot) "Cloud drive" else parent?.name,
            folderPath = parent?.let { if (isRoot) null else getNodePath(it) },
        )
    } ?: return null

    var details = base
    if (local != null) details = withContext(Dispatchers.IO) { withPhotoDetails(details, local) }
    if (details.width == null && playerSize != null && playerSize.first > 0) {
        details = details.copy(width = playerSize.first, height = playerSize.second)
    }
    if (details.durationSeconds == null && playerDurationMs != null && playerDurationMs > 0) {
        details = details.copy(durationSeconds = (playerDurationMs / 1000).toInt())
    }
    return details
}

private fun withPhotoDetails(details: MediaDetails, open: () -> java.io.InputStream): MediaDetails {
    var result = details
    val exif = runCatching { open().use { ExifInterface(it) } }.getOrNull()
    if (result.width == null) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { open().use { BitmapFactory.decodeStream(it, null, bounds) } }
        if (bounds.outWidth > 0) {
            // A portrait photo is often stored sideways with an orientation tag.
            val sideways = when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
                ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE -> true
                else -> false
            }
            result = if (sideways) result.copy(width = bounds.outHeight, height = bounds.outWidth)
            else result.copy(width = bounds.outWidth, height = bounds.outHeight)
        }
    }
    if (exif != null) {
        val taken = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { raw ->
            runCatching {
                val parsed = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).parse(raw)!!
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(parsed)
            }.getOrNull()
        }
        val camera = listOfNotNull(exif.getAttribute(ExifInterface.TAG_MAKE), exif.getAttribute(ExifInterface.TAG_MODEL))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .let { parts ->
                // "Google Pixel 7" rather than "Google Google Pixel 7".
                if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) listOf(parts[1]) else parts
            }
            .joinToString(" ")
            .takeIf { it.isNotEmpty() }
        result = result.copy(taken = taken, camera = camera)
    }
    return result
}

/** Bottom sheet with a file's details and the folder it's in; tapping the folder opens it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaInfoSheet(details: MediaDetails?, onDismiss: () -> Unit, onOpenFolder: (Long) -> Unit) {
    val context = LocalContext.current
    val dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            if (details == null) {
                Text("Loading…", modifier = Modifier.padding(24.dp))
                return@Column
            }
            Text(
                details.name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(16.dp))

            val folder = details.folderHandle
            if (folder != null && details.folderName != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpenFolder(folder) }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(details.folderName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        details.folderPath?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Open folder")
                }
                Spacer(Modifier.height(8.dp))
            }

            if (details.width != null && details.height != null) {
                val megapixels = details.width.toLong() * details.height / 1_000_000.0
                val mp = if (megapixels >= 1) " · %.1f MP".format(megapixels) else ""
                InfoRow("Dimensions", "${details.width} × ${details.height}$mp")
            }
            details.durationSeconds?.let { InfoRow("Duration", formatDuration(it)) }
            InfoRow("Size", Formatter.formatFileSize(context, details.size))
            details.taken?.let { InfoRow("Taken", it) }
            details.camera?.let { InfoRow("Camera", it) }
            details.modified?.let { InfoRow("Modified", dates.format(Date(it * 1000))) }
            details.added?.let { InfoRow("Added", dates.format(Date(it * 1000))) }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(110.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

private fun formatDuration(seconds: Int): String {
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
