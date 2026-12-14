package dev.megaclient.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.AppGraph
import dev.megaclient.settings.MediaPolicy
import dev.megaclient.settings.Network

private val speedLimits = listOf(250_000L, 500_000L, 1_000_000L, 2_000_000L, 5_000_000L, 0L)

private fun speedLabel(bytesPerSecond: Long): String = when {
    bytesPerSecond <= 0 -> "No limit"
    bytesPerSecond >= 1_000_000 -> "${bytesPerSecond / 1_000_000} MB/s"
    else -> "${bytesPerSecond / 1000} KB/s"
}

/** How photos and previews load, set separately for Wi-Fi and mobile data. */
@Composable
fun PhotoSettings(graph: AppGraph) {
    val now by graph.network.network.collectAsStateWithLifecycle()
    SectionTitle("Photos and previews")
    Text(
        "Previews are sharper than thumbnails and don't use transfer quota, so they're fetched " +
            "ahead for photos on screen and a few swipes away. Full-quality originals use transfer " +
            "quota. Using ${if (now == Network.WIFI) "Wi-Fi" else "mobile data"} now.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
    Network.entries.forEach { network -> NetworkPolicy(graph, network) }
}

@Composable
private fun NetworkPolicy(graph: AppGraph, network: Network) {
    val policy by graph.settings.mediaPolicy(network).collectAsStateWithLifecycle()
    var editingSpeed by remember { mutableStateOf(false) }
    fun set(change: MediaPolicy) = graph.settings.setMediaPolicy(network, change)

    Text(
        if (network == Network.WIFI) "On Wi-Fi" else "On mobile data",
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
    SwitchRow(
        title = "Load previews",
        detail = "Show a preview while the original loads",
        checked = policy.previews,
        onChange = { set(policy.copy(previews = it)) },
    )
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = policy.previews) { editingSpeed = true }
            .alpha(if (policy.previews) 1f else 0.38f)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column {
            Text("Preview speed limit", style = MaterialTheme.typography.bodyLarge)
            Text(
                speedLabel(policy.previewSpeedLimit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    SwitchRow(
        title = "Load full-quality photos",
        detail = if (policy.fullQuality) "Download the original of each photo you open"
        else "Only on request: tap HD on a photo to load its original",
        checked = policy.fullQuality,
        onChange = { set(policy.copy(fullQuality = it)) },
    )

    if (editingSpeed) {
        AlertDialog(
            onDismissRequest = { editingSpeed = false },
            title = { Text("Preview speed limit") },
            text = {
                Column(Modifier.selectableGroup()) {
                    speedLimits.forEach { option ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = option == policy.previewSpeedLimit,
                                    onClick = {
                                        editingSpeed = false
                                        set(policy.copy(previewSpeedLimit = option))
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == policy.previewSpeedLimit, onClick = null)
                            Spacer(Modifier.size(16.dp))
                            Text(speedLabel(option))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { editingSpeed = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, onValueChange = onChange, role = Role.Switch)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
