package dev.megaclient.ui.common

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.megaclient.sdk.NodeAttributeLoader
import dev.megaclient.sdk.NodeRow
import java.util.Calendar

/*
 * The pieces every file list in the app is built from: rows, icons, thumbnails, the selection
 * bar, and how sizes and dates read.
 */

/**
 * MEGA's thumbnail for [handle]: from the cache at once, else fetched. Only what's composed asks,
 * so a list only fetches the thumbnails on screen. Null while there's none.
 */
@Composable
fun rememberThumbnail(handle: Long, hasThumbnail: Boolean, thumbnails: NodeAttributeLoader): Any? {
    val image by produceState<Any?>(thumbnails.cached(handle), handle, hasThumbnail) {
        if (value == null && hasThumbnail) value = thumbnails.get(handle)
    }
    return image
}

/** A list row's 40dp leading image: [image] if there is one, else the file's icon. */
@Composable
fun FileListIcon(name: String, isFolder: Boolean, image: Any?, selected: Boolean = false) {
    val size = Modifier.size(40.dp)
    when {
        selected -> Icon(Icons.Default.CheckCircle, "Selected", size, tint = MaterialTheme.colorScheme.primary)
        image != null -> AsyncImage(
            model = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = size.clip(RoundedCornerShape(6.dp)),
        )
        else -> Icon(fileIcon(name, isFolder), null, size, tint = MaterialTheme.colorScheme.primary)
    }
}

/** [FileListIcon] for a node in the drive, with its thumbnail. */
@Composable
fun NodeIcon(row: NodeRow, thumbnails: NodeAttributeLoader, selected: Boolean = false) {
    val image = if (row.isFolder) null else rememberThumbnail(row.handle, row.hasThumbnail, thumbnails)
    FileListIcon(row.name, row.isFolder, image, selected)
}

/** A tile for a grid: [image] filling it, or the file's icon on a plain background (also if [image] can't be shown). */
@Composable
fun MediaTile(name: String, image: Any?, modifier: Modifier = Modifier.fillMaxSize()) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        var failed by remember(image) { mutableStateOf(false) }
        if (image == null || failed) {
            Icon(fileIcon(name), name, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (image != null && !failed) {
            AsyncImage(
                model = image,
                contentDescription = name,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** A row in a file list: an icon, the name, and a line under it. Long-press selects. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileListRow(
    name: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    icon: @Composable () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon()
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

/** The top bar while items are selected: the count, cancel, select all, then [actions]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionTopBar(count: Int, onCancel: () -> Unit, onSelectAll: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    TopAppBar(
        title = { Text("$count selected") },
        navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.Default.Close, "Cancel selection") } },
        actions = {
            IconButton(onClick = onSelectAll) { Icon(Icons.Default.SelectAll, "Select all") }
            actions()
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    )
}

/** "4.2 MB · 3 days ago"; either part is left out when unknown. [modified] is in Unix seconds. */
fun sizeAndDate(context: Context, size: Long?, modified: Long): String = listOfNotNull(
    size?.let { Formatter.formatShortFileSize(context, it) },
    if (modified > 0) DateUtils.getRelativeTimeSpanString(modified * 1000).toString() else null,
).joinToString(" · ")

/** A day heading: "Today", "Yesterday", or the date (with the year when it isn't this year). */
fun dayLabel(context: Context, seconds: Long): String {
    val millis = seconds * 1000
    if (DateUtils.isToday(millis)) return "Today"
    if (DateUtils.isToday(millis + DateUtils.DAY_IN_MILLIS)) return "Yesterday"
    val sameYear = Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.YEAR) ==
        Calendar.getInstance().get(Calendar.YEAR)
    val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or
        (if (sameYear) DateUtils.FORMAT_NO_YEAR else DateUtils.FORMAT_SHOW_YEAR)
    return DateUtils.formatDateTime(context, millis, flags)
}
