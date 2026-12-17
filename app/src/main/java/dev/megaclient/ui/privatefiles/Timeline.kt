package dev.megaclient.ui.privatefiles

import android.text.format.DateFormat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateEntry
import dev.megaclient.sdk.FileKind
import java.util.Calendar
import java.util.Locale

/**
 * Photos and videos by the day they're from, newest first, as photo apps show them: rows of
 * tiles kept to their own shape and stretched to fill the width. On a wide screen (an unfolded
 * phone, a tablet) days with only a few fit side by side; on a narrow one each day starts a row.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Timeline(
    graph: AppGraph,
    files: List<PrivateEntry>,
    selected: Set<String>,
    onClick: (PrivateEntry) -> Unit,
    onLongClick: (PrivateEntry) -> Unit,
) {
    val days = remember(files) { byDay(files) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WIDE
        val padding = if (wide) 24.dp else 0.dp
        val gap = if (wide) 4.dp else 2.dp
        val rowHeight = if (wide) 200.dp else 120.dp
        val space = maxWidth - padding * 2
        val lines = remember(days, space, wide) {
            layoutTimeline(days, ::aspectOf, space.value, rowHeight.value, gap.value, DAY_GAP.value, shareRows = wide)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = padding, end = padding, bottom = 16.dp)) {
            items(lines, key = { it.key }) { line ->
                Row(Modifier.fillMaxWidth().padding(bottom = gap), horizontalArrangement = Arrangement.spacedBy(DAY_GAP)) {
                    for (part in line.parts) {
                        Column(if (line.justified) Modifier.fillMaxWidth() else Modifier) {
                            if (part.header != null) {
                                Text(
                                    part.header,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    modifier = Modifier.padding(start = if (wide) 0.dp else 12.dp, top = 20.dp, bottom = 12.dp),
                                )
                            }
                            Row(
                                (if (line.justified) Modifier.fillMaxWidth() else Modifier).height(line.height.dp),
                                horizontalArrangement = Arrangement.spacedBy(gap),
                            ) {
                                for (entry in part.items) {
                                    val shape = if (line.justified) Modifier.weight(aspectOf(entry)) else Modifier.width((aspectOf(entry) * line.height).dp)
                                    Tile(graph, entry, entry.id in selected, shape.fillMaxHeight(), onClick, onLongClick)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(
    graph: AppGraph,
    entry: PrivateEntry,
    selected: Boolean,
    modifier: Modifier,
    onClick: (PrivateEntry) -> Unit,
    onLongClick: (PrivateEntry) -> Unit,
) {
    Box(modifier.combinedClickable(onClick = { onClick(entry) }, onLongClick = { onLongClick(entry) })) {
        GalleryThumbnail(graph, entry)
        if (FileKind.of(entry.name) == FileKind.VIDEO) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (entry.duration > 0) {
                    Text(durationText(entry.duration), style = BadgeText, modifier = Modifier.padding(end = 4.dp))
                }
                Icon(Icons.Outlined.PlayCircle, contentDescription = "Video", tint = Color.White, modifier = Modifier.size(20.dp))
            }
        }
        if (selected) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
            Icon(
                Icons.Default.CheckCircle,
                contentDescription = "Selected",
                tint = Color.White,
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp).size(24.dp),
            )
        }
    }
}

/** One row on screen: one day's tiles, or (on a wide screen) several short days side by side. */
internal data class TimelineLine<T>(
    val parts: List<TimelinePart<T>>,
    /** Tile height in dp. */
    val height: Float,
    /** Whether the tiles are stretched to fill the width exactly (sized by their shape's share). */
    val justified: Boolean,
    val key: String,
)

/** A day's tiles within a row; [header] is the day, on the row where the day starts. */
internal data class TimelinePart<T>(val header: String?, val items: List<T>)

/**
 * Lays [days] out in rows [width] wide. Each row of a day is filled with tiles at about
 * [rowHeight] high, then scaled so it fills the width exactly; a day's last row is left short at
 * [rowHeight]. With [shareRows], a day that fits in one short row goes on the row before it when
 * there's room, [dayGap] apart.
 */
internal fun <T> layoutTimeline(
    days: List<Pair<String, List<T>>>,
    aspect: (T) -> Float,
    width: Float,
    rowHeight: Float,
    gap: Float,
    dayGap: Float,
    shareRows: Boolean,
): List<TimelineLine<T>> {
    val lines = ArrayList<TimelineLine<T>>()
    var shared = ArrayList<TimelinePart<T>>()
    var sharedWidth = 0f
    var sharedKey = ""

    fun flushShared() {
        if (shared.isNotEmpty()) lines += TimelineLine(shared, rowHeight, justified = false, key = sharedKey)
        shared = ArrayList()
        sharedWidth = 0f
    }

    for ((day, items) in days) {
        if (items.isEmpty()) continue
        val rows = fillRows(items, aspect, width, rowHeight, gap)
        val only = rows.singleOrNull()
        if (shareRows && only != null && !only.full) {
            val w = only.items.sumOf { aspect(it).toDouble() }.toFloat() * rowHeight + gap * (only.items.size - 1)
            if (shared.isNotEmpty() && sharedWidth + dayGap + w <= width) {
                shared += TimelinePart(day, only.items)
                sharedWidth += dayGap + w
                continue
            }
            flushShared()
            shared += TimelinePart(day, only.items)
            sharedWidth = w
            sharedKey = "day:$day"
            continue
        }
        flushShared()
        rows.forEachIndexed { i, row ->
            lines += TimelineLine(
                listOf(TimelinePart(if (i == 0) day else null, row.items)),
                row.height,
                justified = row.full,
                key = "day:$day:$i",
            )
        }
    }
    flushShared()
    return lines
}

private class FilledRow<T>(val items: List<T>, val height: Float, val full: Boolean)

/**
 * Splits [items] into rows: each takes tiles until it's full, ending where its height comes
 * closest to [rowHeight]. The last row, if not full, keeps [rowHeight].
 */
private fun <T> fillRows(items: List<T>, aspect: (T) -> Float, width: Float, rowHeight: Float, gap: Float): List<FilledRow<T>> {
    val rows = ArrayList<FilledRow<T>>()
    var row = ArrayList<T>()
    var shapes = 0f
    fun heightOf(count: Int, sum: Float) = (width - gap * (count - 1)) / sum
    for (item in items) {
        val a = aspect(item)
        val withIt = heightOf(row.size + 1, shapes + a)
        if (withIt > rowHeight) {
            row += item
            shapes += a
            continue
        }
        if (row.isNotEmpty()) {
            val without = heightOf(row.size, shapes)
            if (without - rowHeight < rowHeight - withIt) {
                rows += FilledRow(row, without, full = true)
                row = arrayListOf(item)
                shapes = a
                continue
            }
        }
        row += item
        rows += FilledRow(row, withIt, full = true)
        row = ArrayList()
        shapes = 0f
    }
    if (row.isNotEmpty()) rows += FilledRow(row, rowHeight, full = false)
    return rows
}

/** Width over height, kept between tall-portrait and panorama so no tile gets too thin. */
private fun aspectOf(entry: PrivateEntry): Float =
    if (entry.width > 0 && entry.height > 0) (entry.width.toFloat() / entry.height).coerceIn(0.5f, 2.5f) else 1f

/** [files] (newest first) by the local day they're from, each labelled like "Tue, Nov 10". */
private fun byDay(files: List<PrivateEntry>): List<Pair<String, List<PrivateEntry>>> {
    val locale = Locale.getDefault()
    val calendar = Calendar.getInstance()
    val sameYear = calendar.get(Calendar.YEAR)
    val shortPattern = DateFormat.getBestDateTimePattern(locale, "EEEMMMd")
    val longPattern = DateFormat.getBestDateTimePattern(locale, "EEEMMMdyyyy")
    val days = LinkedHashMap<Long, MutableList<PrivateEntry>>()
    val labels = HashMap<Long, String>()
    for (entry in files) {
        val millis = entry.modified * 1000
        calendar.timeInMillis = millis
        val day = calendar.get(Calendar.YEAR) * 1000L + calendar.get(Calendar.DAY_OF_YEAR)
        days.getOrPut(day) {
            val pattern = if (calendar.get(Calendar.YEAR) == sameYear) shortPattern else longPattern
            labels[day] = DateFormat.format(pattern, millis).toString()
            ArrayList()
        } += entry
    }
    return days.map { (day, items) -> labels.getValue(day) to items }
}

/** "0:07", "12:03", "1:02:03". */
private fun durationText(millis: Long): String {
    val total = (millis + 500) / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private val WIDE: Dp = 600.dp
private val DAY_GAP: Dp = 32.dp

private val BadgeText = TextStyle(
    color = Color.White,
    fontSize = 13.sp,
    fontWeight = FontWeight.Medium,
    shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 1f), 4f),
)
