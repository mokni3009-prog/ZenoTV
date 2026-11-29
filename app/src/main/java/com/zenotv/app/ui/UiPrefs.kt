package com.zenotv.app.ui

import android.content.Context
import com.zenotv.app.Prefs

/**
 * UI-owned preferences (UI_SPEC §3.12 + BUILD_SPEC §5).
 *
 * INTEGRATION (v1.0.0): this object is a thin alias over [Prefs] —
 * the single §35 store ("zeno_player_prefs"). It used to keep its
 * own file ("zeno_tv_ui_prefs") with its own copies of language /
 * engine mode / parental code / overscan / new-packages-visible, so
 * the UI and the PlayerController could disagree about the same
 * setting (two sources of truth). Now every §35 value lives in
 * exactly one place: [Prefs]. The API below is unchanged, so no
 * call site had to move; only [lastRailSection] still uses the UI
 * file, because it is pure UI navigation memory, not a §35 setting.
 *
 * Language: FR default, AR (RTL) / EN (LTR). Engine mode: DEFAULT
 * (ExoPlayer -> VLC -> mpv chain) / EXO / VLC / MPV. mpv is a real
 * engine in this build (EngineId.MPV) — selectable in Settings.
 */
object UiPrefs {

    const val LANG_FR = "fr"
    const val LANG_AR = "ar"
    const val LANG_EN = "en"

    const val ENGINE_DEFAULT = "DEFAULT"
    const val ENGINE_EXO = "EXO"
    const val ENGINE_VLC = "VLC"
    const val ENGINE_MPV = "MPV"

    var language: String
        get() = Prefs.language
        set(v) { Prefs.language = v }

    /** Overscan correction: 0 / 2.5 / 5 (%). Default 5 (rule 18). */
    var overscanPct: Float
        get() = Prefs.overscanPercent
        set(v) { Prefs.overscanPercent = v }

    var engineMode: String
        get() = when (Prefs.engineMode) {
            Prefs.EngineMode.EXO -> ENGINE_EXO
            Prefs.EngineMode.VLC -> ENGINE_VLC
            Prefs.EngineMode.MPV -> ENGINE_MPV
            Prefs.EngineMode.DEFAULT -> ENGINE_DEFAULT
        }
        set(v) {
            Prefs.engineMode = when (v) {
                ENGINE_EXO -> Prefs.EngineMode.EXO
                ENGINE_VLC -> Prefs.EngineMode.VLC
                ENGINE_MPV -> Prefs.EngineMode.MPV
                else -> Prefs.EngineMode.DEFAULT
            }
        }

    /** Parental code (4 digits). Kept when the lock is disabled. */
    var parentalCode: String
        get() = Prefs.parentalCode
        set(v) { Prefs.parentalCode = v }

    var parentalEnabled: Boolean
        get() = Prefs.parentalEnabled
        set(v) { Prefs.parentalEnabled = v }

    /** New provider packages stay visible (default ON). */
    var newPackagesVisible: Boolean
        get() = Prefs.newPackagesVisible
        set(v) { Prefs.newPackagesVisible = v }

    // --- UI-only navigation memory (not a §35 setting) ---
    private const val NAME = "zeno_tv_ui_prefs"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Last selected rail section, for focus memory across screens. */
    var lastRailSection: String
        get() = prefs(appContext()).getString("last_rail", "live") ?: "live"
        set(v) = prefs(appContext()).edit().putString("last_rail", v).apply()

    private var ctx: Context? = null
    fun init(context: Context) {
        ctx = context.applicationContext
        Prefs.init(context)
    }
    private fun appContext(): Context = ctx ?: com.zenotv.app.ZenoTvApp.instance
}

/** In-memory session state only (never persisted, never leaves the device). */
object UiSession {
    var currentChannelId: String? = null
    var previousChannelId: String? = null
    var currentChannelTitle: String? = null
    /** Toast "Non disponible ici" — once per session (rule 14). */
    var deadButtonToastShown = false
    /** Toast "microphone non disponible" — once per session (rule 15). */
    var micToastShown = false
    var lastZapMs = 0L
    var lastHeavyActionMs = 0L

    /** 300ms throttle for heavy actions (rule 20). */
    fun heavyActionAllowed(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastHeavyActionMs < 300) return false
        lastHeavyActionMs = now
        return true
    }
}
