package dev.megaclient.ui.player

import android.app.Application
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.megaclient.AppGraph
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.MegaStreamDataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaCancelToken
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

/**
 * Audio: plays the tapped track straight away, then fills in the rest of the folder's queue. (Videos
 * open in the media viewer with photos.) Every item is
 * a `mega://<handle>` URI read through [MegaStreamDataSource], so nothing is looked up for an item
 * until the player opens it, and queue size never delays playback.
 */
@OptIn(UnstableApi::class)
class PlayerViewModel(
    app: Application,
    private val graph: AppGraph,
    private val handle: Long,
    private val parentHandle: Long,
    /** Set to play from private storage: that file, then the others in its folder. No connection needed. */
    val privateId: String? = null,
) : ViewModel() {

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** The item playing now. Changes as the queue moves on. */
    private val _current = MutableStateFlow(Playing(handle, "", privateId))
    val current: StateFlow<Playing> = _current.asStateFlow()

    private val queueToken = MegaCancelToken.createInstance()

    val player: ExoPlayer = ExoPlayer.Builder(app)
        .setMediaSourceFactory(DefaultMediaSourceFactory(graph.videoCache.dataSourceFactory(app, graph.sdk, graph.privateFiles, graph::downloadedCopy)))
        .build()
        .apply {
            // The loop button's state carries over from the last video played.
            repeatMode = if (graph.settings.loopVideo.value) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            addListener(object : Player.Listener {
                override fun onRepeatModeChanged(repeatMode: Int) {
                    graph.settings.setLoopVideo(repeatMode == Player.REPEAT_MODE_ONE)
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "Playback failed", error)
                    val cause = generateSequence(error.cause) { it.cause }.lastOrNull()?.message
                    _error.value = "Can't play this file (${error.errorCodeName})" + (cause?.let { "\n$it" } ?: "")
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    _error.value = null
                    val id = mediaItem?.mediaId?.toLongOrNull() ?: return
                    _current.value = Playing(
                        id,
                        mediaItem.mediaMetadata.title?.toString() ?: "",
                        mediaItem.localConfiguration?.tag as? String,
                    )
                }
            })
        }

    init {
        if (privateId != null) playPrivate(privateId) else viewModelScope.launch {
            graph.session.awaitReady()
            val name = graph.sdk.read { getNodeByHandle(handle)?.name } ?: ""
            _current.value = Playing(handle, name)
            player.setMediaItem(item(handle, name))
            player.prepare()
            player.play()
            buildQueue(FileKind.of(name))
        }
    }

    private fun playPrivate(id: String) {
        val entry = graph.privateFiles.byId(id) ?: run {
            _error.value = "This file is no longer in private storage"
            return
        }
        val queue = dev.megaclient.ui.privatefiles.privatePlaylist(graph, entry, setOf(FileKind.AUDIO))
            .ifEmpty { listOf(entry) }
        val items = queue.map {
            MediaItem.Builder()
                .setUri(dev.megaclient.privatefiles.PrivateDataSource.uriFor(it.id))
                .setMediaId(it.handle.toString())
                .setTag(it.id)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(it.name).build())
                .build()
        }
        _current.value = Playing(entry.handle, entry.name, entry.id)
        player.setMediaItems(items, queue.indexOfFirst { it.id == id }.coerceAtLeast(0), 0)
        player.prepare()
        player.play()
    }

    /** After an error, tries the current item again from where it stopped. */
    fun retry() {
        _error.value = null
        player.prepare()
        player.play()
    }

    private suspend fun buildQueue(kind: FileKind) {
        val category = when (kind) {
            FileKind.VIDEO -> MegaApiJava.FILE_TYPE_VIDEO
            else -> MegaApiJava.FILE_TYPE_AUDIO
        }
        val siblings = runCatching {
            graph.sdk.read {
                val filter = MegaSearchFilter.createInstance().apply {
                    byLocationHandle(parentHandle)
                    byCategory(category)
                }
                getChildren(filter, graph.settings.sortOrder.value.sdkOrder, queueToken, MegaSearchPage.createInstance(0, MAX_QUEUE))
                    .map { it.handle to (it.name ?: "") }
            }
        }.getOrNull() ?: return

        val index = siblings.indexOfFirst { it.first == handle }
        if (index < 0) return
        val before = siblings.take(index).map { (h, n) -> item(h, n) }
        val after = siblings.drop(index + 1).map { (h, n) -> item(h, n) }
        if (before.isNotEmpty()) player.addMediaItems(0, before)
        if (after.isNotEmpty()) player.addMediaItems(after)
    }

    private fun item(handle: Long, name: String) = MediaItem.Builder()
        .setUri(MegaStreamDataSource.uriFor(handle))
        .setMediaId(handle.toString())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
        .build()

    override fun onCleared() {
        queueToken.cancel()
        player.release()
    }

    private companion object {
        const val TAG = "Player"
        const val MAX_QUEUE = 500L
    }
}

/** What the player is playing: a node, and its private copy's id when played from private storage. */
data class Playing(val handle: Long, val name: String, val privateId: String? = null)
