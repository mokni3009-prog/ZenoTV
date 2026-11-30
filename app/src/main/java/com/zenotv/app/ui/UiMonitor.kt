package com.zenotv.app.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.zenotv.app.R
import com.zenotv.app.report.ErrorReporter
import kotlin.math.abs

/**
 * Continuous UI monitor (v1.0.2, coach's order 2026-11-30).
 *
 * While the app runs, it watches — moment by moment, on every
 * screen — the side rail (collapse / expand) and the buttons, and
 * it verifies that every button actually HAS a function. A fault
 * is recorded and reported (local queue + send on the next start,
 * like every report); nothing is ever shown to the user.
 *
 * What it checks:
 *  - RAIL: the width the screen asked for (62dp icons-only in list
 *    screens, 168dp where the full rail belongs) and the labels
 *    (hidden when collapsed). A rail that stays expanded in a list
 *    screen is the v1.0.1 bug — this is the detector for it.
 *    A transient expand (rail item focused / hovered) is
 *    legitimate and is never reported; a mid-animation width is
 *    skipped and re-checked on the next resume.
 *  - BUTTONS: every registered button of the resumed screen must
 *    exist in the layout AND have a click or long-click listener.
 *    A button with no listener can do nothing when pressed — that
 *    is the "dead button" fault. (A listener that runs but is a
 *    no-op by design — e.g. pressing the already-active rail
 *    section — is not an error; a listener that THROWS is caught
 *    by the global crash handler instead.)
 *
 * Privacy: activity simple names, view ids, dp widths and fault
 * codes only — never a title, a URL or any user text. All values
 * pass [CrashScrubber] by construction.
 *
 * Wiring: registered once in [com.zenotv.app.ZenoTvApp.onCreate]
 * (ActivityLifecycleCallbacks — every resume re-verifies the
 * screen), plus [SideRail.bind] records the mode each screen asked
 * for and verifies it right after binding.
 */
object UiMonitor : Application.ActivityLifecycleCallbacks {

    /** Same values as [SideRail]: collapsed 62dp, expanded 168dp. */
    const val COLLAPSED_DP = 62
    const val EXPANDED_DP = 168

    /** Delay after bind / resume: longer than the 380 ms rail
     *  animation, so the width has settled when it is measured. */
    private const val VERIFY_DELAY_MS = 600L

    /** True once [start] ran (Application.onCreate). */
    @Volatile
    var started: Boolean = false
        private set

    /** Last rail verification (for the self-test screen). */
    @Volatile
    var lastRailCheck: RailCheck? = null
        private set

    /** Last button verification (for the self-test screen). */
    @Volatile
    var lastButtonCheck: ButtonCheck? = null
        private set

    data class RailCheck(
        val activity: String,
        val expectedDp: Int,
        val actualDp: Int,
        val labelsVisible: Boolean,
        val ok: Boolean,
        val atMs: Long
    )

    data class ButtonCheck(
        val activity: String,
        val checked: Int,
        val faults: List<String>,
        val atMs: Long
    )

    /** The mode each screen asked [SideRail.bind] for. */
    private val railModes = mutableMapOf<String, Boolean>()

    /** Last reported rail signature per activity (dedup: the same
     *  fault is reported once, not on every resume). */
    private val reportedRail = mutableMapOf<String, String>()

    /** Last reported button faults per activity (same dedup). */
    private val reportedButtons = mutableMapOf<String, Set<String>>()

    /** Buttons that must exist and have a listener, per screen.
     *  (The rail items are verified through [SideRail.bind];
     *  Live TV has no other static buttons.) */
    private val EXPECTED_BUTTONS: Map<String, IntArray> = mapOf(
        "PlayerActivity" to intArrayOf(
            R.id.btnPlayPause, R.id.btnBigPlay, R.id.btnBack10,
            R.id.btnFwd10, R.id.btnPrevChan, R.id.btnZapMinus,
            R.id.btnZapPlus, R.id.btnSpeed, R.id.btnSubtitles,
            R.id.btnAudio, R.id.btnVol, R.id.btnFav, R.id.btnLock,
            R.id.btnUnlock, R.id.btnQuit
        ),
        "AddListActivity" to intArrayOf(
            R.id.btnAddList, R.id.btnChooseFile, R.id.btnPaste
        ),
        "VodActivity" to intArrayOf(
            R.id.btnPlay, R.id.btnDetails, R.id.btnFavorite
        ),
        "SettingsActivity" to intArrayOf(
            R.id.btnChangeList, R.id.btnCheckUpdate,
            R.id.btnEngineDefault, R.id.btnEngineExo,
            R.id.btnEngineVlc, R.id.btnEngineMpv,
            R.id.btnLangFr, R.id.btnLangEn, R.id.btnLangAr,
            R.id.btnSelfTest, R.id.btnDnsCloudflare,
            R.id.btnDnsGoogle, R.id.btnRemoteGuide,
            R.id.btnParentalCode, R.id.btnOverscan0,
            R.id.btnOverscan5, R.id.btnOverscan25
        )
    )

    private val RAIL_LABEL_IDS = intArrayOf(
        R.id.railLiveLabel, R.id.railMoviesLabel, R.id.railSeriesLabel,
        R.id.railFavoriLabel, R.id.railSettingLabel, R.id.railProfileLabel
    )

    /** Call once from Application.onCreate, after registering. */
    fun start() {
        started = true
    }

    /** [SideRail.bind] records the mode the screen asked for. */
    fun noteRailMode(activity: Activity, collapsed: Boolean) {
        railModes[activity.javaClass.simpleName] = collapsed
    }

    /** Verify the rail of [activity] right after [SideRail.bind]. */
    fun verifyRailNow(activity: Activity, collapsed: Boolean) {
        noteRailMode(activity, collapsed)
        activity.window?.decorView?.postDelayed(
            { checkRail(activity, collapsed) }, VERIFY_DELAY_MS
        )
    }

    // --------------------------------------------------------------
    // ActivityLifecycleCallbacks — the continuous part: every resume
    // re-verifies the screen (rail + buttons), for as long as the
    // app runs. Only onActivityResumed does work.
    // --------------------------------------------------------------

    override fun onActivityResumed(activity: Activity) {
        activity.window?.decorView?.postDelayed(
            { verifyActivity(activity) }, VERIFY_DELAY_MS
        )
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    private fun verifyActivity(activity: Activity) {
        // The monitor is a diagnostic tool: it must NEVER crash the
        // app itself. Any failure here (an API-level method, a
        // missing view, anything) is swallowed — the worst outcome
        // is a missed check, never a crash. (2026-11-30: an
        // unguarded API 29 call in checkButtons crashed every
        // Settings open on the coach's API 28 phone.)
        try {
            val name = activity.javaClass.simpleName
            railModes[name]?.let { checkRail(activity, it) }
            EXPECTED_BUTTONS[name]?.let { checkButtons(activity, it) }
        } catch (_: Throwable) {
        }
    }

    // --------------------------------------------------------------
    // Rail
    // --------------------------------------------------------------

    private fun checkRail(activity: Activity, collapsed: Boolean) {
        // Armor: the monitor must never crash the app (see verifyActivity).
        try {
        val name = activity.javaClass.simpleName
        val rail = activity.findViewById<View>(R.id.sideRail) ?: return
        if (rail.width == 0) return // not laid out yet — next resume
        // Transient expand is legitimate: a rail item focused (or
        // hovered) expands the rail on purpose — never a fault.
        // Focus stays put during a hover-expand, so a mid-animation
        // width (between the two rest widths) is skipped too.
        val focus = activity.currentFocus
        if (focus != null && isDescendantOf(focus, rail)) return
        val density = activity.resources.displayMetrics.density
        val actualDp = (rail.width / density).toInt()
        if (actualDp > COLLAPSED_DP + 1 && actualDp < EXPANDED_DP - 1) return
        val expectedDp = if (collapsed) COLLAPSED_DP else EXPANDED_DP
        // Collapsed: EVERY label GONE. Expanded: EVERY label VISIBLE.
        // A mixed state is a fault either way.
        val labelsHidden = RAIL_LABEL_IDS.all { id ->
            activity.findViewById<TextView>(id)?.visibility == View.GONE
        }
        val labelsShown = RAIL_LABEL_IDS.all { id ->
            activity.findViewById<TextView>(id)?.visibility == View.VISIBLE
        }
        val labelsVisible = !labelsHidden
        val ok = abs(actualDp - expectedDp) <= 1 &&
            if (collapsed) labelsHidden else labelsShown
        lastRailCheck = RailCheck(
            name, expectedDp, actualDp, labelsVisible, ok,
            System.currentTimeMillis()
        )
        if (!ok) {
            val sig = "$expectedDp/$actualDp/$labelsVisible"
            if (reportedRail[name] != sig) {
                reportedRail[name] = sig
                ErrorReporter.reportUiRail(
                    activity.applicationContext, name,
                    expectedDp, actualDp, labelsVisible
                )
            }
        }
        } catch (_: Throwable) {
        }
    }

    private fun isDescendantOf(view: View, parent: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v == parent) return true
            v = v.parent as? View
        }
        return false
    }

    // --------------------------------------------------------------
    // Buttons
    // --------------------------------------------------------------

    /**
     * Long-click listener probe that works on every API level.
     * `View.hasOnLongClickListeners()` exists only from API 29 —
     * calling it on API 28 (the coach's phone, Android 9) throws
     * NoSuchMethodError and crashed the app 600 ms after every
     * Settings open (v1.0.3, three identical crash reports
     * 2026-11-30: the hidden btnCheckUpdate has no click listener,
     * so the unguarded call ran). On API 29+ the real query runs;
     * below that, `isLongClickable` is the exact equivalent —
     * `setOnLongClickListener` sets the LONG_CLICKABLE flag.
     */
    private fun hasLongClickListener(view: View): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= 29) {
            view.hasOnLongClickListeners()
        } else {
            view.isLongClickable
        }
    }

    private fun checkButtons(activity: Activity, ids: IntArray) {
        val name = activity.javaClass.simpleName
        val faults = mutableListOf<String>()
        for (id in ids) {
            val entryName = try {
                activity.resources.getResourceEntryName(id)
            } catch (_: Exception) {
                "view_$id"
            }
            val view = activity.findViewById<View>(id)
            if (view == null) {
                faults += "$entryName:absent"
            } else if (view.visibility != View.VISIBLE) {
                // Hidden views (e.g. Settings' btnCheckUpdate, kept
                // GONE for the self-test's existence checks) cannot
                // be pressed — they are not dead buttons. Skip them
                // instead of querying listeners on them.
                continue
            } else if (!view.hasOnClickListeners() && !hasLongClickListener(view)) {
                // No listener at all: pressing it can do nothing.
                // (btnUnlock works by long-click — that counts.)
                faults += "$entryName:no-handler"
            }
        }
        lastButtonCheck = ButtonCheck(
            name, ids.size, faults.toList(), System.currentTimeMillis()
        )
        if (faults.isNotEmpty()) {
            val set = faults.toSet()
            if (reportedButtons[name] != set) {
                reportedButtons[name] = set
                ErrorReporter.reportUiButton(
                    activity.applicationContext, name,
                    faults.joinToString(",")
                )
            }
        }
    }
}
