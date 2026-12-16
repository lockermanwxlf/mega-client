package dev.megaclient.settings

import android.content.Context
import dev.megaclient.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nz.mega.sdk.MegaApiJava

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

/** What folder listings are sorted by. Folders always come before files. */
enum class SortField(val label: String) { NAME("Name"), CREATED("Created"), MODIFIED("Modified") }

data class SortOrder(val by: SortField = SortField.NAME, val descending: Boolean = false) {
    /** The SDK's order constant for this sort. */
    val sdkOrder: Int
        get() = when (by) {
            SortField.NAME -> if (descending) MegaApiJava.ORDER_DEFAULT_DESC else MegaApiJava.ORDER_DEFAULT_ASC
            SortField.CREATED -> if (descending) MegaApiJava.ORDER_CREATION_DESC else MegaApiJava.ORDER_CREATION_ASC
            SortField.MODIFIED -> if (descending) MegaApiJava.ORDER_MODIFICATION_DESC else MegaApiJava.ORDER_MODIFICATION_ASC
        }
}

/** A Recents tab: new files anywhere under [handle]. [name] is the folder's name when it was picked. */
/** How far back a filtered folder download reaches. */
enum class DownloadPeriod(val one: String, val many: String) { WEEK("week", "weeks"), MONTH("month", "months"), YEAR("year", "years") }

/** The folder download dialog's last choices: everything, or the last [amounts] of one [period]. */
@Serializable
data class FolderDownloadChoice(
    val everything: Boolean = true,
    val period: DownloadPeriod = DownloadPeriod.MONTH,
    val amounts: Map<DownloadPeriod, Int> = DownloadPeriod.entries.associateWith { 1 },
)

@Serializable
data class RecentsTab(val handle: Long, val name: String)

/** The kind of connection the device is using, for the photo and preview settings. */
enum class Network(val label: String) { WIFI("Wi-Fi"), MOBILE("Mobile data") }

/**
 * How photos load on one kind of connection. [previews] turns preview fetching off altogether;
 * [previewSpeedLimit] is in bytes per second, 0 for no limit. With [fullQuality] off, the viewer
 * shows the preview and downloads the original only when asked.
 */
data class MediaPolicy(val previews: Boolean, val previewSpeedLimit: Long, val fullQuality: Boolean)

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

    private val _sortOrder = MutableStateFlow(
        SortOrder(
            by = prefs.getString(KEY_SORT_FIELD, null)
                ?.let { runCatching { SortField.valueOf(it) }.getOrNull() } ?: SortField.NAME,
            descending = prefs.getBoolean(KEY_SORT_DESCENDING, false),
        ),
    )

    /** How the drive's folders are sorted; also the order of the video queue and photo swiping. */
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    fun setSortOrder(order: SortOrder) {
        prefs.edit().putString(KEY_SORT_FIELD, order.by.name).putBoolean(KEY_SORT_DESCENDING, order.descending).apply()
        _sortOrder.value = order
    }

    private val _recentsTabs = MutableStateFlow(
        prefs.getString(KEY_RECENTS_TABS, null)
            ?.let { runCatching { Json.decodeFromString<List<RecentsTab>>(it) }.getOrNull() }
            .orEmpty(),
    )

    /** The folder tabs on Home, in the order they were added. */
    val recentsTabs: StateFlow<List<RecentsTab>> = _recentsTabs.asStateFlow()

    fun setRecentsTabs(tabs: List<RecentsTab>) {
        prefs.edit().putString(KEY_RECENTS_TABS, Json.encodeToString(tabs)).apply()
        _recentsTabs.value = tabs
    }

    private val _folderDownload = MutableStateFlow(
        prefs.getString(KEY_FOLDER_DOWNLOAD, null)
            ?.let { runCatching { Json.decodeFromString<FolderDownloadChoice>(it) }.getOrNull() }
            ?: FolderDownloadChoice(),
    )

    /** What the folder download dialog was last set to, so it opens the same way next time. */
    val folderDownload: StateFlow<FolderDownloadChoice> = _folderDownload.asStateFlow()

    fun setFolderDownload(choice: FolderDownloadChoice) {
        prefs.edit().putString(KEY_FOLDER_DOWNLOAD, Json.encodeToString(choice)).apply()
        _folderDownload.value = choice
    }

    private val _downloadToPrivate = MutableStateFlow(prefs.getBoolean(KEY_DOWNLOAD_TO_PRIVATE, false))

    /** Whether Download saves into the app's encrypted private storage instead of a phone folder. */
    val downloadToPrivate: StateFlow<Boolean> = _downloadToPrivate.asStateFlow()

    fun setDownloadToPrivate(private: Boolean) {
        prefs.edit().putBoolean(KEY_DOWNLOAD_TO_PRIVATE, private).apply()
        _downloadToPrivate.value = private
    }

    private val _privateGallery = MutableStateFlow(prefs.getBoolean(KEY_PRIVATE_GALLERY, false))

    /** Whether private files show as a photo gallery (media only, by folder) instead of a list. */
    val privateGallery: StateFlow<Boolean> = _privateGallery.asStateFlow()

    fun setPrivateGallery(gallery: Boolean) {
        prefs.edit().putBoolean(KEY_PRIVATE_GALLERY, gallery).apply()
        _privateGallery.value = gallery
    }

    private val _lockAfter = MutableStateFlow(prefs.getLong(KEY_LOCK_AFTER, 0L))

    /** With the app lock on: how long the app can be out of view before it locks again, in ms. */
    val lockAfter: StateFlow<Long> = _lockAfter.asStateFlow()

    fun setLockAfter(ms: Long) {
        prefs.edit().putLong(KEY_LOCK_AFTER, ms).apply()
        _lockAfter.value = ms
    }

    private val _loopVideo = MutableStateFlow(prefs.getBoolean(KEY_LOOP_VIDEO, false))

    /** Whether the player repeats the current video instead of moving on; kept between videos. */
    val loopVideo: StateFlow<Boolean> = _loopVideo.asStateFlow()

    fun setLoopVideo(loop: Boolean) {
        if (loop == _loopVideo.value) return
        prefs.edit().putBoolean(KEY_LOOP_VIDEO, loop).apply()
        _loopVideo.value = loop
    }

    private val _videoCacheLimit = MutableStateFlow(prefs.getLong(KEY_VIDEO_CACHE_LIMIT, DEFAULT_VIDEO_CACHE))

    /** Most bytes of streamed video and audio kept on the device. */
    val videoCacheLimit: StateFlow<Long> = _videoCacheLimit.asStateFlow()

    fun setVideoCacheLimit(bytes: Long) {
        prefs.edit().putLong(KEY_VIDEO_CACHE_LIMIT, bytes).apply()
        _videoCacheLimit.value = bytes
    }

    private val _photoCacheLimit = MutableStateFlow(prefs.getLong(KEY_PHOTO_CACHE_LIMIT, DEFAULT_PHOTO_CACHE))

    /** Most bytes of full-quality photos kept on the device. */
    val photoCacheLimit: StateFlow<Long> = _photoCacheLimit.asStateFlow()

    fun setPhotoCacheLimit(bytes: Long) {
        prefs.edit().putLong(KEY_PHOTO_CACHE_LIMIT, bytes).apply()
        _photoCacheLimit.value = bytes
    }

    private fun loadPolicy(network: Network, default: MediaPolicy): MediaPolicy {
        val key = network.name.lowercase()
        return MediaPolicy(
            previews = prefs.getBoolean("${key}_previews", default.previews),
            previewSpeedLimit = prefs.getLong("${key}_preview_speed", default.previewSpeedLimit),
            fullQuality = prefs.getBoolean("${key}_full_quality", default.fullQuality),
        )
    }

    private val policies = mapOf(
        Network.WIFI to MutableStateFlow(loadPolicy(Network.WIFI, DEFAULT_WIFI)),
        Network.MOBILE to MutableStateFlow(loadPolicy(Network.MOBILE, DEFAULT_MOBILE)),
    )

    /** How photos and previews load on [network]. */
    fun mediaPolicy(network: Network): StateFlow<MediaPolicy> = policies.getValue(network).asStateFlow()

    fun setMediaPolicy(network: Network, policy: MediaPolicy) {
        val key = network.name.lowercase()
        prefs.edit()
            .putBoolean("${key}_previews", policy.previews)
            .putLong("${key}_preview_speed", policy.previewSpeedLimit)
            .putBoolean("${key}_full_quality", policy.fullQuality)
            .apply()
        policies.getValue(network).value = policy
    }

    private companion object {
        val DEFAULT_WIFI = MediaPolicy(previews = true, previewSpeedLimit = 1_000_000, fullQuality = true)
        val DEFAULT_MOBILE = MediaPolicy(previews = true, previewSpeedLimit = 500_000, fullQuality = true)
        const val GB = 1000L * 1000 * 1000
        const val DEFAULT_VIDEO_CACHE = 2 * GB
        const val DEFAULT_PHOTO_CACHE = 1 * GB
        const val KEY_VIDEO_CACHE_LIMIT = "video_cache_limit"
        const val KEY_PHOTO_CACHE_LIMIT = "photo_cache_limit"
        const val KEY_RECENTS_TABS = "recents_tabs"
        const val KEY_FOLDER_DOWNLOAD = "folder_download"
        const val KEY_LOOP_VIDEO = "loop_video"
        const val KEY_LOCK_AFTER = "lock_after"
        const val KEY_DOWNLOAD_TO_PRIVATE = "download_to_private"
        const val KEY_PRIVATE_GALLERY = "private_gallery"
        const val KEY_SORT_FIELD = "sort_field"
        const val KEY_SORT_DESCENDING = "sort_descending"
        const val KEY_INCLUDE_PREVIEWS = "update_include_previews"
        const val KEY_EXISTING_FILES = "download_existing_files"
        const val KEY_DOWNLOAD_FOLDER = "download_folder"
    }
}
