package com.zenotv.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Shared stability layer (plan §16, §21-26) — lives ABOVE PlayerController
 * and works identically with every engine. This is where most of the
 * 218 live-stability techniques live in practice:
 *
 *  - 3-layer recovery flow: (1) same engine, classified retry /
 *    segment skip / buffer retune / back-to-live-edge; (2) same engine,
 *    full re-prepare with a fresh session and re-resolved URL; (3)
 *    engine switch (plan §7) — and an alternate source/server before
 *    giving up.
 *  - ABR: highest variant ALWAYS (v1.0.2, coach's order 2026-11-30 —
 *    no downshift, no quality choice): the engines are forced to the
 *    best available rendition (QualityPolicy.allowAbrDownshift=false,
 *    VLC adaptive-logic=highest, mpv hls-bitrate=max, Exo
 *    forceHighestSupportedBitrate). Stability is retry / re-prepare /
 *    engine switch — never a quality step-down.
 *  - Watchdog: playback-progress heartbeat — silence while Playing
 *    means a freeze, and feeds the recovery layers (plan §13).
 *  - Network profiles: buffer durations per network class
 *    (5G/fast Wi-Fi, LTE, 3G/metered), reset on network-type change.
 *  - Live edge: target offset 5-15 s (stability before latency),
 *    catch-up speed 1.02-1.04x.
 *
 * Techniques that are server/panel/origin-side, ingest-only (RTMP/SRT
 * ingest) or future protocols (MoQ/HESP/WebRTC) are
 * recorded in the plan as "does not apply to the player" (§24) and are
 * NOT implemented here — the player benefits from them only when the
 * provider supplies them.
 */
class StabilityManager(private val context: Context) {

    enum class NetworkClass { FAST, LTE, SLOW, OFFLINE }

    data class BufferProfile(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val forPlaybackMs: Int,
        val forPlaybackAfterRebufferMs: Int,
        val liveTargetOffsetMs: Int
    )

    companion object {
        val PROFILES = mapOf(
            NetworkClass.FAST to BufferProfile(15_000, 60_000, 2_500, 5_000, 10_000),
            NetworkClass.LTE to BufferProfile(20_000, 90_000, 3_000, 6_000, 12_000),
            NetworkClass.SLOW to BufferProfile(30_000, 120_000, 5_000, 10_000, 15_000),
            NetworkClass.OFFLINE to BufferProfile(15_000, 60_000, 2_500, 5_000, 10_000)
        )

        /** Live catch-up window (technique 20). */
        const val LIVE_CATCHUP_MIN = 1.02f
        const val LIVE_CATCHUP_MAX = 1.04f

        /** Freeze detection: no position movement while Playing. */
        const val WATCHDOG_FREEZE_MS = 8_000L
        /** Prepare timeout: no event at all after prepare. */
        const val PREPARE_TIMEOUT_MS = 20_000L
        /** Silent reconnect: retries before the user sees anything. */
        const val MAX_SILENT_RETRIES = 3
        /** Backoff between silent retries (ms), doubled each time. */
        const val RETRY_BACKOFF_BASE_MS = 1_000L

        /** T-039 — protocol timeouts (SwiftTV N-02): UDP/RTSP/RTP
         *  need longer to produce tracks / a first frame than HTTP.
         *  no-track 5.5 s (HTTP) / 7.5 s (UDP/RTSP/RTP); first frame
         *  9.5 s (HTTP) / 12 s (UDP/RTSP/RTP). These supersede the
         *  flat 8 s values of T-07/T-017. */
        const val NO_TRACK_TIMEOUT_HTTP_MS = 5_500L
        const val NO_TRACK_TIMEOUT_STREAM_MS = 7_500L
        const val FIRST_FRAME_TIMEOUT_HTTP_MS = 9_500L
        const val FIRST_FRAME_TIMEOUT_STREAM_MS = 12_000L

        /** True for the slow-start streaming protocols (T-039). */
        fun isSlowStartProtocol(uri: String): Boolean {
            val scheme = uri.substringBefore("://").lowercase()
            return scheme == "rtsp" || scheme == "rtp" || scheme == "udp"
        }

        /** T-039: how long to wait for tracks before NoVideo. */
        fun noTrackTimeoutMs(uri: String): Long =
            if (isSlowStartProtocol(uri)) NO_TRACK_TIMEOUT_STREAM_MS
            else NO_TRACK_TIMEOUT_HTTP_MS

        /** T-039: how long to wait for the first frame. */
        fun firstFrameTimeoutMs(uri: String): Long =
            if (isSlowStartProtocol(uri)) FIRST_FRAME_TIMEOUT_STREAM_MS
            else FIRST_FRAME_TIMEOUT_HTTP_MS

        /** T-045 — learned buffer: +2 s start / +4 s resume per
         *  level, max 2 levels. A clean run is >= 120 s of
         *  sustained play with no rebuffer; 5 in a row shrink one
         *  level. */
        const val LEARNED_BUFFER_MAX_LEVEL = 2
        const val LEARNED_BUFFER_START_STEP_MS = 2_000
        const val LEARNED_BUFFER_RESUME_STEP_MS = 4_000
        const val CLEAN_RUN_MIN_MS = 120_000L
        const val CLEAN_RUNS_TO_SHRINK = 5

        private const val TAG = "StabilityManager"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _networkClass = MutableStateFlow(NetworkClass.FAST)
    val networkClass: StateFlow<NetworkClass> = _networkClass

    // The one watchdog coroutine (v1.0.4): startWatchdog used to
    // launch a new coroutine on every play() with no stored Job and
    // no cancel — they accumulated forever, even after stop/release.
    private var watchdogJob: Job? = null

    /** The engine that won for this channel during this session (§16). */
    var stickyEngine: EngineId? = null
        private set

    /** Last throughput measured by a preload (technique 2): the shared
     *  bandwidth estimate VLC/mpv use, since neither exposes a
     *  precise meter of its own. Null = never measured yet. */
    @Volatile
    var lastMeasuredMbps: Double? = null
        private set

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val preloadJobs = mutableListOf<Job>()

    /** Warm-up client: the app's own HTTP client (VLC User-Agent +
     *  selected DNS, plan 12-ب/12-ج) — the same identity ExoPlayer
     *  uses, so the warm-up resolves exactly what playback will. */
    private val warmupHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DnsConfig.currentDns)
            .addInterceptor(VlcUserAgent.userAgentInterceptor())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Preload / warm-up for fast zapping (technique 15, PreloadManager
     * N+1/N-1): fires a small ranged GET (first 256 KiB) at each URL.
     * HONEST SCOPE: this warms DNS + TCP/TLS and samples throughput —
     * it does NOT prefill an engine's buffer (each engine owns its own
     * network stack and cache), and it never pre-loads a second engine.
     * A slow/failing warm-up is swallowed silently: playback never
     * depends on it.
     */
    fun preload(urls: List<String>) {
        for (url in urls) {
            if (!url.startsWith("http")) continue
            val job = scope.launch(Dispatchers.IO) {
                try {
                    val started = System.currentTimeMillis()
                    val req = Request.Builder()
                        .url(url)
                        .header("Range", "bytes=0-262143")
                        .build()
                    warmupHttp.newCall(req).execute().use { resp ->
                        val bytes = resp.body?.bytes()?.size ?: 0
                        val elapsedMs =
                            (System.currentTimeMillis() - started).coerceAtLeast(1)
                        if (bytes > 0) {
                            lastMeasuredMbps =
                                bytes * 8.0 / elapsedMs / 1000.0
                        }
                    }
                } catch (_: Exception) {
                    // Warm-up is best-effort by design.
                }
            }
            // A finished job leaves the list (v1.0.4: completed jobs
            // used to stay in preloadJobs forever, growing the list
            // and being re-cancelled pointlessly on every stop()).
            job.invokeOnCompletion { preloadJobs.remove(job) }
            preloadJobs += job
        }
    }

    fun cancelPreloads() {
        preloadJobs.forEach { it.cancel() }
        preloadJobs.clear()
    }

    /**
     * Begin listening for connectivity changes. Idempotent — a
     * second call is a no-op (v1.0.4: without the guard, a start()
     * on every play() would have registered the callback many times
     * over, and an uncaught register failure would have crashed the
     * player).
     */
    fun start() {
        if (networkCallback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateClass(cm)
            override fun onLost(network: Network) {
                _networkClass.value = NetworkClass.OFFLINE
            }
            override fun onCapabilitiesChanged(
                network: Network, caps: NetworkCapabilities
            ) = updateClass(cm)
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(request, cb)
            updateClass(cm)
        } catch (e: Exception) {
            Log.w(TAG, "NetworkCallback registration failed", e)
            networkCallback = null
        }
    }

    fun stop() {
        cancelPreloads()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    private fun updateClass(cm: ConnectivityManager) {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val next = when {
            caps == null -> NetworkClass.OFFLINE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkClass.FAST
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkClass.LTE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkClass.FAST
            else -> NetworkClass.SLOW
        }
        // Reset bandwidth estimation on network-type change (technique 12).
        if (next != _networkClass.value) {
            _networkClass.value = next
        }
    }

    /**
     * v1.0.5 (R-03, plan §22 technique 124): the max buffer scales
     * with the device's RAM. On a device with under 2 GB total RAM
     * the max buffer is halved, so the player never reserves a
     * 120 s buffer the device cannot afford. All three engines get
     * the scaled profile through PlayerController.setBufferProfile.
     */
    private val totalMemBytes: Long by lazy {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem
        } catch (_: Throwable) {
            0L
        }
    }

    /** Total device RAM in bytes (0 = unknown). T-21 tiers read it. */
    fun totalMemBytes(): Long = totalMemBytes

    private val lowRamScale: Float by lazy {
        if (totalMemBytes > 0 && totalMemBytes < 2L * 1024 * 1024 * 1024) 0.5f else 1f
    }

    /** T-21 / preload gate: true on a low-RAM device (< 2 GB). */
    fun isLowRam(): Boolean = lowRamScale < 1f

    /** T-21: set by the controller's onTrimMemory hook when the
     *  system reports TRIM_MEMORY_RUNNING_CRITICAL — the next
     *  buffer profile shrinks to the 24 MiB floor until the next
     *  prepare rebuilds the normal profile. */
    @Volatile
    private var criticalMemoryPressure = false

    fun onTrimMemoryCritical() {
        criticalMemoryPressure = true
    }

    fun clearMemoryPressure() {
        criticalMemoryPressure = false
    }

    fun bufferProfile(): BufferProfile {
        val base = PROFILES[_networkClass.value] ?: PROFILES.getValue(NetworkClass.FAST)
        // T-045: learned growth (+2 s start / +4 s resume per level,
        // max 2) — applied to the base profile, before the memory
        // adjustments below; the next play reads the new level.
        val level = Prefs.learnedBufferLevel(_networkClass.value.name)
        val grown = if (level > 0) base.copy(
            minBufferMs = base.minBufferMs + LEARNED_BUFFER_START_STEP_MS * level,
            forPlaybackAfterRebufferMs = base.forPlaybackAfterRebufferMs +
                LEARNED_BUFFER_RESUME_STEP_MS * level
        ) else base
        if (criticalMemoryPressure) {
            // T-21 emergency shrink: 24 MiB worth of buffer — the
            // smallest profile that still plays — until the next
            // prepare (which clears the pressure, see
            // PlayerController.startEngine).
            return grown.copy(
                minBufferMs = minOf(grown.minBufferMs, 8_000),
                maxBufferMs = 24_000,
                forPlaybackMs = minOf(grown.forPlaybackMs, 2_000),
                forPlaybackAfterRebufferMs = minOf(
                    grown.forPlaybackAfterRebufferMs, 3_000
                )
            )
        }
        if (lowRamScale >= 1f) return grown
        return grown.copy(
            maxBufferMs = (grown.maxBufferMs * lowRamScale).toInt().coerceAtLeast(15_000)
        )
    }

    /** T-047: a stutter (3 rebuffers in 120 s) grows the learned
     *  buffer one level (max 2) for this network class and resets
     *  the clean-run counter. Applies from the NEXT play. */
    fun recordStutter() {
        val net = _networkClass.value.name
        val level = (Prefs.learnedBufferLevel(net) + 1)
            .coerceAtMost(LEARNED_BUFFER_MAX_LEVEL)
        Prefs.setLearnedBufferLevel(net, level)
        Prefs.setCleanBufferRuns(net, 0)
        Log.i(TAG, "Learned buffer grew to level $level on $net (stutter)")
    }

    /** T-045: a clean run (>= 120 s, no rebuffer) counts toward
     *  shrinking the learned buffer — 5 in a row drop one level. */
    fun recordCleanRun(playedMs: Long) {
        if (playedMs < CLEAN_RUN_MIN_MS) return
        val net = _networkClass.value.name
        val runs = Prefs.cleanBufferRuns(net) + 1
        if (runs >= CLEAN_RUNS_TO_SHRINK) {
            val level = (Prefs.learnedBufferLevel(net) - 1).coerceAtLeast(0)
            Prefs.setLearnedBufferLevel(net, level)
            Prefs.setCleanBufferRuns(net, 0)
            Log.i(TAG, "Learned buffer shrank to level $level on $net " +
                "($CLEAN_RUNS_TO_SHRINK clean runs)")
        } else {
            Prefs.setCleanBufferRuns(net, runs)
        }
    }

    // NOTE (plan §34): the silent-retry budget, the backoff and the
    // switch-once rule used to live here (noteSilentRetry /
    // resetRetries / backoffMs). They now belong to StabilityCoordinator,
    // the single arbitration owner — this class keeps the network
    // profiles, the watchdog and the sticky engine only. The budget
    // constants above (MAX_SILENT_RETRIES, RETRY_BACKOFF_BASE_MS) are
    // still read by the coordinator.

    fun markEngineWin(engine: EngineId) {
        stickyEngine = engine
    }

    fun clearStickyEngine() {
        stickyEngine = null
    }

    /**
     * Watchdog (plan §13): watches the playback-progress heartbeat.
     * Calls [onFreeze] when the position has not moved for
     * WATCHDOG_FREEZE_MS while the state is Playing. Only ONE
     * watchdog runs at a time — a previous one is cancelled first
     * (v1.0.4: every play() used to launch another one, forever).
     */
    fun startWatchdog(
        isPlaying: () -> Boolean,
        positionMs: () -> Long,
        onFreeze: () -> Unit
    ) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var lastPos = -1L
            var lastMoveAt = System.currentTimeMillis()
            while (isActive) {
                delay(1_000)
                if (!isPlaying()) {
                    lastPos = -1L
                    lastMoveAt = System.currentTimeMillis()
                    continue
                }
                val pos = positionMs()
                if (pos != lastPos) {
                    lastPos = pos
                    lastMoveAt = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastMoveAt > WATCHDOG_FREEZE_MS) {
                    lastMoveAt = System.currentTimeMillis()
                    onFreeze()
                }
            }
        }
    }

    /** Stop the watchdog (called from the controller's stop()). */
    fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }
}
