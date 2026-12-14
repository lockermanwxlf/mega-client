package dev.megaclient.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.util.Log
import dev.megaclient.BuildConfig
import dev.megaclient.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A published build the installed app could update to. */
data class AppRelease(
    val versionCode: Int,
    val versionName: String,
    val preview: Boolean,
    val notes: String,
    val pageUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val apkSha256: String,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val progress: Float) : UpdateState

    /** Android needs the user to allow this app to install apps, once, in system settings. */
    data class NeedsPermission(val release: AppRelease) : UpdateState
    data class Installing(val release: AppRelease) : UpdateState
    data class Failed(val message: String, val release: AppRelease?) : UpdateState
}

/**
 * Checks the project's GitHub releases for a newer build and installs it.
 *
 * Every release carries an update.json (written by scripts/update-manifest.py in CI) with its
 * version code and each APK's checksum. Stable releases are always considered, preview builds
 * (the rolling "dev" pre-release) only if [Settings.includePreviews] is on. A release is newer if
 * its version code is higher: Android refuses to install a lower one.
 *
 * The APK for this device's CPU is downloaded, verified against update.json, and installed with
 * [PackageInstaller]. On Android 12+ the app updates itself without a confirmation screen once
 * the user has allowed it to install apps; on older versions Android asks to confirm.
 */
class Updater(
    private val context: Context,
    private val settings: Settings,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var job: Job? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val downloads = File(context.cacheDir, "updates")

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    fun check() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            _state.value = UpdateState.Checking
            _state.value = try {
                val newest = findNewest()
                if (newest != null && newest.versionCode > BuildConfig.VERSION_CODE) {
                    UpdateState.Available(newest)
                } else {
                    UpdateState.UpToDate
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed", e)
                UpdateState.Failed("Couldn't check for updates: ${e.message ?: e.javaClass.simpleName}", null)
            }
        }
    }

    /** Downloads, verifies and installs [release]. */
    fun install(release: AppRelease) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            try {
                val apk = download(release)
                if (!context.packageManager.canRequestPackageInstalls()) {
                    _state.value = UpdateState.NeedsPermission(release)
                    return@launch
                }
                _state.value = UpdateState.Installing(release)
                commit(apk)
            } catch (e: Exception) {
                Log.w(TAG, "Update failed", e)
                _state.value = UpdateState.Failed("Update failed: ${e.message ?: e.javaClass.simpleName}", release)
            }
        }
    }

    /** The system settings screen where the user allows this app to install apps. */
    fun permissionIntent(): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /** Called when the user comes back from [permissionIntent]. */
    fun onPermissionScreenClosed() {
        val waiting = (_state.value as? UpdateState.NeedsPermission)?.release ?: return
        if (context.packageManager.canRequestPackageInstalls()) install(waiting)
    }

    fun dismiss() {
        when (_state.value) {
            is UpdateState.Downloading, is UpdateState.Installing, UpdateState.Checking -> Unit
            else -> _state.value = UpdateState.Idle
        }
    }

    internal fun onInstallFailed(message: String) {
        val release = (_state.value as? UpdateState.Installing)?.release
        _state.value = UpdateState.Failed(message, release)
    }

    // ---- Finding releases -----------------------------------------------------------------

    @Serializable
    private class GitHubRelease(
        val prerelease: Boolean = false,
        val draft: Boolean = false,
        @SerialName("html_url") val htmlUrl: String = "",
        val assets: List<GitHubAsset> = emptyList(),
    )

    @Serializable
    private class GitHubAsset(
        val name: String,
        @SerialName("browser_download_url") val url: String,
    )

    @Serializable
    private class Manifest(
        val versionCode: Int,
        val versionName: String,
        val notes: String = "",
        val apks: Map<String, ApkEntry>,
    )

    @Serializable
    private class ApkEntry(val file: String, val size: Long, val sha256: String)

    private fun findNewest(): AppRelease? {
        val includePreviews = settings.includePreviews.value
        val releases = json.decodeFromString<List<GitHubRelease>>(fetchText("${BuildConfig.UPDATE_FEED}?per_page=30"))
            .filter { !it.draft && (includePreviews || !it.prerelease) }
            .filter { release -> release.assets.any { it.name == MANIFEST } }
        // Releases are listed newest first: the first stable and first preview are enough.
        val candidates = listOfNotNull(releases.firstOrNull { !it.prerelease }, releases.firstOrNull { it.prerelease })
        return candidates.mapNotNull(::toAppRelease).maxByOrNull { it.versionCode }
    }

    private fun toAppRelease(release: GitHubRelease): AppRelease? {
        val manifestUrl = release.assets.first { it.name == MANIFEST }.url
        val manifest = json.decodeFromString<Manifest>(fetchText(manifestUrl))
        // The APK for this device's preferred CPU type, else the universal one.
        val (abi, entry) = (Build.SUPPORTED_ABIS.toList() + "universal")
            .firstNotNullOfOrNull { abi -> manifest.apks[abi]?.let { abi to it } } ?: return null
        val asset = release.assets.firstOrNull { it.name == entry.file } ?: return null
        Log.i(TAG, "Release ${manifest.versionName} (${manifest.versionCode}) offers $abi")
        return AppRelease(
            versionCode = manifest.versionCode,
            versionName = manifest.versionName,
            preview = release.prerelease,
            notes = manifest.notes,
            pageUrl = release.htmlUrl,
            apkName = entry.file,
            apkUrl = asset.url,
            apkSize = entry.size,
            apkSha256 = entry.sha256,
        )
    }

    // ---- Downloading and installing -------------------------------------------------------

    private suspend fun download(release: AppRelease): File {
        downloads.mkdirs()
        val target = File(downloads, release.apkName)
        if (target.isFile && target.length() == release.apkSize && sha256(target) == release.apkSha256) return target
        downloads.listFiles()?.forEach { it.delete() }

        _state.value = UpdateState.Downloading(release, 0f)
        val partial = File(downloads, "${release.apkName}.part")
        val connection = open(release.apkUrl)
        try {
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var lastShown = 0f
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val progress = (done.toFloat() / release.apkSize).coerceIn(0f, 1f)
                        if (progress - lastShown >= 0.01f) {
                            lastShown = progress
                            _state.value = UpdateState.Downloading(release, progress)
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        if (partial.length() != release.apkSize || sha256(partial) != release.apkSha256) {
            partial.delete()
            throw IOException("the download doesn't match the release's checksum")
        }
        if (!partial.renameTo(target)) throw IOException("couldn't save the download")
        return target
    }

    private fun commit(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            // Lets the app update itself without Android's confirmation screen (Android 12+).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val status = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
            // Mutable: the installer adds the result to this intent.
            val pending = PendingIntent.getBroadcast(
                context, sessionId, status, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            // On success Android replaces this process with the new version.
            session.commit(pending.intentSender)
        }
    }

    private fun fetchText(url: String): String {
        val connection = open(url)
        try {
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "mega-client/${BuildConfig.VERSION_NAME} (update check)")
        connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        val code = connection.responseCode
        if (code !in 200..299) {
            connection.disconnect()
            throw IOException(if (code == 403 || code == 429) "GitHub is rate-limiting requests, try again later" else "HTTP $code")
        }
        return connection
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "Updater"
        const val MANIFEST = "update.json"
    }
}
