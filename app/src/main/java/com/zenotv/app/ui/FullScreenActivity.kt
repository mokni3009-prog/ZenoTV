package com.zenotv.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.zenotv.app.R

/**
 * Base activity for every Zeno TV screen (UI_SPEC §2):
 * - force landscape + force full screen (immersive sticky, no black
 *   bars, no window mode) on every screen, re-applied on resume/focus;
 * - overscan safety margins from Setting (default 5%, rule 18);
 * - FocusGuard every 500ms (rule 12): a lost focus returns to the
 *   first focusable view of the current screen;
 * - B (Bleu) opens Setting from any screen;
 * - double-Back exit on root screens (toast, then "Quitter Zeno TV?"
 *   with first focus on "Annuler").
 */
abstract class FullScreenActivity : AppCompatActivity() {

    private val focusGuardHandler = Handler(Looper.getMainLooper())
    private var lastBackPress = 0L
    private var doubleBackInstalled = false

    /** Screens that manage focus themselves (player HUD) opt out. */
    protected open val focusGuardEnabled: Boolean = true

    /** First focusable view of the screen (override for first-focus rules). */
    protected open fun firstFocusableView(): View? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Force landscape for the whole app (UI_SPEC §2).
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        applyImmersive()
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        applyOverscan()
        startFocusGuard()
    }

    override fun onPause() {
        super.onPause()
        focusGuardHandler.removeCallbacks(focusGuardRunnable)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    fun applyImmersive() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** Overscan margins (Setting "Ajuster l'écran": 0 / 2.5 / 5 %). */
    fun applyOverscan() {
        val pct = UiPrefs.overscanPct / 100f
        if (pct <= 0f) return
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return
        val child = root.getChildAt(0) ?: return
        val dm = resources.displayMetrics
        val padX = (dm.widthPixels * pct).toInt()
        val padY = (dm.heightPixels * pct).toInt()
        if (child.paddingLeft != padX || child.paddingTop != padY) {
            child.setPadding(padX, padY, padX, padY)
        }
    }

    private val focusGuardRunnable = object : Runnable {
        override fun run() {
            if (!focusGuardEnabled) return
            if (hasWindowFocus()) {
                val current = currentFocus
                if (current == null || !current.isShown || !current.isFocusable) {
                    val target = firstFocusableView() ?: findFirstFocusable(window.decorView)
                    target?.requestFocus()
                }
            }
            focusGuardHandler.postDelayed(this, 500)
        }
    }

    private fun startFocusGuard() {
        focusGuardHandler.removeCallbacks(focusGuardRunnable)
        if (focusGuardEnabled) focusGuardHandler.postDelayed(focusGuardRunnable, 500)
    }

    private fun findFirstFocusable(view: View): View? {
        if (view.isFocusable && view.visibility == View.VISIBLE && view.isEnabled) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstFocusable(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /**
     * Double-Back exit (UI_SPEC §2): 1st Back -> toast (2 s window),
     * 2nd Back -> "Quitter Zeno TV?" dialog, first focus "Annuler".
     * Root screens only; inner screens finish normally.
     */
    protected fun installDoubleBackExit() {
        if (doubleBackInstalled) return
        doubleBackInstalled = true
        onBackPressedDispatcher.addCallback(this) {
            val now = System.currentTimeMillis()
            if (now - lastBackPress <= 2000) {
                lastBackPress = 0L
                showExitDialog()
            } else {
                lastBackPress = now
                Toast.makeText(
                    this@FullScreenActivity,
                    R.string.ui_press_again_to_quit,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun showExitDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ui_quit_title)
            .setMessage(R.string.ui_quit_message)
            .setPositiveButton(R.string.ui_quit) { _, _ -> finishAffinity() }
            .setNegativeButton(R.string.ui_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

    /** B (Bleu) = open Setting from any screen (control plan §3). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_B) {
            if (this !is SettingsActivity) {
                startActivity(Intent(this, SettingsActivity::class.java))
                return true
            }
        }
        // Long-press progress ring (rule 13) for the remote: the
        // first Enter / DPAD_CENTER down starts the ring on the
        // focused row; the framework fires the row's long-click at
        // 500 ms. Key-up (or any other key) cancels it. Only rows
        // wired through LongPressRing.attach() are eligible.
        if (event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        ) {
            val focused = currentFocus
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                focused?.getTag(R.id.long_press_ring_attached) == true
            ) {
                LongPressRing.start(focused)
            } else if (event.action == KeyEvent.ACTION_UP) {
                focused?.let { LongPressRing.cancel(it) }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Toast "Non disponible ici" — once per session (rule 14). */
    protected fun deadButtonToast() {
        if (UiSession.deadButtonToastShown) return
        UiSession.deadButtonToastShown = true
        Toast.makeText(this, R.string.ui_not_available_here, Toast.LENGTH_SHORT).show()
    }

    /** Toast "microphone non disponible" — once per session (rule 15). */
    protected fun micToast() {
        if (UiSession.micToastShown) return
        UiSession.micToastShown = true
        Toast.makeText(this, R.string.ui_mic_not_available, Toast.LENGTH_SHORT).show()
    }
}
