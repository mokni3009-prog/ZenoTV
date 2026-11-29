package com.zenotv.app

import android.app.Application
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.report.ErrorReporter

/**
 * Zeno TV — application class.
 * Installs the global crash handler (error reports go to the Zeno
 * crash-report server, same family endpoint as Zeno Play, with
 * app="zeno-tv" so reports are separable), and warms the Room
 * database lazily on first use.
 */
class ZenoTvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ErrorReporter.init(BuildConfig.VERSION_NAME)
        Prefs.init(this)
        // v1.0.1: real global crash handler — saves the crash to the
        // local log AND sends the report automatically (opt-out in
        // Settings). v1.0.0 only claimed to install one; it never did.
        ErrorReporter.installCrashHandler(this)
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

        lateinit var instance: ZenoTvApp
            private set
    }

    init {
        instance = this
    }
}
