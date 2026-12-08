package com.hongguo.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.hongguo.api.service.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the 沉浸暗场 page showing [cardId] needs from the feed preview. */
internal class FeedPreviewUi(
    val cardId: String?,
    val player: ExoPlayer?,
    val detail: DramaDetail?,
    val rendered: Boolean,
    val paused: Boolean,
    val ended: Boolean,
    val holding: Boolean,
    /**
     * Episode 1's progress, read where it is drawn: reading it while building this object would recompose the whole
     * home feed on every tick.
     */
    val progress: () -> Float,
    val toggle: () -> Unit,
    /** Long-press anywhere on the picture: 2× while held; ignored while paused or ended. */
    val hold: (Boolean) -> Unit,
    val positionMs: () -> Long,
)

/**
 * Plays episode 1 of [card] like a short-video feed. One player serves the settled page: a new page swaps its media
 * source, while [enabled] turning false (detail or full player open, page leaving) or the app stopping releases it. A preview never writes
 * local history or account progress; 立即播放 hands its position to the full player.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun rememberFeedPreview(card: DramaCard?, enabled: Boolean, model: HongguoViewModel): FeedPreviewUi {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var started by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) started = true
            if (event == Lifecycle.Event.ON_STOP) started = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val active = enabled && started
    val key = card?.id?.takeIf { active }
    var player by remember(key) { mutableStateOf<ExoPlayer?>(null) }
    var detail by remember(key) { mutableStateOf<DramaDetail?>(null) }
    var rendered by remember(key) { mutableStateOf(false) }
    var paused by remember(key) { mutableStateOf(false) }
    var ended by remember(key) { mutableStateOf(false) }
    var holding by remember(key) { mutableStateOf(false) }
    var progress by remember(key) { mutableFloatStateOf(0f) }

    // One player (and one hardware decoder) for as long as the feed is showing. Swiping only swaps its media source:
    // building and releasing an ExoPlayer per page re-initialized the decoder each time and blocked the main thread
    // in release() while the user was swiping.
    var shared by remember { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(active) {
        val created = if (active) {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(3_000, 15_000, 500, 1_000)
                .setTargetBufferBytes(6 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true).build()
            runCatching { createVideoPlayer(context, loadControl) }.getOrNull()
        } else null
        shared = created
        onDispose {
            shared = null
            created?.release()
        }
    }

    DisposableEffect(key, shared) {
        val owner = shared
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var video: PreparedVideo? = null
        var pinned = false
        var handle: VideoSourceHandle? = null
        var attached = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() { if (attached) rendered = true }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (attached && playbackState == Player.STATE_ENDED) {
                    owner?.setPlaybackSpeed(1f); holding = false; progress = 1f; ended = true; paused = true
                }
            }
            override fun onPlayerError(error: PlaybackException) { if (attached) { rendered = false; player = null } }
        }
        val previewCard = card
        if (key != null && owner != null && previewCard != null) scope.launch {
            // The playback API intermittently rejects a fresh anonymous identity; try this page once more.
            for (attempt in 0..1) try {
                if (attempt > 0) delay(2_000)
                val (loaded, prepared) = model.previewFirstEpisode(previewCard)
                video = prepared
                if (prepared.session == null && prepared.path.isNotBlank()) { Stream.pin(prepared.path); pinned = true }
                val source = videoSourceHandleFor(prepared)
                handle = source
                owner.addListener(listener)
                attached = true
                owner.setPlaybackSpeed(1f)
                owner.setMediaSource(source.mediaSource)
                owner.prepare()
                owner.playWhenReady = true
                detail = loaded
                player = owner
                break
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Drop whatever this attempt allocated; if no attempt is left the poster stays and 立即播放 still works.
                if (attached) { owner.removeListener(listener); attached = false; runCatching { owner.stop(); owner.clearMediaItems() } }
                runCatching { handle?.cancelActiveReads() }
                handle = null
                releaseSessionAsync(video?.session)
                if (pinned) video?.let { Stream.unpin(it.path) }
                video = null; pinned = false
            }
        }
        onDispose {
            scope.cancel()
            // Wake this source's blocked reader before the player waits for its playback thread.
            runCatching { handle?.cancelActiveReads() }
            if (attached && owner != null) {
                attached = false
                owner.removeListener(listener)
                runCatching { owner.stop(); owner.clearMediaItems(); owner.setPlaybackSpeed(1f) }
            }
            releaseSessionAsync(video?.session)
            if (pinned) video?.let { Stream.unpin(it.path) }
        }
    }

    val current = player
    LaunchedEffect(current, ended, paused) {
        if (ended) {
            progress = 1f
            return@LaunchedEffect
        }
        // Paused, the bar cannot move; the effect restarts when playback resumes.
        while (current != null && !ended && !paused) {
            val duration = current.duration
            val pos = current.currentPosition
            if (duration > 0L && pos >= 0L) {
                progress = (pos.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            }
            delay(500L)
        }
    }
    return FeedPreviewUi(
        cardId = key, player = current, detail = detail, rendered = rendered, paused = paused, ended = ended, holding = holding,
        progress = { progress },
        toggle = {
            if (holding) { current?.setPlaybackSpeed(1f); holding = false }
            if (current != null && !ended) {
                if (current.playWhenReady) current.pause() else current.play()
                paused = !current.playWhenReady
            }
        },
        hold = { wanted ->
            if (current != null) {
                if (wanted && current.isPlaying && !ended && !holding) { current.setPlaybackSpeed(2f); holding = true }
                else if (!wanted && holding) { current.setPlaybackSpeed(1f); holding = false }
            }
        },
        positionMs = { current?.currentPosition?.coerceAtLeast(0) ?: 0 },
    )
}
