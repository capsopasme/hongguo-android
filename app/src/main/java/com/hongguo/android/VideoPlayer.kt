package com.hongguo.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguo.api.service.Stream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay

/** Keep the selected track when the device's first advertised decoder fails to initialize. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createVideoPlayer(context: Context, loadControl: DefaultLoadControl): ExoPlayer {
    val app = context.applicationContext
    val renderers = DefaultRenderersFactory(app).setEnableDecoderFallback(true)
    return ExoPlayer.Builder(app, renderers).setLoadControl(loadControl).build()
}

/**
 * Playback position, kept apart from [VideoPlaybackUi]: the progress loop updates it several times a second, and
 * only the composables that show it (seek bar, time) read it, so the rest of the player page does not recompose
 * while an episode plays.
 */
@Stable
internal class PlaybackProgress(positionMs: Long = 0L) {
    var positionMs by mutableLongStateOf(positionMs)
    var bufferedPositionMs by mutableLongStateOf(0L)
}

internal data class VideoPlaybackUi(
    val player: ExoPlayer? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val ended: Boolean = false,
    val durationMs: Long = 0,
    /** Same instance for the life of one playback owner; read its fields only where the position is shown. */
    val progress: PlaybackProgress = PlaybackProgress(),
    val playWhenReady: Boolean = true,
    /** Pauses for a gesture (a page swipe) without touching the user's play/pause intent, status or forced saves. */
    val holdForGesture: (Boolean) -> Unit = {},
    /** Displayed picture size (pixel aspect applied); 0 until the first video format is known. */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
)

/** How often a playing episode's position is saved without a pause, seek or episode change. */
internal const val PeriodicProgressSaveMillis = 30_000L

internal fun hasBufferForNextEpisode(bufferedAheadMs: Long, remainingMs: Long): Boolean =
    bufferedAheadMs >= 5_000 || (remainingMs > 0 && bufferedAheadMs >= remainingMs)

private class ActiveMediaSlot(
    val video: PreparedVideo,
    val handle: VideoSourceHandle,
    val pinnedPath: String?,
)

private class PlaybackSlots {
    var current: ActiveMediaSlot? = null
    var queued: ActiveMediaSlot? = null
    var currentDurationMs: Long = 0L
    var gestureHold: Boolean = false
    val frameArmed = AtomicBoolean(false)
    val frameTargetRequestId = AtomicLong(-1L)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun acquireMediaSlot(video: PreparedVideo): ActiveMediaSlot? {
    val session = video.session
    var pinnedPath: String? = null
    if (session != null) {
        if (!session.retain()) return null
    } else if (video.path.isNotBlank()) {
        Stream.pin(video.path)
        pinnedPath = video.path
    }
    return try {
        ActiveMediaSlot(video, videoSourceHandleFor(video), pinnedPath)
    } catch (error: Throwable) {
        if (session != null) releaseSessionAsync(session)
        if (pinnedPath != null) Stream.unpin(pinnedPath)
        throw error
    }
}

private fun releaseMediaSlot(slot: ActiveMediaSlot?) {
    if (slot == null) return
    runCatching { slot.handle.cancelActiveReads() }
    slot.video.session?.let { releaseSessionAsync(it) }
    slot.pinnedPath?.let { Stream.unpin(it) }
}

/** Snapshot of one player, shared by its listener and the progress loop. Also refreshes [progress]. */
private fun videoSnapshot(active: ExoPlayer, playWhenReady: Boolean, holdForGesture: (Boolean) -> Unit,
                          progress: PlaybackProgress): VideoPlaybackUi {
    val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
    val size = active.videoSize
    progress.positionMs = active.currentPosition.coerceAtLeast(0)
    progress.bufferedPositionMs = active.bufferedPosition.coerceAtLeast(0)
    return VideoPlaybackUi(player = active, isPlaying = active.isPlaying,
        isBuffering = active.playbackState == Player.STATE_BUFFERING, ended = active.playbackState == Player.STATE_ENDED,
        durationMs = duration, progress = progress, playWhenReady = playWhenReady, holdForGesture = holdForGesture,
        videoWidth = (size.width * size.pixelWidthHeightRatio).toInt().coerceAtLeast(0),
        videoHeight = size.height.coerceAtLeast(0))
}

/**
 * One persistent player owner for the active drama. Sequential next episodes are appended to its playlist so
 * Media3 transitions gaplessly on the same decoder and surface without black frames or placeholder slides.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun rememberVideoPlayback(
    video: PreparedVideo?,
    initialPositionMs: Long,
    model: HongguoViewModel,
    enabled: Boolean = true,
    playbackSpeed: Float = 1f,
    initialPlayWhenReady: Boolean = true,
    queuedNextVideo: PreparedVideo? = null,
    autoPlayNext: Boolean = true,
): VideoPlaybackUi {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    val progress = remember { PlaybackProgress(initialPositionMs.coerceAtLeast(0)) }
    var ui by remember { mutableStateOf(VideoPlaybackUi(progress = progress)) }
    var savedRequestId by remember { mutableStateOf<Long?>(null) }
    var lastPosition by remember { mutableStateOf(initialPositionMs.coerceAtLeast(0)) }
    var wantedPlaying by rememberSaveable(video?.requestId) { mutableStateOf(initialPlayWhenReady) }
    val latestWantedPlaying = rememberUpdatedState(wantedPlaying)
    val updateWantedPlaying = rememberUpdatedState<(Boolean) -> Unit> { wantedPlaying = it }
    val latestSpeed = rememberUpdatedState(playbackSpeed)
    val latestEnabled = rememberUpdatedState(enabled)
    val slots = remember { PlaybackSlots() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val holdForGesture: (Boolean) -> Unit = remember { { hold ->
        val active = player
        if (active != null && slots.current != null) {
            if (hold) {
                if (!slots.gestureHold && active.playWhenReady && active.playbackState != Player.STATE_ENDED) {
                    slots.gestureHold = true
                    active.pause()
                }
            } else if (slots.gestureHold) {
                active.play()
                slots.gestureHold = false
            }
        } else slots.gestureHold = false
    } }

    fun isCurrent(active: ExoPlayer): Boolean =
        latestEnabled.value && player === active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun updateSnapshot(active: ExoPlayer) {
        if (!isCurrent(active)) return
        if (slots.current == null) {
            progress.positionMs = 0L
            progress.bufferedPositionMs = 0L
            ui = VideoPlaybackUi(player = active, progress = progress, playWhenReady = latestWantedPlaying.value,
                holdForGesture = holdForGesture)
            return
        }
        val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        if (duration > 0) slots.currentDurationMs = duration
        ui = videoSnapshot(active, active.playWhenReady || slots.gestureHold, holdForGesture, progress)
    }

    fun armFirstFrame(active: ExoPlayer, requestId: Long) {
        slots.frameArmed.set(false)
        slots.frameTargetRequestId.set(requestId)
        active.createMessage { _, _ ->
            if (slots.frameTargetRequestId.get() == requestId) {
                slots.frameArmed.set(true)
            }
        }.setLooper(active.playbackLooper).send()
    }

    fun saveCurrentSlotPosition(active: ExoPlayer) {
        val current = slots.current ?: return
        val ended = active.playbackState == Player.STATE_ENDED
        val pos = if (ended) 0 else active.currentPosition.coerceAtLeast(0)
        val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: slots.currentDurationMs
        model.savePosition(current.video.episodeId, pos, current.video.requestId, duration, force = true, completed = ended)
    }

    fun syncQueuedSlot(active: ExoPlayer, nextVideo: PreparedVideo?, allowAutoNext: Boolean) {
        val current = slots.current
        val desired = nextVideo?.takeIf { allowAutoNext && current != null && it.requestId != current.video.requestId }
        val existing = slots.queued
        if (desired == null) {
            if (existing != null) {
                if (active.mediaItemCount > 1) active.removeMediaItem(1)
                slots.queued = null
                releaseMediaSlot(existing)
            }
            return
        }
        if (existing?.video?.requestId == desired.requestId) return
        if (existing != null) {
            if (active.mediaItemCount > 1) active.removeMediaItem(1)
            slots.queued = null
            releaseMediaSlot(existing)
        }
        val acquired = runCatching { acquireMediaSlot(desired) }.getOrNull() ?: return
        slots.queued = acquired
        active.addMediaSource(acquired.handle.mediaSource)
    }

    DisposableEffect(lifecycle, enabled) {
        var frameListener: VideoFrameMetadataListener? = null

        fun releasePlayer() {
            val active = player
            player = null // Invalidate callbacks before cancellation/release, including queued callbacks.
            slots.frameArmed.set(false)
            slots.frameTargetRequestId.set(-1L)
            val oldCurrent = slots.current
            val oldQueued = slots.queued
            slots.current = null
            slots.queued = null
            if (active != null && oldCurrent != null) {
                val playIntent = active.playWhenReady || slots.gestureHold
                updateWantedPlaying.value(playIntent)
                slots.gestureHold = false
                val ended = active.playbackState == Player.STATE_ENDED
                savedRequestId = oldCurrent.video.requestId
                lastPosition = if (ended) 0 else active.currentPosition.coerceAtLeast(0)
                val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: slots.currentDurationMs
                model.savePosition(oldCurrent.video.episodeId, lastPosition, oldCurrent.video.requestId, duration,
                    force = true, completed = ended)
            } else {
                slots.gestureHold = false
            }
            slots.currentDurationMs = 0L
            // Wake blocked readers before ExoPlayer waits for its playback thread.
            runCatching { oldCurrent?.handle?.cancelActiveReads() }
            runCatching { oldQueued?.handle?.cancelActiveReads() }
            if (active != null) {
                frameListener?.let { runCatching { active.clearVideoFrameMetadataListener(it) } }
                frameListener = null
                active.pause()
                active.release()
                progress.positionMs = lastPosition
                ui = ui.copy(player = null, isPlaying = false, isBuffering = false)
            }
            releaseMediaSlot(oldCurrent)
            releaseMediaSlot(oldQueued)
        }

        fun createPlayer() {
            if (!enabled || player != null) return
            var created: ExoPlayer? = null
            try {
                // Short-drama episodes run 1–3 minutes. A 20 s ceiling split one episode into many small downloads,
                // each waking the radio and holding it through its idle tail; buffering up to 2 minutes (or 32 MB)
                // fetches most episodes in one or two bursts so the radio can sleep in between.
                val loadControl = DefaultLoadControl.Builder()
                    .setBufferDurationsMs(30_000, 120_000, 500, 1_000)
                    .setTargetBufferBytes(32 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(true).build()
                val active = createVideoPlayer(context, loadControl)
                created = active
                active.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(3_000_000L))
                val listener = VideoFrameMetadataListener { _, _, _, _ ->
                    if (slots.frameArmed.compareAndSet(true, false)) {
                        val targetRequestId = slots.frameTargetRequestId.get()
                        mainHandler.post {
                            if (!isCurrent(active)) return@post
                            val slot = slots.current ?: return@post
                            if (slot.video.requestId == targetRequestId) {
                                model.onFirstFrame(slot.video.episodeId, slot.video.requestId)
                            }
                        }
                    }
                }
                frameListener = listener
                active.setVideoFrameMetadataListener(listener)
                active.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (!isCurrent(active)) return
                        val mediaId = mediaItem?.mediaId ?: return
                        val queued = slots.queued
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                            queued != null && mediaId == queued.video.requestId.toString()) {
                            val oldSlot = slots.current
                            val oldDuration = slots.currentDurationMs
                            slots.current = queued
                            slots.queued = null
                            slots.currentDurationMs = 0L
                            savedRequestId = queued.video.requestId
                            lastPosition = 0L
                            if (active.currentMediaItemIndex > 0) active.removeMediaItem(0)
                            releaseMediaSlot(oldSlot)
                            if (oldSlot != null) {
                                model.onSeamlessNextEpisode(
                                    oldEpisodeId = oldSlot.video.episodeId,
                                    oldRequestId = oldSlot.video.requestId,
                                    oldDurationMs = oldDuration,
                                    nextEpisodeId = queued.video.episodeId,
                                    nextRequestId = queued.video.requestId,
                                )
                            }
                            updateSnapshot(active)
                        }
                    }

                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                        // Publish seeks immediately so releasing the thumb never restores an old snapshot.
                        if (isCurrent(active)) updateSnapshot(active)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!isCurrent(active)) return
                        val slot = slots.current ?: return
                        val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
                        if (duration > 0) slots.currentDurationMs = duration
                        updateSnapshot(active)
                        when (playbackState) {
                            Player.STATE_BUFFERING -> model.onPlaybackStatus(slot.video.episodeId, slot.video.requestId, "正在缓冲")
                            Player.STATE_READY -> model.onPlaybackStatus(slot.video.episodeId, slot.video.requestId, if (active.isPlaying) "正在播放" else "已暂停")
                            Player.STATE_ENDED -> model.onPlaybackEnded(slot.video.episodeId, slot.video.requestId,
                                if (duration > 0) duration else slots.currentDurationMs)
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!isCurrent(active)) return
                        val slot = slots.current ?: return
                        updateSnapshot(active)
                        if (slots.gestureHold) return
                        if (!isPlaying && active.playbackState != Player.STATE_ENDED)
                            model.savePosition(slot.video.episodeId, active.currentPosition, slot.video.requestId,
                                active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: slots.currentDurationMs, force = true)
                        if (active.playbackState == Player.STATE_READY) model.onPlaybackStatus(slot.video.episodeId, slot.video.requestId,
                            if (isPlaying) "正在播放" else "已暂停")
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (!isCurrent(active)) return
                        val slot = slots.current ?: return
                        if (slots.gestureHold) { updateSnapshot(active); return }
                        updateWantedPlaying.value(playWhenReady)
                        updateSnapshot(active)
                        model.onPlaybackStatus(slot.video.episodeId, slot.video.requestId,
                            if (!playWhenReady) "已暂停" else if (active.playbackState == Player.STATE_READY) "正在播放" else "正在缓冲")
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!isCurrent(active)) return
                        val current = slots.current ?: return
                        val queued = slots.queued
                        // Isolate background preload failures on item 1 so the playing episode never aborts early.
                        if (queued != null && active.currentMediaItemIndex == 0 &&
                            active.currentMediaItem?.mediaId == current.video.requestId.toString() &&
                            queued.handle.failed && !current.handle.failed) {
                            val resumeAt = active.currentPosition.coerceAtLeast(0)
                            val keepPlaying = active.playWhenReady
                            if (active.mediaItemCount > 1) active.removeMediaItem(1)
                            slots.queued = null
                            releaseMediaSlot(queued)
                            model.onQueuedNextFailed(queued.video.requestId)
                            active.seekTo(0, resumeAt)
                            active.prepare()
                            active.playWhenReady = keepPlaying
                            updateSnapshot(active)
                            return
                        }
                        updateSnapshot(active)
                        model.onPlaybackError(current.video.episodeId, current.video.requestId, error.errorCode in 4000..4999)
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (isCurrent(active)) updateSnapshot(active)
                    }

                    override fun onRenderedFirstFrame() {
                        if (!isCurrent(active)) return
                        val slot = slots.current ?: return
                        slots.frameArmed.set(false)
                        model.onFirstFrame(slot.video.episodeId, slot.video.requestId)
                    }
                })
                active.setPlaybackSpeed(latestSpeed.value)
                player = active
                updateSnapshot(active)
            } catch (_: Exception) {
                player = null
                frameListener = null
                created?.release()
                ui = ui.copy(player = null, isPlaying = false, isBuffering = false)
                video?.let { model.onPlaybackError(it.episodeId, it.requestId, false) }
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> createPlayer()
                Lifecycle.Event.ON_STOP -> releasePlayer()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) createPlayer()
        onDispose { lifecycle.removeObserver(observer); releasePlayer() }
    }

    // Bind the current and optional queued-next episodes onto the single persistent ExoPlayer.
    LaunchedEffect(player, video?.requestId, queuedNextVideo?.requestId, autoPlayNext) {
        val active = player ?: return@LaunchedEffect
        if (!isCurrent(active)) return@LaunchedEffect
        if (video == null) {
            slots.frameArmed.set(false)
            slots.frameTargetRequestId.set(-1L)
            val oldCurrent = slots.current
            val oldQueued = slots.queued
            if (oldCurrent != null) saveCurrentSlotPosition(active)
            slots.current = null
            slots.queued = null
            slots.currentDurationMs = 0L
            slots.gestureHold = false
            active.stop()
            active.clearMediaItems()
            releaseMediaSlot(oldCurrent)
            releaseMediaSlot(oldQueued)
            updateSnapshot(active)
            return@LaunchedEffect
        }
        val currentSlot = slots.current
        val queuedSlot = slots.queued
        when {
            currentSlot?.video?.requestId == video.requestId -> {
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
            queuedSlot?.video?.requestId == video.requestId -> {
                // Manual swipe or picker chose the already-queued next episode: jump directly inside the playlist.
                if (currentSlot != null) saveCurrentSlotPosition(active)
                val startPosition = if (savedRequestId == video.requestId) lastPosition else initialPositionMs.coerceAtLeast(0)
                savedRequestId = video.requestId
                lastPosition = startPosition
                slots.current = queuedSlot
                slots.queued = null
                slots.currentDurationMs = 0L
                slots.gestureHold = false
                slots.frameArmed.set(false)
                if (active.mediaItemCount > 1) {
                    active.seekTo(1, startPosition)
                    active.removeMediaItem(0)
                } else {
                    active.seekTo(0, startPosition)
                }
                active.setPlaybackSpeed(latestSpeed.value)
                active.playWhenReady = latestWantedPlaying.value
                armFirstFrame(active, video.requestId)
                releaseMediaSlot(currentSlot)
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
            else -> {
                if (currentSlot != null) saveCurrentSlotPosition(active)
                val newSlot = try {
                    acquireMediaSlot(video) ?: return@LaunchedEffect
                } catch (_: Exception) {
                    model.onPlaybackError(video.episodeId, video.requestId, false)
                    return@LaunchedEffect
                }
                val startPosition = if (savedRequestId == video.requestId) lastPosition else initialPositionMs.coerceAtLeast(0)
                savedRequestId = video.requestId
                lastPosition = startPosition
                slots.current = newSlot
                slots.queued = null
                slots.currentDurationMs = 0L
                slots.gestureHold = false
                slots.frameArmed.set(false)
                active.setMediaSource(newSlot.handle.mediaSource, startPosition)
                active.setPlaybackSpeed(latestSpeed.value)
                active.prepare()
                active.playWhenReady = latestWantedPlaying.value
                armFirstFrame(active, video.requestId)
                releaseMediaSlot(currentSlot)
                releaseMediaSlot(queuedSlot)
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
        }
    }

    // Updating speed must preserve the current source, position and pause intent.
    LaunchedEffect(player, playbackSpeed) {
        player?.setPlaybackSpeed(playbackSpeed)
    }

    LaunchedEffect(player, enabled) {
        val active = player ?: return@LaunchedEffect
        // Opening, pausing and leaving already save; the periodic save starts one interval into playback.
        var lastSavedAt = android.os.SystemClock.elapsedRealtime()
        while (enabled && player === active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val currentVideo = slots.current?.video
            if (currentVideo != null) {
                val snapshot = videoSnapshot(active, active.playWhenReady || slots.gestureHold, holdForGesture, progress)
                if (snapshot.durationMs > 0) slots.currentDurationMs = snapshot.durationMs
                // Equal snapshots (position lives in [progress]) leave the page untouched.
                ui = snapshot
                val now = android.os.SystemClock.elapsedRealtime()
                val positionMs = progress.positionMs
                if (snapshot.isPlaying) model.onPlaybackBuffered(currentVideo.episodeId, currentVideo.requestId,
                    progress.bufferedPositionMs - positionMs, snapshot.durationMs - positionMs)
                // Pause, seek, episode change and leaving the player all force a save at once. While playing, a
                // periodic save only guards against the process being killed: each one rewrites the whole library
                // and, when signed in, the encrypted account file with fsync, so it runs every 30 s, not every 2 s.
                if (now - lastSavedAt >= PeriodicProgressSaveMillis && !snapshot.ended) {
                    model.savePosition(currentVideo.episodeId, positionMs, currentVideo.requestId, snapshot.durationMs)
                    lastSavedAt = now
                }
            }
            delay(350)
        }
    }
    return ui
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoSurface(playback: VideoPlaybackUi, modifier: Modifier = Modifier, keepContentOnReset: Boolean = false,
                          /** 拉伸铺满整个区域（RESIZE_MODE_FILL，不裁切）；false 为等比完整显示（RESIZE_MODE_FIT）。 */
                          fill: Boolean = false) {
    val resize = if (fill) AspectRatioFrameLayout.RESIZE_MODE_FILL else AspectRatioFrameLayout.RESIZE_MODE_FIT
    AndroidView(factory = { context ->
        PlayerView(context).apply {
            useController = false
            resizeMode = resize
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setKeepContentOnPlayerReset(keepContentOnReset)
            player = playback.player
        }
    }, update = { view ->
        // Only a real change relayouts the surface frame; the decoder and surface stay attached.
        if (view.resizeMode != resize) view.resizeMode = resize
        view.setKeepContentOnPlayerReset(keepContentOnReset)
        view.player = playback.player
        view.keepScreenOn = playback.isPlaying
    }, onRelease = { it.player = null; it.keepScreenOn = false }, modifier = modifier.testTag("player_view"))
}
