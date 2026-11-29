package com.zenotv.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.report.ErrorReporter
import com.zenotv.app.update.UpdateChecker

/**
 * Zeno TV — application class.
 * Installs the global crash handler (error reports go to the Zeno
 * crash-report server, same family endpoint as Zeno Play, with
 * app="zeno-tv" so reports are separable), warms the Room
 * database lazily on first use, flushes any crash reports queued
 * by a previous session, and runs the automatic update check.
 *
 * Foreground tracking: [isAppForeground] is true while any activity
 * is resumed. The PlaybackService reads it for its orphan-
 * notification cleanup (a paused player left behind by closing the
 * app must not leave a dead notification) — the 5 s grace covers
 * rotation and slow reconnects at launch.
 */
class ZenoTvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ErrorReporter.init(BuildConfig.VERSION_NAME)
        Prefs.init(this)
        // Real global crash handler — saves the crash to the local
        // log AND sends the report automatically (opt-out in
        // Settings). Reports are scrubbed before sending (no user
        // data ever leaves the device) and queued when the send
        // fails, so a crash is never lost silently.
        ErrorReporter.installCrashHandler(this)
        registerActivityLifecycleCallbacks(ForegroundTracker)
        // Previous session: a marker left by the PlaybackService
        // means the last session ended while playback was active
        // (crash inside the video engine / native code, or a kill)
        // — report that scrubbed context, then flush the queue.
        ErrorReporter.checkPreviousSession(this)
        ErrorReporter.flushPendingReports(this)
        // Automatic update check (at most once a day) + a
        // notification when an update is available.
        UpdateChecker.maybeCheckAutomatically(this)
    }

    /** Counts resumed activities: > 0 while the app is in front. */
    private object ForegroundTracker : ActivityLifecycleCallbacks {
        private var resumedCount = 0

        override fun onActivityResumed(activity: Activity) {
            resumedCount++
            isAppForeground = resumedCount > 0
        }

        override fun onActivityPaused(activity: Activity) {
            resumedCount = (resumedCount - 1).coerceAtLeast(0)
            isAppForeground = resumedCount > 0
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    companion object {
        val db: AppDatabase by lazy {
            AppDatabase.get(instance)
        }

        /** The single PlayerController — one engine, one surface, one
         *  MediaSession. Owned by the Application so the PlayerActivity
         *  and the PlaybackService share the same instance. */
        val controller: com.zenotv.app.player.PlayerController by lazy {
            com.zenotv.app.player.PlayerController(instance)
        }

        /** True while any activity is resumed (foreground). */
        @Volatile
        var isAppForeground: Boolean = false
            private set

        /**
         * Notification Previous / Next hooks (installed by the
         * player UI): when set, the notification's Previous / Next
         * buttons zap channels instead of seeking ±10 s. Returning
         * true consumes the action; false / unset falls back to the
         * ±10 s seek. Set from PlayerActivity.
         */
        var onNotificationPrevious: (() -> Boolean)? = null
        var onNotificationNext: (() -> Boolean)? = null

        lateinit var instance: ZenoTvApp
            private set
    }

    init {
        instance = this
    }
}
