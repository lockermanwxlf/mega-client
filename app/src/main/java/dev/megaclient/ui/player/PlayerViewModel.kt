package dev.megaclient.ui.player

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.megaclient.AppGraph
import dev.megaclient.sdk.FileKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaCancelToken
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage
import java.io.IOException

/**
 * Plays the tapped item as soon as its own stream link is known, then fills in the rest of the
 * folder's queue with lazy `mega://<handle>` items. Their links are resolved only when the player
 * opens them, so queue size never delays playback.
 */
@OptIn(UnstableApi::class)
class PlayerViewModel(
    app: Application,
    private val graph: AppGraph,
    private val handle: Long,
    private val parentHandle: Long,
) : ViewModel() {

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val queueToken = MegaCancelToken.createInstance()

    private val dataSourceFactory = ResolvingDataSource.Factory(DefaultDataSource.Factory(app)) { spec ->
        if (spec.uri.scheme != LAZY_SCHEME) return@Factory spec
        val target = spec.uri.host?.toLongOrNull() ?: throw IOException("Bad item ${spec.uri}")
        // Runs on the player's loader thread, which may block.
        val link = graph.streaming.linkBlocking(target) ?: throw IOException("Cannot stream $target")
        spec.withUri(Uri.parse(link))
    }

    val player: ExoPlayer = ExoPlayer.Builder(app)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .build()

    init {
        viewModelScope.launch {
            graph.session.awaitReady()
            val name = graph.sdk.read { getNodeByHandle(handle)?.name } ?: ""
            val link = graph.streaming.linkFor(handle)
            if (link == null) {
                _error.value = "Could not start streaming"
                return@launch
            }
            player.setMediaItem(item(handle, name, Uri.parse(link)))
            player.prepare()
            player.play()
            buildQueue(FileKind.of(name))
        }
    }

    private suspend fun buildQueue(kind: FileKind) {
        val category = when (kind) {
            FileKind.AUDIO -> MegaApiJava.FILE_TYPE_AUDIO
            else -> MegaApiJava.FILE_TYPE_VIDEO
        }
        val siblings = runCatching {
            graph.sdk.read {
                val filter = MegaSearchFilter.createInstance().apply {
                    byLocationHandle(parentHandle)
                    byCategory(category)
                }
                getChildren(filter, MegaApiJava.ORDER_DEFAULT_ASC, queueToken, MegaSearchPage.createInstance(0, MAX_QUEUE))
                    .map { it.handle to (it.name ?: "") }
            }
        }.getOrNull() ?: return

        val index = siblings.indexOfFirst { it.first == handle }
        if (index < 0) return
        val before = siblings.take(index).map { (h, n) -> item(h, n, Uri.parse("$LAZY_SCHEME://$h")) }
        val after = siblings.drop(index + 1).map { (h, n) -> item(h, n, Uri.parse("$LAZY_SCHEME://$h")) }
        if (before.isNotEmpty()) player.addMediaItems(0, before)
        if (after.isNotEmpty()) player.addMediaItems(after)
    }

    private fun item(handle: Long, name: String, uri: Uri) = MediaItem.Builder()
        .setUri(uri)
        .setMediaId(handle.toString())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
        .build()

    override fun onCleared() {
        queueToken.cancel()
        player.release()
    }

    private companion object {
        const val LAZY_SCHEME = "mega"
        const val MAX_QUEUE = 500L
    }
}
