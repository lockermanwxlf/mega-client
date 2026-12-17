package dev.megaclient.ui.viewer

import android.app.Application
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import dev.megaclient.AppGraph
import dev.megaclient.privatefiles.PrivateDataSource
import dev.megaclient.sdk.FileKind
import dev.megaclient.sdk.MegaStreamDataSource
import dev.megaclient.ui.privatefiles.privatePlaylist
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nz.mega.sdk.MegaApiJava
import nz.mega.sdk.MegaSearchFilter
import nz.mega.sdk.MegaSearchPage

/**
 * Lists handed to the viewer by the screen it was opened from, by id, since a route can't carry
 * them. Only the last few are kept; a viewer restored after the app was killed falls back to the
 * folder.
 */
class ViewerLists {
    private val lists = object : LinkedHashMap<String, List<dev.megaclient.sdk.NodeRow>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<dev.megaclient.sdk.NodeRow>>?) = size > KEEP
    }
    /** Ids are random, so a viewer restored after the app was killed can't pick up another's list. */
    @Synchronized
    fun put(list: List<dev.megaclient.sdk.NodeRow>): String = java.util.UUID.randomUUID().toString().also { lists[it] = list }

    @Synchronized
    fun get(id: String): List<dev.megaclient.sdk.NodeRow>? = lists[id]

    private companion object {
        const val KEEP = 8
    }
}

/** A photo or video in the viewer. [key] tells pages apart (private copies have no node of their own). */
data class ViewerItem(val handle: Long, val name: String, val kind: FileKind, val privateId: String? = null) {
    val key: String get() = privateId ?: handle.toString()
}

/** The video page's player, as the controls draw it. */
data class VideoState(
    /** The [ViewerItem.key] of the video loaded. */
    val key: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val durationMs: Long = 0,
    val size: VideoSize = VideoSize.UNKNOWN,
    val loop: Boolean = false,
    /** Set once the current video has drawn a frame: until then its page shows the still. */
    val firstFrame: Boolean = false,
    val error: String? = null,
)

/**
 * The media viewer's playlist (the folder's photos and videos, in the order the folder is shown
 * in) and the one player its video pages share: the page the pager settles on gets it through
 * [show]. Kept in a view model so playback carries on when the screen folds, unfolds or rotates.
 */
@OptIn(UnstableApi::class)
class ViewerViewModel(
    private val app: Application,
    private val graph: AppGraph,
    val handle: Long,
    /** What was tapped, so it shows the right page before its folder has loaded. */
    private val startKind: FileKind,
    /** Set to view a private copy, swiping through that private folder. Works offline. */
    val privateId: String?,
    /** A list handed over in [ViewerLists]: swipe through it instead of the folder. */
    private val listId: String?,
) : ViewModel() {

    private val _items = MutableStateFlow(startItems())
    val items: StateFlow<List<ViewerItem>> = _items.asStateFlow()

    private val _video = MutableStateFlow(VideoState())
    val video: StateFlow<VideoState> = _video.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    /** The video loaded in the player, or null. */
    private var loaded: ViewerItem? = null

    /** The presentation time of the frame on screen, for stepping a frame at a time. Set on the playback thread. */
    @Volatile private var frameUs = C.TIME_UNSET

    /**
     * The frame the last step went to. Steps go on from it, not from the frame reported drawn, which
     * can lag a step behind (a tap quicker than the seek, the last frame of a video). Cleared by
     * anything else that moves the video.
     */
    private var stepping = C.TIME_UNSET

    private val frameListener = VideoFrameMetadataListener { presentationTimeUs, _, _, _ -> frameUs = presentationTimeUs }

    private var _player: ExoPlayer? = null

    /** Made on the first video, so a folder of photos never starts a player. */
    val player: ExoPlayer
        get() = _player ?: ExoPlayer.Builder(app)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(graph.videoCache.dataSourceFactory(app, graph.sdk, graph.privateFiles, graph::downloadedCopy)),
            )
            .setSeekBackIncrementMs(SEEK_BACK_MS)
            .setSeekForwardIncrementMs(SEEK_FORWARD_MS)
            .build()
            .apply {
                // The loop button's state carries over from the last video played.
                repeatMode = if (graph.settings.loopVideo.value) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                volume = if (_muted.value) 0f else 1f
                setVideoFrameMetadataListener(frameListener)
                addListener(listener)
            }
            .also { _player = it }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            _video.value = _video.value.copy(
                // Set to play, even while it waits for data: only a pause changes the buttons.
                playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                ended = player.playbackState == Player.STATE_ENDED,
                durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0,
                size = player.videoSize,
                loop = player.repeatMode == Player.REPEAT_MODE_ONE,
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) stepping = C.TIME_UNSET
        }

        override fun onRenderedFirstFrame() {
            _video.value = _video.value.copy(firstFrame = true)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            graph.settings.setLoopVideo(repeatMode == Player.REPEAT_MODE_ONE)
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback failed", error)
            val cause = generateSequence(error.cause) { it.cause }.lastOrNull()?.message
            _video.value = _video.value.copy(
                error = "Can't play this file (${error.errorCodeName})" + (cause?.let { "\n$it" } ?: ""),
            )
        }
    }

    init {
        if (privateId == null && _items.value.size <= 1) viewModelScope.launch { loadDriveSiblings() }
    }

    private fun startItems(): List<ViewerItem> {
        val entry = privateId?.let(graph.privateFiles::byId)
        if (entry != null) {
            return privatePlaylist(graph, entry, VISUAL)
                .map { ViewerItem(it.handle, it.name, FileKind.of(it.name), it.id) }
                .ifEmpty { listOf(ViewerItem(entry.handle, entry.name, FileKind.of(entry.name), entry.id)) }
        }
        val shown = listId?.let(graph.viewerLists::get)
            ?.map { ViewerItem(it.handle, it.name, it.kind) }
            ?.filter { it.kind in VISUAL }
        if (shown != null && shown.any { it.handle == handle }) return shown
        return listOf(ViewerItem(handle, "", startKind))
    }

    /** The photos and videos in the node's folder, in the drive's sort order: the order the folder is listed in. */
    private suspend fun loadDriveSiblings() {
        graph.session.awaitReady()
        val order = graph.settings.sortOrder.value.sdkOrder
        val (self, siblings) = graph.sdk.read {
            val node = getNodeByHandle(handle) ?: return@read null to emptyList()
            val self = ViewerItem(handle, node.name ?: "", FileKind.of(node.name ?: ""))
            val parent = getParentNode(node) ?: return@read self to emptyList()
            val filter = MegaSearchFilter.createInstance().apply {
                byLocationHandle(parent.handle)
                byCategory(MegaApiJava.FILE_TYPE_ALL_VISUAL_MEDIA)
            }
            self to getChildren(filter, order, null, MegaSearchPage.createInstance(0, MAX_ITEMS))
                .map { ViewerItem(it.handle, it.name ?: "", FileKind.of(it.name ?: "")) }
                .filter { it.kind in VISUAL }
        }
        _items.value = when {
            siblings.any { it.handle == handle } -> siblings
            self != null -> listOf(self)
            else -> _items.value
        }
    }

    /** The pager has settled on [item]: plays it if it's a video, and stops any other. */
    fun show(item: ViewerItem?) {
        if (item?.kind != FileKind.VIDEO) {
            loaded = null
            _player?.run {
                stop()
                clearMediaItems()
            }
            return
        }
        if (loaded?.key == item.key) return
        loaded = item
        frameUs = C.TIME_UNSET
        stepping = C.TIME_UNSET
        _video.value = VideoState(key = item.key, loop = graph.settings.loopVideo.value)
        val uri = item.privateId?.let(PrivateDataSource::uriFor) ?: MegaStreamDataSource.uriFor(item.handle)
        player.setMediaItem(MediaItem.Builder().setUri(uri).setMediaId(item.key).build())
        player.prepare()
        player.play()
    }

    fun togglePlay() {
        val player = _player ?: return
        when {
            player.playbackState == Player.STATE_ENDED -> {
                player.seekTo(0)
                player.play()
            }
            player.playWhenReady -> player.pause()
            else -> player.play()
        }
    }

    fun pause() {
        _player?.pause()
    }

    /** Back [SEEK_BACK_MS] while playing; back one frame while paused or at the end, as the buttons show. */
    fun back() {
        val player = _player ?: return
        if (_video.value.playing) player.seekBack() else stepFrame(forward = false)
    }

    /** Forward [SEEK_FORWARD_MS] while playing; forward one frame while paused or at the end. */
    fun forward() {
        val player = _player ?: return
        if (_video.value.playing) player.seekForward() else stepFrame(forward = true)
    }

    /**
     * Seeks are exact, and an exact seek shows the first frame at or after the time asked for. So
     * half a frame past the frame on screen is the next one, and a frame and a half before it is
     * the one before. The first step counts from the last frame drawn while playing.
     */
    private fun stepFrame(forward: Boolean) {
        val player = _player ?: return
        // At the end the player is still set to play: stepping leaves it paused on the frame.
        player.pause()
        player.setSeekParameters(SeekParameters.EXACT)
        val rate = player.videoFormat?.frameRate?.takeIf { it > 0f } ?: DEFAULT_FRAME_RATE
        val frame = (1_000_000 / rate).toLong()
        val now = stepping.takeIf { it != C.TIME_UNSET }
            ?: frameUs.takeIf { it != C.TIME_UNSET }
            ?: (player.currentPosition * 1000)
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        // The last frame has nothing after it, and the first nothing before it.
        if (forward && now + frame >= duration * 1000) return
        if (!forward && now < frame) return
        val target = if (forward) now + frame / 2 else now - frame * 3 / 2
        stepping = if (forward) now + frame else now - frame
        player.seekTo((target / 1000).coerceIn(0, duration))
    }

    /** While the seek bar is dragged, seeks land on the nearest key frame, so they keep up. */
    fun scrub(positionMs: Long) {
        val player = _player ?: return
        stepping = C.TIME_UNSET
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        player.seekTo(positionMs)
    }

    fun scrubDone(positionMs: Long) {
        val player = _player ?: return
        stepping = C.TIME_UNSET
        player.setSeekParameters(SeekParameters.EXACT)
        player.seekTo(positionMs)
    }

    fun toggleMute() {
        _muted.value = !_muted.value
        _player?.volume = if (_muted.value) 0f else 1f
    }

    fun toggleLoop() {
        val player = _player ?: return
        player.repeatMode = if (player.repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
    }

    /** After an error, tries the video again from where it stopped. */
    fun retry() {
        _video.value = _video.value.copy(error = null)
        _player?.run {
            prepare()
            play()
        }
    }

    override fun onCleared() {
        _player?.release()
    }

    companion object {
        private const val TAG = "Viewer"
        private val VISUAL = setOf(FileKind.IMAGE, FileKind.VIDEO)
        private const val MAX_ITEMS = 5000L
        private const val DEFAULT_FRAME_RATE = 30f
        const val SEEK_BACK_MS = 5_000L
        const val SEEK_FORWARD_MS = 15_000L
    }
}
