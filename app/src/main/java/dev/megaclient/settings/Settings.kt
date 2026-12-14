package dev.megaclient.settings

import android.content.Context
import dev.megaclient.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** What a download does when a file with the same name is already in the destination folder. */
@Serializable
enum class ExistingFileAction(val label: String, val description: String) {
    SKIP(
        "Skip files already downloaded",
        "A file with the same name and size is left alone and not downloaded again. " +
            "If the size differs, the new file is saved as a numbered copy.",
    ),
    REPLACE(
        "Replace them",
        "The local file is overwritten, unless it's already identical.",
    ),
    KEEP_BOTH(
        "Keep both",
        "The download is always saved, as a numbered copy such as \"photo (1).jpg\".",
    ),
}

/** App preferences, stored in SharedPreferences and exposed as flows for the UI. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _existingFiles = MutableStateFlow(
        prefs.getString(KEY_EXISTING_FILES, null)
            ?.let { runCatching { ExistingFileAction.valueOf(it) }.getOrNull() }
            ?: ExistingFileAction.SKIP,
    )
    val existingFiles: StateFlow<ExistingFileAction> = _existingFiles.asStateFlow()

    fun setExistingFiles(action: ExistingFileAction) {
        prefs.edit().putString(KEY_EXISTING_FILES, action.name).apply()
        _existingFiles.value = action
    }

    private val _downloadFolder = MutableStateFlow(prefs.getString(KEY_DOWNLOAD_FOLDER, null))

    /** The tree URI of the folder downloads go to, picked by the user; null until one is picked. */
    val downloadFolder: StateFlow<String?> = _downloadFolder.asStateFlow()

    fun setDownloadFolder(treeUri: String?) {
        prefs.edit().putString(KEY_DOWNLOAD_FOLDER, treeUri).apply()
        _downloadFolder.value = treeUri
    }

    private val _includePreviews = MutableStateFlow(
        prefs.getBoolean(KEY_INCLUDE_PREVIEWS, BuildConfig.UPDATE_CHANNEL == "preview"),
    )

    /** Whether update checks offer preview builds. Defaults to on when this is a preview build. */
    val includePreviews: StateFlow<Boolean> = _includePreviews.asStateFlow()

    fun setIncludePreviews(include: Boolean) {
        prefs.edit().putBoolean(KEY_INCLUDE_PREVIEWS, include).apply()
        _includePreviews.value = include
    }

    private companion object {
        const val KEY_INCLUDE_PREVIEWS = "update_include_previews"
        const val KEY_EXISTING_FILES = "download_existing_files"
        const val KEY_DOWNLOAD_FOLDER = "download_folder"
    }
}
