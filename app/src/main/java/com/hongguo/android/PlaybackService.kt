package com.hongguo.android

import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Hand-over between the [PlaybackEngine] (owned by the ViewModel) and [PlaybackService]. The engine creates the
 * session only when playback continues in the background, and takes it back as soon as the app is shown again.
 */
internal object BackgroundPlayback {
    @Volatile var session: MediaSession? = null
        private set
    private var engine: PlaybackEngine? = null
    private var service: PlaybackService? = null

    fun attach(session: MediaSession, engine: PlaybackEngine) {
        this.session = session
        this.engine = engine
    }

    /** Takes [session] out of the running service (removing its notification) before the engine releases it. */
    fun detach(session: MediaSession) {
        service?.let { running -> if (session in running.sessions) running.removeSession(session) }
        if (this.session !== session) return
        this.session = null
        engine = null
    }

    fun serviceCreated(running: PlaybackService) {
        service = running
    }

    fun serviceDestroyed(running: PlaybackService) {
        if (service === running) service = null
    }

    fun holdsForeground(): Boolean = engine?.holdsForeground() == true

    fun onTaskRemoved() {
        engine?.onTaskRemoved()
    }
}

/**
 * Keeps the process alive with a media notification (title, episode, play/pause, previous/next episode) while an
 * episode plays in the background. It runs only then: in the foreground there is no notification at all.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        BackgroundPlayback.serviceCreated(this)
        val session = BackgroundPlayback.session
        if (session == null) {
            stopSelf()
            return
        }
        addSession(session)
    }

    /** A start while the service is still up (left the app again right after returning) adds the new session. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = BackgroundPlayback.session
        if (session == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!isSessionAdded(session)) addSession(session)
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = BackgroundPlayback.session

    /**
     * Between two episodes the player is briefly idle while the next one is prepared. Leaving the foreground there
     * would let the system stop the process before the next episode starts, so the engine says when to hold it.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired || BackgroundPlayback.holdsForeground())
    }

    /** Swiping the app away in recents stops background playback, as the viewer expects. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        BackgroundPlayback.onTaskRemoved()
        stopSelf()
    }

    override fun onDestroy() {
        // The engine owns and releases the session; only take it out of this service.
        BackgroundPlayback.session?.let { if (it in sessions) removeSession(it) }
        BackgroundPlayback.serviceDestroyed(this)
        super.onDestroy()
    }
}
