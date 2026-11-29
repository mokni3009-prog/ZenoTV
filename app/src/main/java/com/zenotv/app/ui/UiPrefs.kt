package com.zenotv.app.ui

import android.content.Context

/**
 * UI-owned preferences (UI_SPEC §3.12 + BUILD_SPEC §5).
 * Stored in their own file on purpose: Prefs.kt belongs to another
 * owner and has no language / parental-code / overscan / engine-mode
 * fields. Playback itself still reads Prefs.defaultEngine — Settings
 * mirrors the engine choice there (see SettingsActivity).
 *
 * Language: FR default, AR (RTL) / EN (LTR). Engine mode: DEFAULT
 * (ExoPlayer -> VLC -> mpv chain) / EXO / VLC / MPV. NOTE (honest):
 * no mpv engine exists in this build (EngineId is EXO/VLC only), so
 * MPV is shown as "coming soon" and never silently remapped.
 */
object UiPrefs {
    private const val NAME = "zeno_tv_ui_prefs"

    const val LANG_FR = "fr"
    const val LANG_AR = "ar"
    const val LANG_EN = "en"

    const val ENGINE_DEFAULT = "DEFAULT"
    const val ENGINE_EXO = "EXO"
    const val ENGINE_VLC = "VLC"
    const val ENGINE_MPV = "MPV"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var language: String
        get() = prefs(appContext()).getString("language", LANG_FR) ?: LANG_FR
        set(v) = prefs(appContext()).edit().putString("language", v).apply()

    /** Overscan correction: 0 / 2.5 / 5 (%). Default 5 (rule 18). */
    var overscanPct: Float
        get() = prefs(appContext()).getFloat("overscan_pct", 5f)
        set(v) = prefs(appContext()).edit().putFloat("overscan_pct", v).apply()

    var engineMode: String
        get() = prefs(appContext()).getString("engine_mode", ENGINE_DEFAULT) ?: ENGINE_DEFAULT
        set(v) = prefs(appContext()).edit().putString("engine_mode", v).apply()

    /** Parental code (4 digits). Kept when the lock is disabled. */
    var parentalCode: String
        get() = prefs(appContext()).getString("parental_code", "") ?: ""
        set(v) = prefs(appContext()).edit().putString("parental_code", v).apply()

    var parentalEnabled: Boolean
        get() = prefs(appContext()).getBoolean("parental_enabled", false)
        set(v) = prefs(appContext()).edit().putBoolean("parental_enabled", v).apply()

    /** New provider packages stay visible (default ON). */
    var newPackagesVisible: Boolean
        get() = prefs(appContext()).getBoolean("new_packages_visible", true)
        set(v) = prefs(appContext()).edit().putBoolean("new_packages_visible", v).apply()

    /** Last selected rail section, for focus memory across screens. */
    var lastRailSection: String
        get() = prefs(appContext()).getString("last_rail", "live") ?: "live"
        set(v) = prefs(appContext()).edit().putString("last_rail", v).apply()

    private var ctx: Context? = null
    fun init(context: Context) { ctx = context.applicationContext }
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
