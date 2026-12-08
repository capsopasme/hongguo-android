package com.hongguo.android

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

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

/**
 * The player page's view of the [PlaybackEngine] the ViewModel owns. While the page is shown and [enabled] it binds
 * [video] (and the queued next episode) and returns the playback state; when the app leaves the foreground the
 * engine either carries on in the background ([backgroundPlayback] and playing) or releases the player, as before.
 */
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
    backgroundPlayback: Boolean = false,
): VideoPlaybackUi {
    val engine = model.playbackEngine
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalActivity.current
    val latestBackground = rememberUpdatedState(backgroundPlayback)
    DisposableEffect(engine, lifecycle, enabled) {
        if (!enabled) return@DisposableEffect onDispose { }
        val token = engine.attach()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    engine.onUiStart()
                    model.onPlayerForeground(true)
                }
                Lifecycle.Event.ON_STOP -> {
                    val recreating = activity?.isChangingConfigurations == true
                    val continues = engine.onUiStop(latestBackground.value, recreating)
                    // A recreated activity is back within a frame: preparation and prefetch carry on untouched.
                    if (!recreating) model.onPlayerForeground(false, continuesInBackground = continues)
                }
                else -> Unit
            }
        }
        // Delivers ON_START at once when the page appears in an already started activity.
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            // A recreated activity (dark mode switch, say) attaches its new page to the same player.
            val keep = activity?.isChangingConfigurations == true || engine.inBackground
            engine.detach(token, keepPlayer = keep)
            if (!keep) model.onPlayerForeground(false)
        }
    }
    val player = engine.player
    // Bind the current and optional queued-next episodes onto the single persistent ExoPlayer.
    LaunchedEffect(player, video?.requestId, queuedNextVideo?.requestId, autoPlayNext, enabled) {
        if (enabled && player != null) engine.bind(video, initialPositionMs, initialPlayWhenReady, queuedNextVideo, autoPlayNext)
    }
    // Updating speed must preserve the current source, position and pause intent.
    LaunchedEffect(player, playbackSpeed) { engine.setSpeed(playbackSpeed) }
    return engine.ui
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
