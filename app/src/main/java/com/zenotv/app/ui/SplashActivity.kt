package com.zenotv.app.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.zenotv.app.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Splash — prototype: 1.5 s, official clean logo (zeno_tv_logo — the app
 * name is INSIDE the logo image, no text under it), the three promises
 * in pills with a gradient "•" (no ✦ symbol), loading bar (300px track,
 * 40% gradient thumb sliding 1.5 s), logo pulse scale 1 -> 1.035 +
 * brightness 1.18 (1.6 s). Shown on EVERY reopen. Any tap / key skips;
 * + / - adjust the volume ±5 even here. Then Add list (no saved list)
 * or Live TV (saved lists exist). No focus on this screen.
 */
class SplashActivity : FullScreenActivity() {

    companion object {
        /** Splash duration in ms — 1.5 s. */
        const val SPLASH_DURATION_MS = 1500L
    }

    override val focusGuardEnabled: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private var navigated = false

    private val goNext = Runnable { navigate() }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The launcher theme (Theme.ZenoTv.Splash, set in the manifest)
        // only provides the starting window — logo from the first frame.
        // Switch back to the normal theme BEFORE super.onCreate, so the
        // layout inflates with Theme.ZenoTv (otherwise the splash
        // windowBackground would stay the activity background).
        setTheme(R.style.Theme_ZenoTv)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        // T-100: sweep interrupted-download partials at startup
        // (older than 2 days, cache dir only) — fire-and-forget on
        // IO, never blocks the splash or the navigation.
        lifecycleScope.launch {
            try {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.zenotv.app.data.SourceImporter
                        .cleanupStalePartials(cacheDir)
                }
            } catch (_: Throwable) {
            }
        }

        val logo = findViewById<ImageView>(R.id.splashLogo)
        startLogoAnimation(logo)
        // Sliding gradient thumb: 120dp thumb in a 300dp track -> 180dp travel.
        val thumb = findViewById<View>(R.id.splashBarThumb)
        val travel = UiTheme.dp(this, 180)
        ValueAnimator.ofFloat(0f, travel.toFloat()).apply {
            duration = SPLASH_DURATION_MS
            addUpdateListener { thumb.translationX = it.animatedValue as Float }
            start()
        }
        // Promise pills: gradient "•" (gold here — the closest span to the
        // prototype's 4-stop gradient bullet) + white text.
        for (id in listOf(R.id.splashPromise1, R.id.splashPromise2, R.id.splashPromise3)) {
            findViewById<TextView>(id)?.let { tv ->
                val text = tv.text.toString()
                val sp = SpannableString("• $text")
                sp.setSpan(
                    ForegroundColorSpan(UiTheme.goldInt), 0, 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                tv.text = sp
            }
        }

        findViewById<View>(R.id.splashRoot).setOnClickListener { navigate() }
        handler.postDelayed(goNext, SPLASH_DURATION_MS)
    }

    private fun startLogoAnimation(logo: ImageView) {
        // splashPulse 1.6 s: scale 1 -> 1.035 + brightness 1.18.
        val pulseX = ObjectAnimator.ofFloat(logo, "scaleX", 1f, 1.035f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val pulseY = ObjectAnimator.ofFloat(logo, "scaleY", 1f, 1.035f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val matrix = ColorMatrix()
        val shine = ValueAnimator.ofFloat(1f, 1.18f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val b = it.animatedValue as Float
                matrix.setScale(b, b, b, 1f)
                logo.colorFilter = ColorMatrixColorFilter(matrix)
            }
        }
        pulseX.start()
        pulseY.start()
        shine.start()
    }

    private fun navigate() {
        if (navigated) return
        navigated = true
        handler.removeCallbacks(goNext)
        lifecycleScope.launch {
            // v1.0.5 (R-00B/R-09): sweep orphan profiles left by a
            // death mid-import BEFORE routing, so a profile with no
            // rows can never land on an empty Live TV.
            val db = com.zenotv.app.data.AppDatabase.get(this@SplashActivity)
            try {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.zenotv.app.data.SourceImporter.deleteOrphanedProfiles(db)
                }
            } catch (_: Throwable) {
            }
            checkImportDataConsistency()
            // A profile row alone is NOT content (R-00A: the row can
            // survive while CASCADE wiped its rows): only go to
            // Live TV when at least one row is really stored.
            // T-101: rows of ENABLED profiles only — a disabled
            // profile's parked rows must not route to a Live TV
            // that would show empty.
            val storedRows = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    var total = 0
                    for (p in db.profileDao().enabled()) {
                        total += db.catalogDao().countChannelsByProfile(p.id)
                        total += db.catalogDao().countMoviesByProfile(p.id)
                        total += db.catalogDao().countSeriesByProfile(p.id)
                    }
                    total
                }
            } catch (_: Throwable) {
                0
            }
            val target = if (storedRows > 0) {
                LiveTvActivity::class.java
            } else {
                AddListActivity::class.java
            }
            startActivity(Intent(this@SplashActivity, target))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            finish()
        }
    }

    /**
     * Detector (v1.0.4): the 2026-11-30 empty-screens bug — a
     * profile whose import reported success (lastImportAt set) but
     * whose rows are gone from the database, so every screen reads
     * empty. If it ever recurs, this sends a scrubbed diagnostic
     * (counts only — never a name, URL or any user data) so the
     * failure is SEEN instead of silent. It never deletes or
     * repairs anything on its own, and it never blocks the splash.
     */
    private suspend fun checkImportDataConsistency() {
        try {
            val db = com.zenotv.app.data.AppDatabase.get(this@SplashActivity)
            val profiles = withContext(kotlinx.coroutines.Dispatchers.IO) {
                db.profileDao().all()
            }
            val imported = profiles.filter { it.lastImportAt != null }
            if (imported.isEmpty()) return
            val rows = withContext(kotlinx.coroutines.Dispatchers.IO) {
                var total = 0
                for (p in imported) {
                    total += db.catalogDao().countChannelsByProfile(p.id)
                    total += db.catalogDao().countMoviesByProfile(p.id)
                    total += db.catalogDao().countSeriesByProfile(p.id)
                }
                total
            }
            if (rows == 0) {
                com.zenotv.app.report.ErrorReporter.report(
                    this@SplashActivity, "import-data-lost",
                    "Imported profile(s) with no stored rows",
                    extra = mapOf(
                        "profiles" to imported.size.toString(),
                        "rows" to "0"
                    )
                )
            }
        } catch (_: Throwable) {
            // Diagnostic only — never block the splash.
        }
    }

    /** Any key skips the splash; + / - adjust the volume ±5. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD,
                KeyEvent.KEYCODE_EQUALS -> {
                    adjustVolume(AudioManager.ADJUST_RAISE)
                    return true
                }
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                    adjustVolume(AudioManager.ADJUST_LOWER)
                    return true
                }
                else -> {
                    navigate()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun adjustVolume(direction: Int) {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
    }

    override fun onDestroy() {
        handler.removeCallbacks(goNext)
        super.onDestroy()
    }
}
