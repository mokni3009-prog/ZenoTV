package com.zenotv.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.report.ErrorReporter
import com.zenotv.app.ui.UiMonitor
import com.zenotv.app.update.UpdateChecker

/**
 * Zeno TV — application class.
 * Installs the global crash handler (error reports go to the Zeno
 * crash-report server, same family endpoint as Zeno Play, with
 * app="zeno-tv" so reports are separable), warms the Room
 * database lazily on first use, flushes any crash reports queued
 * by a previous session, and runs the automatic update check.
 *
 * Startup order is load-bearing (diagnosed 2026-11-30 — reports
 * never reached the server):
 *  1. the crash handler FIRST, before any other initialisation, so
 *     no code runs unprotected (the handler no longer depends on
 *     Prefs being ready — see ErrorReporter.reportingEnabled);
 *  2. version + Prefs;
 *  3. the generic session check: if the previous run was still in
 *     the foreground when it died, it never exited cleanly — report
 *     "prev-session-crashed" (the old code only detected crashes
 *     DURING PLAYBACK via the PlaybackService marker, so the crash
 *     right after login produced no report at all);
 *  4. the playback-marker check + the queue flush — both are
 *     asynchronous now, so onCreate never does network I/O on the
 *     main thread (the old synchronous flush threw
 *     NetworkOnMainThreadException on every start and the queue
 *     could never drain).
 *
 * Foreground tracking: [isAppForeground] is true while any activity
 * is resumed. The PlaybackService reads it for its orphan-
 * notification cleanup (a paused player left behind by closing the
 * app must not leave a dead notification) — the 5 s grace covers
 * rotation and slow reconnects at launch.
 *
 * UI monitor (v1.0.2): [UiMonitor] is registered here too — it
 * re-verifies the side rail and the buttons of every screen on
 * every resume, for as long as the app runs.
 */
class ZenoTvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // (1) Crash handler FIRST — before Prefs, before the
        // database, before the engines, before anything that can
        // crash. Deliberately the first line after super.onCreate().
        ErrorReporter.installCrashHandler(this)
        ErrorReporter.init(BuildConfig.VERSION_NAME)
        Prefs.init(this)
        // (3) Generic session check: was the previous run still in
        // the foreground when it died? (First install: no record —
        // no report.) Marks this run "foreground" for the next start.
        SessionTracker.onAppStart(this)
        registerActivityLifecycleCallbacks(ForegroundTracker)
        // (3b) v1.0.2 continuous UI monitor: watches the side rail
        // (collapse / expand) and the buttons of every screen, for
        // as long as the app runs — faults are reported, never
        // shown to the user.
        UiMonitor.start()
        registerActivityLifecycleCallbacks(UiMonitor)
        // (4) Previous session: a marker left by the PlaybackService
        // means the last session ended while playback was active
        // (crash inside the video engine / native code, or a kill)
        // — report that scrubbed context, then flush the queue.
        // Both are background work now; onCreate returns immediately.
        ErrorReporter.checkPreviousSession(this)
        ErrorReporter.flushPendingReports(this)
        // Automatic update check (at most once a day) + a
        // notification when an update is available.
        UpdateChecker.maybeCheckAutomatically(this)
    }

    /**
     * Generic "did the previous session exit cleanly?" flag.
     * Separate SharedPreferences file ("zeno_tv_session"), written
     * with commit() — never apply(): the flag MUST be on disk before
     * a crash, an async write can be lost with the process.
     *
     * States:
     *  - "foreground": the app is (or was) in front. Set at startup
     *    and on every resume. If this is what the NEXT start finds,
     *    the previous run died while in the foreground — abnormal,
     *    report it.
     *  - "backgrounded": the last visible activity stopped (user
     *    pressed Home / switched apps). If the process is later
     *    reclaimed by the system, that is NORMAL Android behaviour,
     *    not a crash — no report.
     *  - "finished": the last activity was destroyed with
     *    isFinishing (Back pressed, task swiped away) — clean exit,
     *    no report.
     *
     * What it records is technical only: the last Activity's class
     * simple name (e.g. "LiveTvActivity"), the session start time.
     * Never a title, a URL, a playlist or any user text.
     */
    private object SessionTracker {
        private const val PREFS_NAME = "zeno_tv_session"
        private const val KEY_STATE = "state"
        private const val KEY_LAST_ACTIVITY = "last_activity"
        private const val KEY_STARTED_AT = "started_at"

        private const val STATE_FOREGROUND = "foreground"
        private const val STATE_BACKGROUNDED = "backgrounded"
        private const val STATE_FINISHED = "finished"

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            )

        /** Call once, from Application.onCreate, after Prefs.init. */
        fun onAppStart(context: Context) {
            val p = prefs(context)
            val prevState = p.getString(KEY_STATE, null)
            val prevActivity = p.getString(KEY_LAST_ACTIVITY, null) ?: "unknown"
            val prevStartedAt = p.getLong(KEY_STARTED_AT, 0L)
            if (prevState == STATE_FOREGROUND) {
                // Previous run died while in the foreground: it never
                // exited cleanly. Enqueue (disk) + flush (background).
                ErrorReporter.reportPreviousSessionCrashed(
                    context, prevActivity, prevStartedAt
                )
            }
            p.edit()
                .putString(KEY_STATE, STATE_FOREGROUND)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .commit()
        }

        /** Any activity resumed: we are in the foreground again. */
        fun onForegrounded(context: Context, activity: Activity) {
            prefs(context).edit()
                .putString(KEY_STATE, STATE_FOREGROUND)
                .putString(KEY_LAST_ACTIVITY, activity.javaClass.simpleName)
                .commit()
        }

        /** No visible activity left: backgrounded (not a crash). */
        fun onBackgrounded(context: Context) {
            prefs(context).edit()
                .putString(KEY_STATE, STATE_BACKGROUNDED)
                .commit()
        }

        /** Last activity destroyed via finish: clean exit. */
        fun onFinished(context: Context) {
            prefs(context).edit()
                .putString(KEY_STATE, STATE_FINISHED)
                .commit()
        }
    }

    /** Counts resumed activities: > 0 while the app is in front.
     *  Also drives [SessionTracker] (foreground / backgrounded /
     *  finished) for the "previous session crashed" detection. */
    private object ForegroundTracker : ActivityLifecycleCallbacks {
        private var resumedCount = 0
        private var startedCount = 0

        override fun onActivityResumed(activity: Activity) {
            resumedCount++
            isAppForeground = resumedCount > 0
            SessionTracker.onForegrounded(activity.applicationContext, activity)
            // Phase breadcrumb (v1.0.5): the resumed screen is what
            // the user was doing when a later report fires. One call,
            // no I/O, never throws (phaseForActivity guards itself).
            ErrorReporter.setPhase(ErrorReporter.phaseForActivity(activity))
        }

        override fun onActivityPaused(activity: Activity) {
            resumedCount = (resumedCount - 1).coerceAtLeast(0)
            isAppForeground = resumedCount > 0
        }

        override fun onActivityStarted(activity: Activity) {
            startedCount++
        }

        override fun onActivityStopped(activity: Activity) {
            startedCount = (startedCount - 1).coerceAtLeast(0)
            if (startedCount == 0) {
                // No visible activity left — backgrounded (rotation
                // flips this straight back on the next resume).
                SessionTracker.onBackgrounded(activity.applicationContext)
                // Phase breadcrumb (v1.0.5): nothing in front.
                ErrorReporter.setPhase("idle")
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            // Finishing destroy (Back / task swiped away) = clean
            // exit. A config-change destroy is NOT finishing, so it
            // leaves the state untouched.
            if (activity.isFinishing) {
                SessionTracker.onFinished(activity.applicationContext)
            }
        }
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
