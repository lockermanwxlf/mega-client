package dev.megaclient.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.megaclient.BuildConfig
import dev.megaclient.settings.ExistingFileAction
import dev.megaclient.AppGraph
import dev.megaclient.util.Storage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(graph: AppGraph, onBack: () -> Unit) {
    val settings = graph.settings
    val context = LocalContext.current
    val existingFiles by settings.existingFiles.collectAsStateWithLifecycle()
    val downloadFolder by settings.downloadFolder.collectAsStateWithLifecycle()
    val includePreviews by settings.includePreviews.collectAsStateWithLifecycle()
    val downloadToPrivate by settings.downloadToPrivate.collectAsStateWithLifecycle()
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) Storage.setDownloadFolder(context, settings, uri)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            Text(
                "Downloads",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp),
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { pickFolder.launch(downloadFolder?.let(Uri::parse)) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Download folder", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        downloadFolder?.let(Storage::folderLabel) ?: "Not chosen yet; you'll be asked on your first download",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { pickFolder.launch(downloadFolder?.let(Uri::parse)) }) {
                    Text(if (downloadFolder == null) "Choose" else "Change")
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = downloadToPrivate, onValueChange = settings::setDownloadToPrivate, role = Role.Switch)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Save downloads in private storage", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "The Download button in the photo, video and file viewers keeps an encrypted copy inside the " +
                            "app instead of saving to the folder above. Find them in ⋮ → Private files. In Drive, " +
                            "selected items have a button for each.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.size(16.dp))
                Switch(checked = downloadToPrivate, onCheckedChange = null)
            }
            Text(
                "When a file is already in the download folder",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Column(Modifier.selectableGroup()) {
                ExistingFileAction.entries.forEach { action ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = action == existingFiles,
                                onClick = { settings.setExistingFiles(action) },
                                role = Role.RadioButton,
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(selected = action == existingFiles, onClick = null)
                        Spacer(Modifier.size(16.dp))
                        Column {
                            Text(action.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                action.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            SecuritySettings(graph)
            PhotoSettings(graph)
            StorageSettings(graph)
            TransferQuotaSettings(graph)
            Text(
                "Updates",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 24.dp, end = 16.dp),
            )
            if (BuildConfig.UPDATES_ENABLED) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = includePreviews,
                            onValueChange = settings::setIncludePreviews,
                            role = Role.Switch,
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Include preview builds", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Also offer the latest build of the main branch, not only releases.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = includePreviews, onCheckedChange = null)
                }
            }
            Text(
                buildString {
                    append("Version ${BuildConfig.VERSION_NAME}")
                    when (BuildConfig.UPDATE_CHANNEL) {
                        "preview" -> append(" (preview build)")
                        "local" -> append(" (local build: update checks are off)")
                    }
                    append(" · MEGA SDK ${BuildConfig.MEGA_SDK_VERSION}")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}
