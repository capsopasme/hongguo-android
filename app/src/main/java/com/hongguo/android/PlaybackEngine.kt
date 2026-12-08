package com.hongguo.android

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.session.MediaSession
import com.hongguo.api.service.ProgressiveMedia
import com.hongguo.api.service.Stream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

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

/** Choices of 定时关闭, in minutes; 0 is off. */
internal val SleepTimerChoices = listOf(0, 15, 30, 45, 60, 90, 120)

/** The last seconds of a sleep timer fade the sound out instead of cutting it. */
internal const val SleepFadeMillis = 3_000L

/** Paused in the background this long, playback hands back its resources and the notification goes. */
internal const val BackgroundPausedTimeoutMillis = 3 * 60_000L

/** Ended (or failed) in the background with nothing more to play, it stops after this long. */
internal const val BackgroundEndedTimeoutMillis = 15_000L

/** Automatic reconnects after a network failure before the error is shown. */
internal const val PlaybackRecoveryAttempts = 3

/** 1.5 s, 3 s, 6 s: long enough for a cell handover, short enough not to feel stuck. */
internal fun playbackRecoveryDelayMillis(attempt: Int): Long = 1_500L shl (attempt - 1).coerceIn(0, 4)

/**
 * Network and source read failures recover by reloading at the same position; decoder and format errors, and source
 * failures that a reload cannot fix ([terminalSource]: unsupported file, rejected certificate), do not.
 */
internal fun isRecoverablePlaybackError(errorCode: Int, terminalSource: Boolean): Boolean =
    !terminalSource && errorCode in 2000..2999 &&
        errorCode != PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE &&
        errorCode != PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
        errorCode != PlaybackException.ERROR_CODE_IO_NO_PERMISSION

/**
 * The episode player. It belongs to the ViewModel rather than to a composable, so it keeps playing (and moves on to
 * the next episode) while the app is in the background or the screen is off, and survives the activity being
 * recreated (a dark-mode switch, for one). The player page attaches to it, drives which episode is bound while the
 * page is visible and reads [ui]; in the background the engine follows the ViewModel's episode state by itself.
 *
 * Sequential next episodes are appended to its playlist so Media3 moves on gaplessly on the same decoder and surface.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackEngine(
    private val app: Application,
    private val model: HongguoViewModel,
    private val scope: CoroutineScope,
) {
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    /** Same instance for the engine's whole life; only the seek bar and time read its fields. */
    val progress = PlaybackProgress()
    var ui by mutableStateOf(VideoPlaybackUi(progress = progress))
        private set
    /** True while playback goes on with the app out of sight, with a media notification. */
    var inBackground by mutableStateOf(false)
        private set
    /** 定时关闭 in minutes (0: off) and when it ends, on the [SystemClock.elapsedRealtime] clock. */
    var sleepTimerMinutes by mutableIntStateOf(0)
        private set
    var sleepTimerEndsAt by mutableLongStateOf(0L)
        private set

    private val slots = PlaybackSlots()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var frameListener: VideoFrameMetadataListener? = null
    private var session: MediaSession? = null
    private var savedRequestId: Long? = null
    private var lastPosition = 0L
    /** The play/pause intent and the request it belongs to; a new request starts from its own initial intent. */
    private var wantedFor: Long? = null
    private var wantedPlaying = true
    private var speed = 1f
    private var attachToken: Any? = null
    private var uiStarted = false
    private var progressVisible = true
    private var progressJob: Job? = null
    private var followJob: Job? = null
    private var recoveryJob: Job? = null
    private var sleepJob: Job? = null
    private var recoveryAttempts = 0
    private var idleSince = 0L

    val holdForGesture: (Boolean) -> Unit = { hold ->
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
    }

    // ---- attachment and lifecycle ----

    /** The player page is shown. Returns a token for [detach], so a late detach of an older page is ignored. */
    fun attach(): Any {
        val token = Any()
        attachToken = token
        return token
    }

    /**
     * The player page went away. [keepPlayer] is true while the activity is only being recreated; the new page
     * attaches to the same player a moment later.
     */
    fun detach(token: Any, keepPlayer: Boolean) {
        if (attachToken !== token) return
        attachToken = null
        // Playing in the background is not ended by the page going away; the next page picks it up.
        if (keepPlayer || inBackground) return
        uiStarted = false
        setSleepTimer(0)
        releasePlayer()
        forgetPage()
    }

    /** The next page starts clean, as a newly composed player did: no picture size or duration from this one. */
    private fun forgetPage() {
        savedRequestId = null
        lastPosition = 0L
        wantedFor = null
        wantedPlaying = true
        progress.positionMs = 0L
        progress.bufferedPositionMs = 0L
        ui = VideoPlaybackUi(progress = progress)
    }

    fun onUiStart() {
        if (attachToken == null) return
        uiStarted = true
        if (inBackground) exitBackground()
        ensurePlayer()
    }

    /**
     * The app left the foreground. Returns true when playback carries on: in the background when [backgroundAllowed]
     * and the viewer wants it playing, or unchanged when the activity is only being recreated.
     */
    fun onUiStop(backgroundAllowed: Boolean, changingConfigurations: Boolean): Boolean {
        uiStarted = false
        val active = player ?: return false
        if (changingConfigurations) return true
        if (backgroundAllowed && shouldContinueInBackground(active)) {
            enterBackground(active)
            return true
        }
        releasePlayer()
        return false
    }

    fun setSpeed(value: Float) {
        speed = value
        player?.setPlaybackSpeed(value)
    }

    /** Whether the seek bar and time are on screen; when not, the position is read less often. */
    fun setProgressVisible(visible: Boolean) {
        progressVisible = visible
    }

    fun release() {
        attachToken = null
        uiStarted = false
        setSleepTimer(0)
        releasePlayer()
        forgetPage()
    }

    private fun shouldContinueInBackground(active: ExoPlayer): Boolean {
        val state = model.state.value
        if (!state.playerOpen || state.playbackError != null) return false
        val wants = active.playWhenReady || slots.gestureHold || (slots.current == null && wantedPlaying)
        if (!wants) return false
        // The last episode has played out and nothing follows: no notification for an empty player.
        if (active.playbackState == Player.STATE_ENDED && !state.preparing && slots.queued == null) return false
        // Playing, or between episodes with the next one on its way.
        return slots.current != null || state.preparing || state.video != null
    }

    // ---- background playback ----

    private fun enterBackground(active: ExoPlayer) {
        if (slots.gestureHold) {
            slots.gestureHold = false
            active.play()
        }
        inBackground = true
        idleSince = 0L
        setVideoEnabled(active, false)
        active.setWakeMode(C.WAKE_MODE_NETWORK)
        startSession(active)
        followModel()
    }

    private fun exitBackground() {
        inBackground = false
        followJob?.cancel()
        followJob = null
        stopSession()
        player?.let {
            it.setWakeMode(C.WAKE_MODE_NONE)
            setVideoEnabled(it, true)
        }
    }

    /** Ends background playback: the position is saved, the player and the notification go. */
    private fun stopBackground() {
        if (!inBackground) return
        releasePlayer()
        model.onPlayerForeground(false)
    }

    /** Called when the task is swiped away in recents while playing in the background. */
    fun onTaskRemoved() {
        if (!inBackground) return
        player?.pause()
        stopBackground()
    }

    /** Whether the media notification must keep the service in the foreground, also between two episodes. */
    fun holdsForeground(): Boolean = inBackground && wantedPlaying

    private fun startSession(active: ExoPlayer) {
        stopSession()
        val launch = Intent(app, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = PendingIntent.getActivity(app, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val created = runCatching {
            MediaSession.Builder(app, EpisodeSessionPlayer(active))
                .setId(MediaSessionId)
                .setSessionActivity(activity)
                .build()
        }.getOrNull() ?: return
        session = created
        BackgroundPlayback.attach(created, this)
        runCatching { app.startService(Intent(app, PlaybackService::class.java)) }
    }

    private fun stopSession() {
        val old = session ?: return
        session = null
        BackgroundPlayback.detach(old)
        runCatching { app.stopService(Intent(app, PlaybackService::class.java)) }
        old.release()
    }

    /**
     * Next and previous from the notification, the lock screen or a headset move to the drama's neighbouring
     * episodes rather than within the player's short playlist.
     */
    private inner class EpisodeSessionPlayer(player: ExoPlayer) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
        override fun hasNextMediaItem(): Boolean = model.hasNextEpisode()
        override fun hasPreviousMediaItem(): Boolean = model.hasPreviousEpisode()
        override fun seekToNext() = model.nextEpisode()
        override fun seekToNextMediaItem() = model.nextEpisode()
        override fun seekToPrevious() = model.previousEpisode()
        override fun seekToPreviousMediaItem() = model.previousEpisode()
    }

    /** In the background nothing composes, so the engine binds the episode the ViewModel moves on to by itself. */
    private fun followModel() {
        followJob?.cancel()
        followJob = scope.launch {
            model.state.map { FollowKey(it.video?.requestId, it.queuedNextVideo?.requestId, it.autoPlayNext, it.playerOpen) }
                .distinctUntilChanged()
                .collect { key ->
                    if (!key.playerOpen) {
                        stopBackground()
                        return@collect
                    }
                    val state = model.state.value
                    bind(state.video, state.resumePositionMs, state.resumePlayWhenReady, state.queuedNextVideo, state.autoPlayNext)
                }
        }
    }

    private data class FollowKey(val video: Long?, val queued: Long?, val autoNext: Boolean, val playerOpen: Boolean)

    private fun setVideoEnabled(active: ExoPlayer, enabled: Boolean) {
        val parameters = active.trackSelectionParameters
        if (parameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) != enabled) return
        active.trackSelectionParameters = parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled).build()
    }

    /** Paused for minutes, or finished with nothing more to play: background playback hands everything back. */
    private fun idleTooLong(now: Long, ended: Boolean): Boolean {
        if (idleSince == 0L) return false
        val limit = if (ended) BackgroundEndedTimeoutMillis else BackgroundPausedTimeoutMillis
        return now - idleSince >= limit
    }

    private fun checkBackgroundIdle(active: ExoPlayer) {
        val state = model.state.value
        // Buffering, or held silent by a phone call (transient audio focus loss), still counts as playing.
        val waitingToPlay = active.playWhenReady && (active.playbackState == Player.STATE_BUFFERING ||
            active.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        val busy = active.isPlaying || waitingToPlay || state.preparing || reconnecting()
        val now = SystemClock.elapsedRealtime()
        if (busy) {
            idleSince = 0L
            return
        }
        if (idleSince == 0L) idleSince = now
        // Wanted playing but finished, failed, or held with no next episode coming; otherwise the viewer paused.
        val finished = wantedPlaying && (slots.gestureHold || active.playbackState == Player.STATE_ENDED ||
            active.playbackState == Player.STATE_IDLE)
        if (idleTooLong(now, ended = finished)) stopBackground()
    }

    // ---- sleep timer ----

    /** 定时关闭: after [minutes] the sound fades out over [SleepFadeMillis] and playback pauses. 0 turns it off. */
    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        sleepJob = null
        player?.volume = 1f
        if (minutes <= 0) {
            sleepTimerMinutes = 0
            sleepTimerEndsAt = 0L
            return
        }
        val endsAt = SystemClock.elapsedRealtime() + minutes * 60_000L
        sleepTimerMinutes = minutes
        sleepTimerEndsAt = endsAt
        sleepJob = scope.launch {
            // The timer counts on elapsedRealtime, so time in deep sleep (paused with the screen off) still counts.
            while (true) {
                val left = endsAt - SystemClock.elapsedRealtime()
                if (left <= SleepFadeMillis) break
                delay(minOf(left - SleepFadeMillis, 30_000L))
            }
            while (true) {
                val left = endsAt - SystemClock.elapsedRealtime()
                player?.volume = (left.toFloat() / SleepFadeMillis).coerceIn(0f, 1f)
                if (left <= 0) break
                delay(100)
            }
            player?.let {
                it.pause()
                it.volume = 1f
            }
            sleepTimerMinutes = 0
            sleepTimerEndsAt = 0L
            sleepJob = null
        }
    }

    // ---- network recovery ----

    private fun recover(active: ExoPlayer, current: ActiveMediaSlot) {
        recoveryAttempts++
        val attempt = recoveryAttempts
        model.onPlaybackStatus(current.video.episodeId, current.video.requestId, "网络不稳定，正在重新连接")
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            awaitUsableNetwork()
            delay(playbackRecoveryDelayMillis(attempt))
            if (player !== active || slots.current !== current) return@launch
            current.handle.clearFailure()
            active.prepare()
        }
        updateSnapshot(active)
    }

    /** Waits (up to a minute) for a validated default network, so a reconnect is not wasted while offline. */
    private suspend fun awaitUsableNetwork() {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return
        fun usable(network: Network?): Boolean = network != null && connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        if (usable(connectivity.activeNetwork)) return
        withTimeoutOrNull(60_000L) {
            suspendCancellableCoroutine { continuation ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
                        runCatching { connectivity.unregisterNetworkCallback(this) }
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
                if (runCatching { connectivity.registerDefaultNetworkCallback(callback, mainHandler) }.isFailure) {
                    continuation.resume(Unit)
                } else {
                    continuation.invokeOnCancellation { runCatching { connectivity.unregisterNetworkCallback(callback) } }
                }
            }
        }
    }

    // ---- the player ----

    private fun isCurrent(active: ExoPlayer): Boolean = player === active

    private fun updateSnapshot(active: ExoPlayer) {
        if (!isCurrent(active)) return
        if (slots.current == null) {
            progress.positionMs = 0L
            progress.bufferedPositionMs = 0L
            ui = VideoPlaybackUi(player = active, progress = progress, playWhenReady = wantedPlaying,
                holdForGesture = holdForGesture)
            return
        }
        val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        if (duration > 0) slots.currentDurationMs = duration
        ui = videoSnapshot(active, active.playWhenReady || slots.gestureHold, holdForGesture, progress, reconnecting())
    }

    private fun reconnecting(): Boolean = recoveryJob?.isActive == true

    private fun armFirstFrame(active: ExoPlayer, requestId: Long) {
        slots.frameArmed.set(false)
        slots.frameTargetRequestId.set(requestId)
        active.createMessage { _, _ ->
            if (slots.frameTargetRequestId.get() == requestId) slots.frameArmed.set(true)
        }.setLooper(active.playbackLooper).send()
    }

    private fun saveCurrentSlotPosition(active: ExoPlayer) {
        val current = slots.current ?: return
        val ended = active.playbackState == Player.STATE_ENDED
        val pos = if (ended) 0 else active.currentPosition.coerceAtLeast(0)
        val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: slots.currentDurationMs
        model.savePosition(current.video.episodeId, pos, current.video.requestId, duration, force = true, completed = ended)
    }

    private fun metadataFor(video: PreparedVideo): MediaMetadata {
        val detail = model.state.value.detail
        val episode = detail?.episodes?.firstOrNull { it.id == video.episodeId }
        val builder = MediaMetadata.Builder()
            .setTitle(detail?.title)
            .setDisplayTitle(detail?.title)
            .setArtist(episode?.let { "第 ${it.index} 集" })
        detail?.cover?.takeIf { it.startsWith("https://") }?.let { builder.setArtworkUri(Uri.parse(it)) }
        return builder.build()
    }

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
            ActiveMediaSlot(video, videoSourceHandleFor(video, metadataFor(video)), pinnedPath)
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

    private fun syncQueuedSlot(active: ExoPlayer, nextVideo: PreparedVideo?, allowAutoNext: Boolean) {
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

    private fun resetSlotState() {
        slots.currentDurationMs = 0L
        slots.gestureHold = false
        slots.frameArmed.set(false)
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryAttempts = 0
    }

    /** Binds the current and the optional queued-next episode onto the single persistent player. */
    fun bind(
        video: PreparedVideo?,
        initialPositionMs: Long,
        initialPlayWhenReady: Boolean,
        queuedNextVideo: PreparedVideo?,
        autoPlayNext: Boolean,
    ) {
        val active = player ?: return
        if (video == null && inBackground) {
            holdBetweenEpisodes(active)
            return
        }
        if (video?.requestId != wantedFor) {
            wantedFor = video?.requestId
            wantedPlaying = initialPlayWhenReady
        }
        if (video == null) {
            slots.frameArmed.set(false)
            slots.frameTargetRequestId.set(-1L)
            val oldCurrent = slots.current
            val oldQueued = slots.queued
            if (oldCurrent != null) saveCurrentSlotPosition(active)
            slots.current = null
            slots.queued = null
            resetSlotState()
            active.stop()
            active.clearMediaItems()
            releaseMediaSlot(oldCurrent)
            releaseMediaSlot(oldQueued)
            updateSnapshot(active)
            return
        }
        val currentSlot = slots.current
        val queuedSlot = slots.queued
        when {
            currentSlot?.video?.requestId == video.requestId -> {
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
            queuedSlot?.video?.requestId == video.requestId -> {
                // A swipe or the picker chose the already-queued next episode: jump directly inside the playlist.
                if (currentSlot != null) saveCurrentSlotPosition(active)
                val startPosition = if (savedRequestId == video.requestId) lastPosition else initialPositionMs.coerceAtLeast(0)
                savedRequestId = video.requestId
                lastPosition = startPosition
                slots.current = queuedSlot
                slots.queued = null
                resetSlotState()
                if (active.mediaItemCount > 1) {
                    active.seekTo(1, startPosition)
                    active.removeMediaItem(0)
                } else {
                    active.seekTo(0, startPosition)
                }
                active.setPlaybackSpeed(speed)
                active.playWhenReady = wantedPlaying
                armFirstFrame(active, video.requestId)
                releaseMediaSlot(currentSlot)
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
            else -> {
                if (currentSlot != null) saveCurrentSlotPosition(active)
                val newSlot = try {
                    acquireMediaSlot(video) ?: return
                } catch (_: Exception) {
                    model.onPlaybackError(video.episodeId, video.requestId, false)
                    return
                }
                val startPosition = if (savedRequestId == video.requestId) lastPosition else initialPositionMs.coerceAtLeast(0)
                savedRequestId = video.requestId
                lastPosition = startPosition
                slots.current = newSlot
                slots.queued = null
                resetSlotState()
                active.setMediaSource(newSlot.handle.mediaSource, startPosition)
                active.setPlaybackSpeed(speed)
                active.prepare()
                active.playWhenReady = wantedPlaying
                armFirstFrame(active, video.requestId)
                releaseMediaSlot(currentSlot)
                releaseMediaSlot(queuedSlot)
                syncQueuedSlot(active, queuedNextVideo, autoPlayNext)
                updateSnapshot(active)
            }
        }
    }

    /**
     * In the background the next episode is being prepared. The old one stays loaded (held, not stopped) so the
     * media notification, and with it the foreground service, stays up: once it is gone, Android does not let a
     * background app bring it back, and HyperOS freezes the process.
     */
    private fun holdBetweenEpisodes(active: ExoPlayer) {
        val current = slots.current ?: return
        if (active.playbackState != Player.STATE_ENDED && !slots.gestureHold) {
            saveCurrentSlotPosition(active)
            if (active.playWhenReady) {
                slots.gestureHold = true
                active.pause()
            }
        }
        model.onPlaybackStatus(current.video.episodeId, current.video.requestId, "")
        updateSnapshot(active)
    }

    /** No frame is drawn in the background: playing sound is what counts as the episode having started. */
    private fun reportBackgroundStart(active: ExoPlayer) {
        if (!inBackground || !active.isPlaying) return
        val slot = slots.current ?: return
        model.onFirstFrame(slot.video.episodeId, slot.video.requestId)
    }

    private fun releasePlayer() {
        val active = player
        player = null // Invalidate callbacks before cancellation/release, including queued callbacks.
        progressJob?.cancel()
        progressJob = null
        followJob?.cancel()
        followJob = null
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryAttempts = 0
        inBackground = false
        stopSession()
        slots.frameArmed.set(false)
        slots.frameTargetRequestId.set(-1L)
        val oldCurrent = slots.current
        val oldQueued = slots.queued
        slots.current = null
        slots.queued = null
        if (active != null && oldCurrent != null) {
            wantedPlaying = active.playWhenReady || slots.gestureHold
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
            active.volume = 1f
            active.release()
            progress.positionMs = lastPosition
            ui = ui.copy(player = null, isPlaying = false, isBuffering = false)
        }
        releaseMediaSlot(oldCurrent)
        releaseMediaSlot(oldQueued)
    }

    private fun ensurePlayer() {
        if (player != null) return
        var created: ExoPlayer? = null
        try {
            // Short-drama episodes run 1–3 minutes. A 20 s ceiling split one episode into many small downloads,
            // each waking the radio and holding it through its idle tail; buffering up to 2 minutes (or 32 MB)
            // fetches most episodes in one or two bursts so the radio can sleep in between.
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 120_000, 500, 1_000)
                .setTargetBufferBytes(32 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true).build()
            val active = createVideoPlayer(app, loadControl)
            created = active
            active.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(3_000_000L))
            // Takes audio focus like any media app: a call or another player pauses the episode, and unplugging
            // headphones pauses it instead of continuing out of the speaker.
            active.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            active.setHandleAudioBecomingNoisy(true)
            active.setWakeMode(C.WAKE_MODE_NONE)
            val listener = VideoFrameMetadataListener { _, _, _, _ ->
                if (slots.frameArmed.compareAndSet(true, false)) {
                    val targetRequestId = slots.frameTargetRequestId.get()
                    mainHandler.post {
                        if (!isCurrent(active)) return@post
                        val slot = slots.current ?: return@post
                        if (slot.video.requestId == targetRequestId) model.onFirstFrame(slot.video.episodeId, slot.video.requestId)
                    }
                }
            }
            frameListener = listener
            active.setVideoFrameMetadataListener(listener)
            active.addListener(PlayerEvents(active))
            active.setPlaybackSpeed(speed)
            player = active
            updateSnapshot(active)
            startProgressLoop(active)
        } catch (_: Exception) {
            player = null
            frameListener = null
            created?.release()
            ui = ui.copy(player = null, isPlaying = false, isBuffering = false)
            model.state.value.video?.let { model.onPlaybackError(it.episodeId, it.requestId, false) }
        }
    }

    private inner class PlayerEvents(private val active: ExoPlayer) : Player.Listener {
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
                resetSlotState()
                savedRequestId = queued.video.requestId
                lastPosition = 0L
                wantedFor = queued.video.requestId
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
            if (isPlaying) {
                // Playing again after a reconnect: the next failure gets the full set of attempts.
                recoveryAttempts = 0
                reportBackgroundStart(active)
            }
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
            wantedPlaying = playWhenReady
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
            if (isRecoverablePlaybackError(error.errorCode, ProgressiveMedia.isTerminal(error)) &&
                recoveryAttempts < PlaybackRecoveryAttempts) {
                recover(active, current)
                return
            }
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
    }

    private fun startProgressLoop(active: ExoPlayer) {
        progressJob?.cancel()
        progressJob = scope.launch {
            // Opening, pausing and leaving already save; the periodic save starts one interval into playback.
            var lastSavedAt = SystemClock.elapsedRealtime()
            while (isActive && player === active) {
                val currentVideo = slots.current?.video
                if (currentVideo != null) {
                    val snapshot = videoSnapshot(active, active.playWhenReady || slots.gestureHold, holdForGesture, progress,
                        reconnecting())
                    if (snapshot.durationMs > 0) slots.currentDurationMs = snapshot.durationMs
                    // Equal snapshots (position lives in [progress]) leave the page untouched.
                    ui = snapshot
                    val now = SystemClock.elapsedRealtime()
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
                if (inBackground) checkBackgroundIdle(active)
                // The seek bar needs a few updates a second; hidden controls and the background need only the
                // prefetch trigger and the periodic save, so the main thread wakes once a second instead.
                delay(if (uiStarted && progressVisible && !inBackground) 350L else 1_000L)
            }
        }
    }

    private companion object {
        const val MediaSessionId = "hongguo-episode"
    }
}

/** Snapshot of one player, shared by its listener and the progress loop. Also refreshes [progress]. */
internal fun videoSnapshot(active: ExoPlayer, playWhenReady: Boolean, holdForGesture: (Boolean) -> Unit,
                           progress: PlaybackProgress, reconnecting: Boolean = false): VideoPlaybackUi {
    val duration = active.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
    val size = active.videoSize
    progress.positionMs = active.currentPosition.coerceAtLeast(0)
    progress.bufferedPositionMs = active.bufferedPosition.coerceAtLeast(0)
    return VideoPlaybackUi(player = active, isPlaying = active.isPlaying,
        // A reconnect after a network failure shows as buffering, not as a frozen picture.
        isBuffering = active.playbackState == Player.STATE_BUFFERING || reconnecting, ended = active.playbackState == Player.STATE_ENDED,
        durationMs = duration, progress = progress, playWhenReady = playWhenReady, holdForGesture = holdForGesture,
        videoWidth = (size.width * size.pixelWidthHeightRatio).toInt().coerceAtLeast(0),
        videoHeight = size.height.coerceAtLeast(0))
}
