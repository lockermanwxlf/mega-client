package dev.megaclient.ui.drive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.megaclient.settings.DownloadPeriod
import dev.megaclient.settings.FolderDownloadChoice
import dev.megaclient.settings.Settings
import java.util.Calendar

/**
 * Asks whether to download everything in the chosen folders, or only files modified in the last
 * few weeks, months or years. It opens set the way it was last used. [onDownload] gets the cut-off
 * in Unix seconds, or null for everything.
 */
@Composable
fun FolderDownloadDialog(
    title: String,
    settings: Settings,
    onDismiss: () -> Unit,
    onDownload: (modifiedSince: Long?) -> Unit,
) {
    val last = settings.folderDownload.value
    var everything by rememberSaveable { mutableStateOf(last.everything) }
    var period by rememberSaveable { mutableStateOf(last.period) }
    // Each period keeps its own number, so switching between them doesn't lose what was typed.
    var typed by rememberSaveable {
        mutableStateOf(DownloadPeriod.entries.associateWith { (last.amounts[it] ?: 1).toString() })
    }

    fun amount(p: DownloadPeriod) = typed[p]?.toIntOrNull()?.takeIf { it > 0 }
    val valid = everything || amount(period) != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download $title", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                Row(
                    Modifier.fillMaxWidth().clickable { everything = !everything },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = everything, onCheckedChange = { everything = it })
                    Text("Download everything")
                }
                if (!everything) {
                    Text(
                        "Only files modified in the last:",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp, start = 12.dp),
                    )
                    for (p in DownloadPeriod.entries) {
                        Row(
                            Modifier.fillMaxWidth().clickable { period = p },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = period == p, onClick = { period = p })
                            OutlinedTextField(
                                value = typed[p].orEmpty(),
                                onValueChange = { text ->
                                    typed = typed + (p to text.filter(Char::isDigit).take(3))
                                    period = p
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(72.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(if (amount(p) == 1) p.one else p.many)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                settings.setFolderDownload(
                    FolderDownloadChoice(
                        everything = everything,
                        period = period,
                        // A blank or zero field keeps the number it had before.
                        amounts = DownloadPeriod.entries.associateWith { amount(it) ?: last.amounts[it] ?: 1 },
                    ),
                )
                onDownload(if (everything) null else cutoff(period, amount(period)!!))
            }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The moment [amount] [period]s ago, in Unix seconds. */
private fun cutoff(period: DownloadPeriod, amount: Int): Long {
    val field = when (period) {
        DownloadPeriod.WEEK -> Calendar.WEEK_OF_YEAR
        DownloadPeriod.MONTH -> Calendar.MONTH
        DownloadPeriod.YEAR -> Calendar.YEAR
    }
    return Calendar.getInstance().apply { add(field, -amount) }.timeInMillis / 1000
}
