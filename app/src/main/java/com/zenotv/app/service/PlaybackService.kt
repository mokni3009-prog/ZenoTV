package com.zenotv.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.player.EngineState
import com.zenotv.app.report.ErrorReporter
import com.zenotv.app.ui.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground playback service (plan §10): one MediaSession + one
 * notification, owned by the PlayerController. The service keeps
 * playback alive in the background and lets the user control it from
 * the notification (previous / play-pause / next / close).
 *
 * Notification buttons: −10 s / play-pause / +10 s / X. For live
 * channels the UI may install [ZenoTvApp.onNotificationPrevious] /
 * [ZenoTvApp.onNotificationNext] (zapping); when installed, those
 * hooks run instead of the ±10 s seek, and returning true consumes
 * the action.
 *
 * Orphan-notification cleanup (Zeno Play v1.0.17 lesson, adapted):
 *  - X stops playback, removes the notification and stops the
 *    service (unchanged);
 *  - when the app is closed (no activity resumed) AND playback is
 *    stopped (paused or idle) for more than [IDLE_GRACE_MS], the
 *    service removes its own notification and stops itself — a
 *    paused player left behind by closing the app with Back/Home
 *    must not leave a dead notification (the 5 s grace covers
 *    rotation and slow reconnects at launch);
 *  - swiping the app from recents ([onTaskRemoved]) does the same
 *    immediately when nothing is playing;
 *  - a restart with a null intent (system restart after a crash)
 *    with an idle controller stops itself instead of re-posting a
 *    notification for a dead player.
 * While something is actually playing, the notification stays —
 * background play is a feature, not a leak.
 */
class PlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "zeno_player_playback"
        const val NOTIF_ID = 1001
        const val ACTION_PLAY = "com.zenotv.app.PLAY"
        const val ACTION_PAUSE = "com.zenotv.app.PAUSE"
        const val ACTION_TOGGLE = "com.zenotv.app.TOGGLE"
        const val ACTION_FWD = "com.zenotv.app.FWD"
        const val ACTION_BACK = "com.zenotv.app.BACK"
        const val ACTION_CLOSE = "com.zenotv.app.CLOSE"
        const val EXTRA_START = "start_service"

        /** Grace before the idle cleanup fires (rotation / reconnect). */
        const val IDLE_GRACE_MS = 5_000L
        private const val IDLE_CHECK_MS = 1_000L

        fun start(context: Context) {
            val intent = Intent(context, PlaybackService::class.java)
                .putExtra(EXTRA_START, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val controller
        get() = ZenoTvApp.controller

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null
    private val idleHandler = Handler(Looper.getMainLooper())
    private var idleSinceMs: Long = 0L

    private val idleCheck = object : Runnable {
        override fun run() {
            if (shouldCleanUpIdle()) {
                if (idleSinceMs == 0L) idleSinceMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - idleSinceMs >= IDLE_GRACE_MS) {
                    cleanStop()
                    return
                }
            } else {
                idleSinceMs = 0L
            }
            idleHandler.postDelayed(this, IDLE_CHECK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        // Keep the notification and the MediaSession state in step
        // with the player: play/pause (or title) changes re-post the
        // notification (fresh icon) and update the session state for
        // Android Auto / the remote. Also drives the
        // previous-session marker (a crash inside the video engine
        // never reaches the exception handler). Position ticks do NOT
        // re-post anything — only state changes do. The ENGINE is
        // deliberately NOT part of the key (v1.0.4, plan §10): an
        // engine switch must not rebuild the notification.
        var lastPostedKey: Pair<Boolean, Boolean>? = null
        stateJob = scope.launch {
            controller?.uiState?.collect { state ->
                val key = Pair(
                    state.engineState is EngineState.Playing,
                    state.isLive
                )
                if (key == lastPostedKey) return@collect
                lastPostedKey = key
                controller?.updatePlaybackState()
                startForeground(NOTIF_ID, buildNotification())
                if (state.engineState is EngineState.Idle) {
                    ErrorReporter.clearPlaybackSessionMarker(this@PlaybackService)
                } else {
                    ErrorReporter.markPlaybackSessionActive(
                        this@PlaybackService,
                        state.engine.name, state.isLive
                    )
                }
            }
        }
        idleHandler.postDelayed(idleCheck, IDLE_CHECK_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Restart after a crash (null intent): no player, no
        // notification — stop instead of re-posting a dead one.
        if (intent == null) {
            if (controller?.uiState?.value?.engineState is EngineState.Idle) {
                cleanStop()
                return START_NOT_STICKY
            }
            startForeground(NOTIF_ID, buildNotification())
            return START_STICKY
        }
        when (intent.action) {
            ACTION_TOGGLE -> controller?.togglePlayPause()
            ACTION_PLAY -> controller?.playResume()
            ACTION_PAUSE -> controller?.pause()
            ACTION_FWD -> {
                if (ZenoTvApp.onNotificationNext?.invoke() != true) {
                    controller?.seekBy(10_000)
                }
            }
            ACTION_BACK -> {
                if (ZenoTvApp.onNotificationPrevious?.invoke() != true) {
                    controller?.seekBy(-10_000)
                }
            }
            ACTION_CLOSE -> {
                controller?.stop()
                cleanStop()
                return START_NOT_STICKY
            }
        }
        startForeground(NOTIF_ID, buildNotification())
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // App swiped from recents: if nothing is playing, the
        // notification must go with it.
        if (!isPlaying()) cleanStop()
    }

    override fun onDestroy() {
        idleHandler.removeCallbacks(idleCheck)
        stateJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** Playing right now (a paused player is NOT playing). */
    private fun isPlaying(): Boolean =
        controller?.uiState?.value?.engineState is EngineState.Playing

    /**
     * Idle cleanup condition: the app is closed and nothing is
     * playing (paused or idle). Rotation / slow reconnects are
     * covered by the 5 s grace in [idleCheck].
     */
    private fun shouldCleanUpIdle(): Boolean {
        if (isPlaying()) return false
        if (ZenoTvApp.isAppForeground) return false
        return true
    }

    /** Remove the notification and stop the service, cleanly. */
    private fun cleanStop() {
        try {
            ErrorReporter.clearPlaybackSessionMarker(this)
        } catch (_: Exception) {
        }
        idleHandler.removeCallbacks(idleCheck)
        stateJob?.cancel()
        // stopForeground(int) exists only from API 24 (v1.0.4):
        // on API 23 the boolean form is the only one.
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else stopForeground(true)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_desc) }
        nm.createNotificationChannel(channel)
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun buildNotification(): Notification {
        val c = ZenoTvApp.controller
        val state = c?.uiState?.value
        val playing = state?.engineState is EngineState.Playing
        val openIntent = Intent(this, PlayerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val content = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(state?.title ?: getString(R.string.app_name))
            .setContentText(
                if (state?.isLive == true) getString(R.string.live_badge)
                else getString(R.string.app_name)
            )
            .setContentIntent(content)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_rewind,
                getString(R.string.seek_back),
                actionIntent(ACTION_BACK)
            )
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) getString(R.string.pause) else getString(R.string.play),
                actionIntent(ACTION_TOGGLE)
            )
            .addAction(
                R.drawable.ic_forward,
                getString(R.string.seek_forward),
                actionIntent(ACTION_FWD)
            )
            .addAction(
                R.drawable.ic_close,
                getString(R.string.close),
                actionIntent(ACTION_CLOSE)
            )
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 2)
                    .setMediaSession(
                        c?.getMediaSession()?.sessionToken?.let {
                            android.support.v4.media.session.MediaSessionCompat.Token.fromToken(it)
                        }
                    )
            )
            .build()
    }
}

/** Notification action receiver (kept separate for manifest clarity). */
class PlaybackActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val serviceIntent = Intent(context, PlaybackService::class.java)
            .setAction(intent.action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }
}
