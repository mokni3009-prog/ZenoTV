package com.zenotv.app

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

/**
 * Single preferences store for Zeno TV (v1.0.0).
 * All defaults match BUILD_SPEC §5 / plan §35. Everything ON
 * except the optional network features, which are off by default
 * (privacy first). Existing keys are never renamed: already
 * installed versions keep their settings.
 */
object Prefs {

    private const val NAME = "zeno_player_prefs"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    private fun bool(key: String, def: Boolean) = prefs.getBoolean(key, def)
    private fun setBool(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()
    private fun str(key: String, def: String) = prefs.getString(key, def) ?: def
    private fun setStr(key: String, v: String) = prefs.edit().putString(key, v).apply()
    private fun int(key: String, def: Int) = prefs.getInt(key, def)
    private fun setInt(key: String, v: Int) = prefs.edit().putInt(key, v).apply()

    /** T-130: the whole settings map (for the user backup). Keys are
     *  the raw preference keys; values are String / Int / Long /
     *  Float / Boolean / Set<String>. The parental code travels as
     *  its salt:hash — never plaintext. */
    fun snapshotAll(): Map<String, Any?> = prefs.all.toMap()

    /** T-130: write a snapshot back (see [snapshotAll]). Unknown or
     *  mistyped values are skipped, never crash. */
    fun restoreAll(values: Map<String, Any?>) {
        val edit = prefs.edit()
        for ((key, v) in values) {
            when (v) {
                is String -> edit.putString(key, v)
                is Int -> edit.putInt(key, v)
                is Long -> edit.putLong(key, v)
                is Float -> edit.putFloat(key, v)
                is Boolean -> edit.putBoolean(key, v)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    edit.putStringSet(key, v as Set<String>)
                }
                else -> {
                    // Numbers arrive from JSON as Int/Long/Double —
                    // a Double is stored as its Float value.
                    if (v is Double) edit.putFloat(key, v.toFloat())
                }
            }
        }
        edit.apply()
    }

    /** T-135: per-action remote-shortcut override (a KeyEvent
     *  keyCode; 0 = the action's default key). Stored under
     *  `remote_key_<ACTION>`. The assignment UI (a rebind screen)
     *  waits for a coach decision — this is the keys-only layer. */
    fun remoteKeyOverride(action: String): Int = prefs.getInt("remote_key_$action", 0)
    fun setRemoteKeyOverride(action: String, keyCode: Int) =
        prefs.edit().putInt("remote_key_$action", keyCode).apply()

    // --- Playback engine (§35: 4 choices, default = "Par défaut") ---
    /** Stored value: "auto" (default) / "exo" / "vlc" / "mpv". */
    var defaultEngine: String
        get() = str("default_engine", "auto")
        set(v) = setStr("default_engine", v)

    enum class EngineMode { DEFAULT, EXO, VLC, MPV }

    /** Typed view of [defaultEngine]. Applies from the next playback. */
    var engineMode: EngineMode
        get() = when (defaultEngine) {
            "exo" -> EngineMode.EXO
            "vlc" -> EngineMode.VLC
            "mpv" -> EngineMode.MPV
            else -> EngineMode.DEFAULT
        }
        set(v) {
            defaultEngine = when (v) {
                EngineMode.EXO -> "exo"
                EngineMode.VLC -> "vlc"
                EngineMode.MPV -> "mpv"
                EngineMode.DEFAULT -> "auto"
            }
        }

    var auraEnabled: Boolean
        get() = bool("aura", true)
        set(v) = setBool("aura", v)

    var gesturesEnabled: Boolean
        get() = bool("gestures", true)
        set(v) = setBool("gestures", v)

    var autoResume: Boolean
        get() = bool("auto_resume", true)
        set(v) = setBool("auto_resume", v)

    var skipIntro: Boolean
        get() = bool("skip_intro", true)
        set(v) = setBool("skip_intro", v)

    var skipOutro: Boolean
        get() = bool("skip_outro", true)
        set(v) = setBool("skip_outro", v)

    var autoNextEpisode: Boolean
        get() = bool("auto_next", true)
        set(v) = setBool("auto_next", v)

    /** Playback speed, 0.25–4x with pitch correction (§35). */
    var playbackSpeed: Float
        get() = prefs.getFloat("playback_speed", 1f)
        set(v) = prefs.edit()
            .putFloat("playback_speed", v.coerceIn(0.25f, 4f)).apply()

    // --- Language (§35: Arabic / French / English, French default) ---
    /** "fr" (default) / "ar" / "en". Arabic is RTL, French/English LTR. */
    var language: String
        get() = str("language", "fr")
        set(v) = setStr("language", v)

    val appLocale: Locale
        get() = when (language) {
            "ar" -> Locale("ar")
            "en" -> Locale.ENGLISH
            else -> Locale.FRENCH
        }

    // --- Network ---
    /** Selected DNS provider (plan 12-ج): "google" (default — coach's
     *  order 2026-11-30) or "cloudflare". Read at every lookup, so a
     *  switch in Settings applies to the next request without a
     *  restart. A user who stored "cloudflare" explicitly keeps it —
     *  only the default changed. */
    var dnsProvider: String
        get() = str("dns_provider", "google")
        set(v) = setStr("dns_provider", v)

    /** First-launch storage onboarding shown (rule 12-د). */
    var storageOnboardingDone: Boolean
        get() = bool("storage_onboarding_done", false)
        set(v) = setBool("storage_onboarding_done", v)

    /** Last database backup time (ms since epoch). */
    var lastDbBackupMs: Long
        get() = prefs.getLong("last_db_backup_ms", 0L)
        set(v) = prefs.edit().putLong("last_db_backup_ms", v).apply()

    // --- Buffer & live (§35) ---
    /** Buffer level: "safe" (default) / "balanced" / "low_latency". */
    var bufferLevel: String
        get() = str("buffer_level", "safe")
        set(v) = setStr("buffer_level", v)

    /** Live edge offset in seconds, 5–15 (§35). */
    var liveOffsetSec: Int
        get() = int("live_offset_sec", 10)
        set(v) = setInt("live_offset_sec", v.coerceIn(5, 15))

    // --- Subtitles (§35) ---
    var subtitlesAutoDownload: Boolean
        get() = bool("subs_autodownload", false)
        set(v) = setBool("subs_autodownload", v)

    /** Alias used by Settings (same key as subtitlesAutoDownload). */
    var subtitleDownload: Boolean
        get() = subtitlesAutoDownload
        set(v) { subtitlesAutoDownload = v }

    /** ASS/SSA formatting support (on by default). */
    var subtitleAssEnabled: Boolean
        get() = bool("subtitle_ass_enabled", true)
        set(v) = setBool("subtitle_ass_enabled", v)

    /** Two subtitles at once. */
    var dualSubtitles: Boolean
        get() = bool("dual_subtitles", false)
        set(v) = setBool("dual_subtitles", v)

    /** Subtitle sync offset in milliseconds (positive = subtitles later). */
    var subtitleSyncMs: Int
        get() = int("subtitle_sync_ms", 0)
        set(v) = setInt("subtitle_sync_ms", v)

    // --- Audio (§35) ---
    var volumeBoost: Boolean
        get() = bool("volume_boost", false)
        set(v) = setBool("volume_boost", v)

    /** Volume boost ceiling in percent, 100–200 (default 200). */
    var volumeBoostMaxPercent: Int
        get() = int("volume_boost_max_percent", 200)
        set(v) = setInt("volume_boost_max_percent", v.coerceIn(100, 200))

    var nightMode: Boolean
        get() = bool("night_mode", false)
        set(v) = setBool("night_mode", v)

    var audioPassthrough: Boolean
        get() = bool("audio_passthrough", true)
        set(v) = setBool("audio_passthrough", v)

    /** Audio delay in milliseconds (lip-sync). */
    var audioDelayMs: Int
        get() = int("audio_delay_ms", 0)
        set(v) = setInt("audio_delay_ms", v)

    /** Extra delay compensating Bluetooth audio latency, in ms. */
    var bluetoothDelayMs: Int
        get() = int("bluetooth_delay_ms", 0)
        set(v) = setInt("bluetooth_delay_ms", v)

    var equalizerEnabled: Boolean
        get() = bool("equalizer_enabled", false)
        set(v) = setBool("equalizer_enabled", v)

    /** 10-band equalizer levels in dB, stored as a comma-separated string. */
    var eqBands: FloatArray
        get() {
            val raw = prefs.getString("eq_bands", null) ?: return FloatArray(10)
            val parts = raw.split(',').mapNotNull { it.toFloatOrNull() }
            return if (parts.size == 10) parts.toFloatArray() else FloatArray(10)
        }
        set(v) = prefs.edit()
            .putString("eq_bands", v.joinToString(",")).apply()

    // --- Parental code (§41) ---
    // T3 (Worker E — OwnTV pattern, logic only): the code is NEVER
    // stored in plain text. Stored form is `salt:hash` — a random
    // 8-byte hex salt + the SHA-256 hex of (salt + code), under the
    // SAME key `parental_code` (no new key, no Room migration).
    // A legacy plain 4-digit value is migrated automatically to
    // the hashed form on first read — the user is never asked to
    // re-enter the code. The code never appears in any log or
    // report. The old `var parentalCode` plain-text accessor is
    // gone on purpose: no reader may ever see the code again.
    private const val PARENTAL_KEY = "parental_code"

    private fun parentalStored(): String = str(PARENTAL_KEY, "")

    var parentalEnabled: Boolean
        get() = bool("parental_enabled", false)
        set(v) = setBool("parental_enabled", v)

    /**
     * SelfTest only: snapshot / restore the raw stored value
     * (hashed `salt:hash` or legacy plain). The code itself can
     * never be read back, so the test restores the exact stored
     * string instead of the code.
     */
    internal fun snapshotParentalStored(): String = parentalStored()
    internal fun restoreParentalStored(raw: String) {
        setStr(PARENTAL_KEY, raw)
    }

    /** True when a code is set (hashed form or legacy plain form). */
    fun isParentalCodeSet(): Boolean {
        migrateLegacyParentalCode()
        return parentalStored().isNotEmpty()
    }

    /** Constant-time check of [code] against the stored hash. */
    fun checkParentalCode(code: String): Boolean {
        migrateLegacyParentalCode()
        val stored = parentalStored()
        if (stored.isEmpty()) return false
        val parts = stored.split(":")
        if (parts.size != 2) return false
        val (salt, expectedHex) = parts
        val actualHex = sha256Hex(salt + code)
        return java.security.MessageDigest.isEqual(
            actualHex.toByteArray(Charsets.UTF_8),
            expectedHex.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Sets the code; returns false when it is not exactly 4 digits.
     * An empty string clears the code. `null` leaves it unchanged
     * (kept for callers that pass "no change").
     */
    fun setParentalCode(code: String?): Boolean {
        if (code == null) return true
        if (code.isEmpty()) {
            setStr(PARENTAL_KEY, "")
            return true
        }
        if (code.length != 4 || !code.all { it.isDigit() }) return false
        setStr(PARENTAL_KEY, hashParentalCode(code))
        return true
    }

    /** `salt:hash` for a fresh code (random 8-byte hex salt). */
    internal fun hashParentalCode(code: String): String {
        val saltBytes = ByteArray(8)
        java.security.SecureRandom().nextBytes(saltBytes)
        val salt = saltBytes.joinToString("") { "%02x".format(it) }
        return "$salt:${sha256Hex(salt + code)}"
    }

    /** SHA-256 hex of [input] (pure JDK, unit-testable). */
    internal fun sha256Hex(input: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Automatic migration of a legacy plain 4-digit value: a
     * stored value matching `^\d{4}$` (no `:`) is hashed in
     * place. Runs on every read, so any old install migrates
     * silently the first time the code is checked.
     */
    private fun migrateLegacyParentalCode() {
        val stored = parentalStored()
        if (stored.length == 4 && stored.all { it.isDigit() }) {
            setStr(PARENTAL_KEY, hashParentalCode(stored))
        }
    }

    // --- Throughput estimate (T-25, internal only, no UI) ---
    /** Last smoothed bandwidth estimate, bits per second (0 = none yet). */
    var savedBandwidthBps: Long
        get() = prefs.getLong("saved_bandwidth_bps", 0L)
        set(v) = prefs.edit().putLong("saved_bandwidth_bps", v).apply()

    // --- Provider packages (§41) ---
    /** New provider packages stay visible (on by default). */
    var newPackagesVisible: Boolean
        get() = bool("new_packages_visible", true)
        set(v) = setBool("new_packages_visible", v)

    // --- Screen (§35: overscan 0% / 2.5% / 5%, default 5%) ---
    var overscanPercent: Float
        get() = prefs.getFloat("overscan_percent", 5f)
        set(v) = prefs.edit()
            .putFloat("overscan_percent", v.coerceIn(0f, 5f)).apply()

    // --- Updates (§35: manual check + automatic periodic check) ---
    var updateCheckAuto: Boolean
        get() = bool("update_check_auto", true)
        set(v) = setBool("update_check_auto", v)

    // --- Competitive features (P0/P1, all OFF by default where they
    //     touch the network; ON where they are purely local) ---
    var castEnabled: Boolean
        get() = bool("cast_enabled", false)
        set(v) = setBool("cast_enabled", v)

    /** Crash reports are ON by default (opt-out in Settings) — like
     *  Zeno Play: a crash must reach صحبوش or it can never be
     *  fixed. Only errors and self-test results are ever sent,
     *  never any listening/watching data. */
    var errorReporting: Boolean
        get() = bool("error_reporting", true)
        set(v) = setBool("error_reporting", v)

    /** Alias for [errorReporting] (BUILD_SPEC §5 name). */
    var crashReportsEnabled: Boolean
        get() = errorReporting
        set(v) { errorReporting = v }

    var pipAuto: Boolean
        get() = bool("pip_auto", true)
        set(v) = setBool("pip_auto", v)

    var backgroundPlay: Boolean
        get() = bool("background_play", true)
        set(v) = setBool("background_play", v)

    var sleepTimerMinutes: Int
        get() = prefs.getInt("sleep_timer", 0)
        set(v) = prefs.edit().putInt("sleep_timer", v).apply()

    /** T-044: socket-only preconnect to neighbouring channels while
     *  zapping (max 2 s, silent failure). Opt-in, off by default. */
    var zapPreconnect: Boolean
        get() = bool("zap_preconnect", false)
        set(v) = setBool("zap_preconnect", v)

    var kidsLock: Boolean
        get() = bool("kids_lock", false)
        set(v) = setBool("kids_lock", v)

    // T-045/T-047 — learned buffer state, per network class (keyed
    // by the class name: FAST / LTE / SLOW). Runtime-learned, not a
    // user setting: the level grows one step on a stutter (3
    // rebuffers in 120 s, max 2) and shrinks one step after 5
    // consecutive clean runs of >= 120 s. Read by
    // StabilityManager.bufferProfile() at every startEngine().
    fun learnedBufferLevel(networkName: String): Int =
        int("learned_buffer_level_$networkName", 0).coerceIn(0, 2)

    fun setLearnedBufferLevel(networkName: String, level: Int) =
        setInt("learned_buffer_level_$networkName", level.coerceIn(0, 2))

    fun cleanBufferRuns(networkName: String): Int =
        int("clean_buffer_runs_$networkName", 0).coerceAtLeast(0)

    fun setCleanBufferRuns(networkName: String, runs: Int) =
        setInt("clean_buffer_runs_$networkName", runs.coerceAtLeast(0))

    /** OpenSubtitles API key (empty = subtitle download off). */
    var openSubtitlesKey: String
        get() = prefs.getString("opensubtitles_key", "") ?: ""
        set(v) = prefs.edit().putString("opensubtitles_key", v).apply()

    /** TMDb API key (empty = posters/metadata lookup off). */
    var tmdbKey: String
        get() = prefs.getString("tmdb_key", "") ?: ""
        set(v) = prefs.edit().putString("tmdb_key", v).apply()

    var traktToken: String
        get() = str("trakt_token", "")
        set(v) = setStr("trakt_token", v)
}
