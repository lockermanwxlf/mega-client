package dev.megaclient.ui.drive

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.settings.Settings
import dev.megaclient.settings.SortField

/** The sort button: what to sort by, and which way. Applies to every folder. */
@Composable
fun SortMenu(settings: Settings) {
    val order by settings.sortOrder.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }

    @Composable
    fun Item(label: String, checked: Boolean, onClick: () -> Unit) = DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = {
            if (checked) Icon(Icons.Default.Check, null) else Spacer(Modifier.size(24.dp))
        },
        onClick = onClick,
    )

    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SortField.entries.forEach { field ->
                Item(field.label, order.by == field) {
                    settings.setSortOrder(order.copy(by = field))
                    open = false
                }
            }
            HorizontalDivider()
            val (up, down) = when (order.by) {
                SortField.NAME -> "A to Z" to "Z to A"
                else -> "Oldest first" to "Newest first"
            }
            Item(up, !order.descending) {
                settings.setSortOrder(order.copy(descending = false))
                open = false
            }
            Item(down, order.descending) {
                settings.setSortOrder(order.copy(descending = true))
                open = false
            }
        }
    }
}
