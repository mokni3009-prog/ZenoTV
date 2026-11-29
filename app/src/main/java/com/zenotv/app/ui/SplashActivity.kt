package com.zenotv.app.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.ProgressBar
import androidx.lifecycle.lifecycleScope
import com.zenotv.app.R
import kotlinx.coroutines.launch

/**
 * Splash — UI_SPEC §3.1: 1.5 s, official clean logo (zeno_tv_logo),
 * "Zeno TV", the three promises in French, loading bar. Shown on
 * EVERY reopen. Any tap / key skips; + / - adjust the volume ±5 even
 * here. Then Add list (no saved list) or Live TV (saved lists exist).
 * No focus on this screen.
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
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        val logo = findViewById<ImageView>(R.id.splashLogo)
        startLogoAnimation(logo)
        val progress = findViewById<ProgressBar>(R.id.splashProgress)
        ValueAnimator.ofInt(0, 100).apply {
            duration = SPLASH_DURATION_MS
            addUpdateListener { progress.progress = it.animatedValue as Int }
            start()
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
        val shine = ObjectAnimator.ofFloat(logo, "alpha", 1f, 0.85f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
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
            val target = if (ContentStore.hasAnySource(this@SplashActivity)) {
                LiveTvActivity::class.java
            } else {
                AddListActivity::class.java
            }
            startActivity(Intent(this@SplashActivity, target))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            finish()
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
