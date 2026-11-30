package com.zenotv.app.report

import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Error reporter (plan §20, from v1.0.0) — mirrors Zeno Play's client.
 * Reports are sent to صحبوش via the shared crash-reporter worker.
 * Payload includes app="zeno-tv" so reports are distinguishable.
 *
 * PRIVACY — strict scrubbing (BUILD_SPEC §10, rule 12-d): NO user data
 * ever leaves the device. Every report field goes through
 * [CrashScrubber] before sending: URLs, MACs, IPs, file paths,
 * credential parameters, .m3u/.m3u8 tokens and bare domains are
 * redacted, and any report that still contains user data after
 * scrubbing is REJECTED and never sent. Only generic technical
 * information is sent (app version, device model, Android version,
 * exception type, scrubbed stack trace). No listening/watching data
 * is ever sent. The FULL trace is always kept in the on-device log
 * (Logs/zeno-tv.log) — scrubbing applies to SENDING only.
 *
 * RELIABILITY — why reports never arrived (diagnosed 2026-11-30,
 * server count stuck at 39, last report the self-test):
 *  1. [flushPendingReports] ran SYNCHRONOUSLY on the main thread from
 *     Application.onCreate and did blocking network I/O there.
 *     Android throws NetworkOnMainThreadException for network on the
 *     main thread (targetSdk 36), so every flush failed instantly,
 *     the exception was swallowed by sendPayload's try/catch, and
 *     every queued report stayed queued — forever, on every start.
 *  2. The crash handler tried a synchronous network send ([sendSync],
 *     deleted 2026-11-30) from the crashing thread: on a main-thread
 *     crash — the common case, e.g. the crash right after login —
 *     that is the same NetworkOnMainThreadException, so the send
 *     failed too. The report only survived because it was enqueued
 *     to disk first — and then could never drain, per (1).
 *  3. The self-test report DID arrive because [report] sends from a
 *     Dispatchers.IO coroutine (background thread: network allowed).
 *     Background sends work; main-thread sends never did.
 *  4. The previous-session marker only covers crashes DURING PLAYBACK
 *     (written by the PlaybackService while an item is loaded). The
 *     crash on the coach's phone happened right after login, before
 *     any playback — no marker, no report. The generic session flag
 *     ([ZenoTvApp.SessionTracker] + [reportPreviousSessionCrashed])
 *     covers that case now.
 *  5. The flush and the async [report] rewrote the same queue file
 *     concurrently with no shared lock — a startup race could lose
 *     reports.
 *
 * The fixed model (2026-11-30):
 *  - crash path: write the log + enqueue the report to disk
 *    SYNCHRONOUSLY (with fsync) and NOTHING else — no network wait
 *    while the process is dying;
 *  - ALL network runs on one single-thread background dispatcher
 *    ([ioScope]): [flushPendingReports] only launches work there and
 *    returns immediately, so onCreate never blocks and never touches
 *    the network on the main thread;
 *  - the queue file is only ever mutated under [queueLock], and the
 *    flush re-reads the file before removing sent lines, so reports
 *    enqueued during a flush are never lost.
 */
object ErrorReporter {

    private const val ENDPOINT = "https://zeno-crash-reporter.streammaster.workers.dev/report"

    /** Pending (unsent) reports, one JSON object per line. Private files dir. */
    private const val QUEUE_FILE = "pending-crash-reports.jsonl"

    /** v1.0.5 (R-08): the queue keeps at most the newest 100
     *  reports; older ones are dropped on enqueue. */
    private const val MAX_QUEUED_REPORTS = 100

    /** Written by the PlaybackService while an item is loaded; deleted
     *  on a clean stop. Present at startup = the previous session ended
     *  while playback was active (crash or kill). Technical context
     *  ONLY — engine, live/VOD, timestamp. Never a title or a URL. */
    private const val SESSION_MARKER_FILE = "playback-session.marker"

    /** All network + queue read-modify-write work runs here, on ONE
     *  background thread — never on the main thread, never in
     *  parallel with itself. */
    private val ioScope = CoroutineScope(
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "zeno-tv-report-io").apply { isDaemon = true }
        }.asCoroutineDispatcher() + SupervisorJob()
    )

    /** Guards every queue-file mutation (enqueue / remove / flush
     *  rewrite). The lock is NEVER held across network I/O: the
     *  crash-path enqueue must not wait behind a slow send. */
    private val queueLock = Any()

    /** True while a flush is running; a second flush request is
     *  skipped (the running one re-checks the queue before it ends). */
    private val flushInFlight = AtomicBoolean(false)

    /** True once [installCrashHandler] has run — installing twice
     *  would chain the handler to itself and double-report. */
    private val handlerInstalled = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appVersion = "1.0.0"

    // ------------------------------------------------------------------
    // Memory snapshot + phase breadcrumb (v1.0.5).
    //
    // WHY: OOM reports arrive with NO stack trace — the JVM dies
    // before one exists. The numbers below ARE the diagnosis for
    // those reports: heap used vs heap max, native heap, and whether
    // the system was already in a low-memory state with how much RAM
    // free. Every report carries them (see [buildPayload]).
    //
    // PRIVACY: every value here is a NUMBER or a BOOLEAN — heap sizes
    // in MiB, a low-memory flag, free/total RAM in MiB. No string
    // from the user can ever appear in them: no URL, no list name,
    // no MAC, no subscription, no title, no file name. The snapshot
    // is a top-level "memory" object, built only from Runtime /
    // Debug / ActivityManager — it never passes through (and never
    // needs) the scrubber, because there is nothing to scrub.
    // The phase is likewise an allow-listed constant only (see
    // [setPhase]): a caller can never smuggle user text into it.
    // ------------------------------------------------------------------

    /** Last known phase before a report — what the app was doing
     *  (importing a list, showing a list screen, playing, idle…).
     *  Updated from safe, central points only: the activity
     *  lifecycle ([phaseForActivity], via ZenoTvApp), the import
     *  entry/exit (AddListActivity), and playback start (below).
     *  Volatile: written on the main thread, read on the crash /
     *  report threads. Never throws. */
    @Volatile
    private var currentPhase: String = "startup"

    /** The ONLY phase values ever sent. Anything else is ignored —
     *  a phase can never carry user text, even by a buggy caller. */
    private val PHASES = setOf(
        "startup", "splash", "add-list", "importing", "loading-ui",
        "live-tv", "movies", "series", "favorites", "detail",
        "playing", "settings", "profiles", "self-test", "idle", "update"
    )

    /** Record the current phase. Ignores anything not in [PHASES].
     *  Never throws; safe to call from anywhere, including the
     *  crash path (it does no I/O and allocates nothing). */
    fun setPhase(phase: String) {
        if (phase in PHASES) currentPhase = phase
    }

    /** Phase for an activity from its class name only (VodActivity
     *  splits into movies/series via its "mode" intent extra).
     *  Never throws — any failure falls back to "loading-ui". */
    fun phaseForActivity(activity: Activity): String = try {
        when (activity.javaClass.simpleName) {
            "SplashActivity" -> "splash"
            "AddListActivity" -> "add-list"
            "LiveTvActivity" -> "live-tv"
            "VodActivity" -> if (
                activity.intent?.getStringExtra("mode") == "series"
            ) "series" else "movies"
            "FavoritesActivity" -> "favorites"
            "DetailActivity" -> "detail"
            "PlayerActivity", "FullScreenActivity" -> "playing"
            "SettingsActivity" -> "settings"
            "ProfilesActivity" -> "profiles"
            "SelfTestActivity" -> "self-test"
            else -> "loading-ui"
        }
    } catch (_: Exception) {
        "loading-ui"
    }

    /** Memory snapshot at report time. All sizes in MiB; -1 means
     *  "unavailable" (only when no Context was supplied — the
     *  system-RAM fields need ActivityManager; the heap fields
     *  never need one). Never throws: every read is guarded, so a
     *  snapshot failure can never lose the report it annotates.
     *  Called from [buildPayload] — the single funnel for every
     *  report type — so crash / prev-session / self-test / engine /
     *  UI / import reports ALL carry it. */
    private fun memorySnapshot(context: Context?): JSONObject =
        JSONObject().apply {
            val rt = Runtime.getRuntime()
            val mb = 1024L * 1024L
            put("maxMemoryMb", rt.maxMemory() / mb)
            put("totalMemoryMb", rt.totalMemory() / mb)
            put("freeMemoryMb", rt.freeMemory() / mb)
            put("usedMemoryMb", (rt.totalMemory() - rt.freeMemory()) / mb)
            put("nativeHeapAllocatedMb", Debug.getNativeHeapAllocatedSize() / mb)
            put("nativeHeapSizeMb", Debug.getNativeHeapSize() / mb)
            var lowMemory = false
            var availMemMb = -1L
            var totalMemMb = -1L
            try {
                val am = context?.applicationContext
                    ?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    lowMemory = info.lowMemory
                    availMemMb = info.availMem / mb
                    totalMemMb = info.totalMem / mb
                }
            } catch (_: Exception) {
            }
            put("lowMemory", lowMemory)
            put("availMemMb", availMemMb)
            put("totalMemMb", totalMemMb)
        }

    fun init(version: String) {
        appVersion = version
    }

    /** Reporting is ON by default, opt-out in Settings. Read through
     *  runCatching so the crash handler can be installed BEFORE
     *  Prefs.init (see ZenoTvApp.onCreate): if Prefs is not ready
     *  yet, reporting defaults to ON rather than throwing inside
     *  the handler. Never throws. */
    private fun reportingEnabled(): Boolean =
        runCatching { com.zenotv.app.Prefs.errorReporting }.getOrDefault(true)

    /**
     * Global crash handler (real, from v1.0.0 — not a comment claiming
     * one): (a) ALWAYS saves the full stack trace to Logs/zeno-tv.log
     * on the device (no network, no privacy issue), (b) persists the
     * scrubbed report to the local queue SYNCHRONOUSLY with fsync —
     * the process is dying, so the disk write is the whole delivery
     * guarantee; there is deliberately NO network send here (on the
     * main thread it throws NetworkOnMainThreadException, and on any
     * thread the process can die mid-send — that is exactly how
     * reports were lost before), (c) chains to the previous default
     * handler so the system still shows the crash dialog. The queued
     * report is flushed in the background on the next app start.
     *
     * Install this FIRST in Application.onCreate, before any other
     * initialisation — any code that runs before it is unprotected.
     */
    fun installCrashHandler(context: Context) {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try {
                com.zenotv.app.data.DeviceStorage.writeLog(
                    appContext, "crash",
                    "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}"
                )
            } catch (_: Throwable) {
                // v1.0.5: during an OutOfMemoryError the handler's own
                // allocations throw OutOfMemoryError too — catching
                // Exception only let the report escape entirely.
            }
            try {
                if (reportingEnabled()) {
                    val payload = buildPayload(
                        "crash",
                        t.message ?: t.javaClass.simpleName,
                        t.stackTraceToString(),
                        context = appContext
                    )
                    if (payload != null) {
                        // Synchronous, fsync'd — must complete before
                        // the process dies. No network here, ever.
                        enqueue(appContext, payload)
                    } else {
                        com.zenotv.app.data.DeviceStorage.writeLog(
                            appContext, "crash",
                            "Report rejeté : données utilisateur après nettoyage"
                        )
                    }
                }
            } catch (_: Throwable) {
                // v1.0.5: see above — the crash handler must survive
                // OutOfMemoryError (Throwable, not Exception).
            }
            try {
                previous?.uncaughtException(thread, t)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Build a report payload. Returns null when the report contains
     * user data that cannot be cleaned — the caller must DROP it.
     * Only generic technical fields are ever put in the payload.
     * Every payload also carries the [currentPhase] breadcrumb and
     * the [memorySnapshot] (v1.0.5): both are built here, in this
     * single funnel, so EVERY report type carries them — crash,
     * prev-session, self-test, engine, coordination, UI and import
     * reports alike. Neither field goes through the scrubber (both
     * are allow-listed constants / numbers by construction — see
     * the privacy note on [currentPhase]).
     */
    private fun buildPayload(
        type: String,
        message: String,
        stackTrace: String?,
        extra: Map<String, String> = emptyMap(),
        context: Context? = null
    ): JSONObject? {
        val scrubbed = CrashScrubber.scrubReport(message, stackTrace ?: "", extra)
            ?: return null
        val (cleanMessage, cleanStack, cleanExtra) = scrubbed
        return JSONObject().apply {
            put("app", "zeno-tv")
            put("version", appVersion)
            put("type", type)
            put("message", cleanMessage)
            put("stack", cleanStack)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", Build.VERSION.SDK_INT)
            put("ts", System.currentTimeMillis())
            put("phase", currentPhase)
            put("memory", memorySnapshot(context))
            val ex = JSONObject()
            cleanExtra.forEach { (k, v) -> ex.put(k, v) }
            put("extra", ex)
        }
    }

    fun report(
        context: Context,
        type: String,
        message: String,
        stackTrace: String? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        if (!reportingEnabled()) return
        val payload = buildPayload(type, message, stackTrace, extra, context.applicationContext) ?: run {
            // Rejected: user data survived scrubbing. Keep the fact
            // in the local log only — never send it.
            try {
                com.zenotv.app.data.DeviceStorage.writeLog(
                    context.applicationContext, "report",
                    "Rapport '$type' rejeté : données utilisateur après nettoyage"
                )
            } catch (_: Exception) {
            }
            return
        }
        // Serial background dispatcher: network is allowed here, and
        // queue mutations stay serialised with the flush.
        ioScope.launch {
            val appContext = context.applicationContext
            enqueue(appContext, payload)
            if (sendPayload(payload)) {
                removeFromQueue(appContext, payload)
            }
            // On failure it stays queued — flushed on the next start.
        }
    }

    fun reportCrash(context: Context, t: Throwable) {
        report(
            context, "crash",
            t.message ?: t.javaClass.simpleName,
            t.stackTraceToString()
        )
    }

    // ------------------------------------------------------------------
    // Engine / coordination reports (v1.0.2, coach's order 2026-11-30):
    // the reporter must DETECT and SEND player errors (ExoPlayer /
    // VLC / mpv: playback failure, engine error, native crash) and
    // coordination errors between the three engines (fallback switch
    // failure, engine hang, broken coordination).
    //
    // PRIVACY — same strict rule as every other report: technical
    // ONLY. Every value here is an enum name (engine, [PlaybackError]),
    // a chain position or a count — NEVER a title, a URL, a file name
    // or a raw error message (engine messages can contain the stream
    // URL, so they are deliberately NOT passed in: callers send only
    // the error CLASS). All values pass [CrashScrubber] by
    // construction; the scrubber still runs as second line of
    // defence, and a rejected report is dropped, never sent.
    // Delivery is the same as every report: [report] enqueues to the
    // local queue (fsync) and sends in the background, or the flush
    // on the next start sends it — nothing here changes the v1.0.1
    // queue / flush / crash-handler fixes.
    // ------------------------------------------------------------------

    /**
     * One engine failed on the current item (first failure per engine
     * per item — the caller dedupes, so silent retries do not spam).
     * [chain] is the failure chain so far, e.g. "exo:NETWORK" or
     * "exo:NETWORK>vlc:UNKNOWN": engine + error class only.
     */
    fun reportEngineFailure(
        context: Context,
        engine: String,
        error: String,
        attempt: Int,
        chain: String
    ) {
        report(
            context, "engine-error",
            "Engine $engine failed: $error (attempt $attempt)",
            extra = mapOf(
                "engine" to engine,
                "error" to error,
                "attempt" to attempt.toString(),
                "chain" to chain
            )
        )
    }

    /**
     * All engines failed for the current item (GiveUp): the full
     * chain, e.g. "exo:NETWORK>vlc:ENGINE_CRASH>mpv:UNKNOWN", plus
     * whether the chain even ran (single-engine mode = no switch
     * was ever attempted) and live/VOD. This is the coordination
     * failure record: which engine died where in the chain.
     */
    fun reportEngineGiveUp(
        context: Context,
        chain: String,
        attempts: Int,
        isLive: Boolean,
        singleEngine: Boolean
    ) {
        report(
            context, "engine-giveup",
            "Playback failed on all engines: $chain",
            extra = mapOf(
                "chain" to chain,
                "attempts" to attempts.toString(),
                "live" to isLive.toString(),
                "singleEngine" to singleEngine.toString()
            )
        )
    }

    /**
     * An engine hung: still preparing after the prepare timeout, or
     * frozen under the watchdog. [where] is "prepare-timeout" or
     * "watchdog-freeze" — no message, no position, no title.
     */
    fun reportEngineHang(context: Context, engine: String, where: String) {
        report(
            context, "engine-hang",
            "Engine $engine hung: $where",
            extra = mapOf("engine" to engine, "where" to where)
        )
    }

    // ------------------------------------------------------------------
    // Coordinator reports (v1.0.2, coach's order 2026-11-30): the
    // continuous monitor also catches COORDINATION errors between the
    // three engines — the switch itself failing, an engine never
    // activating, the coordinator stuck between two engines. Same
    // privacy rule: engine / action names and chain positions only.
    // ------------------------------------------------------------------

    /**
     * A fallback switch failed: engine [fromEngine] died and the
     * switch to [toEngine] never activated it (synchronous start
     * failure). The target engine's ENGINE_CRASH is the engine fact
     * (already reported); this is the coordination fact.
     */
    fun reportCoordSwitchFailed(
        context: Context,
        fromEngine: String,
        toEngine: String,
        chain: String
    ) {
        report(
            context, "coord-switch-failed",
            "Coordinator switch failed: $fromEngine -> $toEngine",
            extra = mapOf(
                "from" to fromEngine,
                "to" to toEngine,
                "chain" to chain
            )
        )
    }

    /**
     * An engine never activated: [where] is "start" (the first
     * engine of a new item) or "retry" (a recovery re-prepare ran
     * with no engine object at all, so nothing could play).
     */
    fun reportCoordEngineNotActivated(
        context: Context,
        engine: String,
        where: String,
        chain: String
    ) {
        report(
            context, "coord-engine-not-activated",
            "Coordinator: engine $engine did not activate ($where)",
            extra = mapOf(
                "engine" to engine,
                "where" to where,
                "chain" to chain
            )
        )
    }

    /**
     * The coordinator is stuck: a [action] (Retry / Switch /
     * GiveUp — never Defer, which is a deliberate wait for the
     * network) was still in flight when the prepare timeout fired,
     * i.e. it was issued but never executed. [where] is
     * "prepare-timeout".
     */
    fun reportCoordStuck(
        context: Context,
        engine: String,
        action: String,
        where: String
    ) {
        report(
            context, "coord-stuck",
            "Coordinator stuck: $action in flight while $engine is $where",
            extra = mapOf(
                "engine" to engine,
                "action" to action,
                "where" to where
            )
        )
    }

    // ------------------------------------------------------------------
    // UI-monitor reports (v1.0.2, coach's order 2026-11-30): the
    // continuous monitor watches the side rail and the buttons of
    // every screen while the app runs. Technical only: activity
    // simple names, view ids, dp widths, fault codes — never a
    // title, a URL or any user text.
    // ------------------------------------------------------------------

    /** The rail did not reach the state its screen asked for. */
    fun reportUiRail(
        context: Context,
        activity: String,
        expectedDp: Int,
        actualDp: Int,
        labelsVisible: Boolean
    ) {
        report(
            context, "ui-rail",
            "Rail $activity: expected ${expectedDp}dp, actual ${actualDp}dp",
            extra = mapOf(
                "activity" to activity,
                "expectedDp" to expectedDp.toString(),
                "actualDp" to actualDp.toString(),
                "labelsVisible" to labelsVisible.toString()
            )
        )
    }

    /** Buttons without a function on a screen: [faults] is
     *  "viewId:fault,viewId:fault" with fault = "absent" (no such
     *  view in the layout) or "no-handler" (no click/long-click
     *  listener — pressing it can do nothing). */
    fun reportUiButton(context: Context, activity: String, faults: String) {
        report(
            context, "ui-button",
            "Buttons $activity: $faults",
            extra = mapOf("activity" to activity, "faults" to faults)
        )
    }

    /**
     * "Previous session crashed" (generic session flag, NOT the
     * playback marker — see [checkPreviousSession]): the last run
     * was still in the foreground when it died, so it never exited
     * cleanly. Called from Application.onCreate on the main thread:
     * the enqueue is disk-only (synchronous, safe), the send is
     * handed to [flushPendingReports] in the background.
     * Technical context ONLY: last Activity class name (e.g.
     * "LiveTvActivity"), session age, app version + SDK (already in
     * every payload). Never a title, a URL or any user text.
     */
    fun reportPreviousSessionCrashed(
        context: Context,
        lastActivity: String,
        prevStartedAt: Long
    ) {
        if (!reportingEnabled()) return
        val ageSec = if (prevStartedAt > 0) {
            (System.currentTimeMillis() - prevStartedAt) / 1000
        } else {
            -1
        }
        val payload = buildPayload(
            "prev-session-crashed",
            "Previous session ended while in foreground (no clean exit)",
            null,
            mapOf(
                "lastActivity" to lastActivity,
                "prevSessionAgeSec" to ageSec.toString()
            ),
            context.applicationContext
        ) ?: return
        enqueue(context.applicationContext, payload)
        flushPendingReports(context)
    }

    // ------------------------------------------------------------------
    // Pending-report queue (private files dir — never leaves the device
    // except as a scrubbed report to the crash endpoint).
    // ------------------------------------------------------------------

    private fun queueFile(context: Context): File =
        File(context.applicationContext.filesDir, QUEUE_FILE)

    /**
     * T-123 (Log Viewer data half): the queued (unsent) reports as
     * raw JSON lines, oldest first, at most [MAX_QUEUED_REPORTS].
     * Read-only — it never removes anything (sending stays the
     * only consumer). Never throws. The viewer SCREEN itself is a
     * UI addition and needs a coach decision; this is the data it
     * will read, alongside [DeviceStorage.readLogTail].
     */
    fun readPendingReports(context: Context): List<String> {
        return try {
            val file = queueFile(context)
            if (!file.exists()) emptyList()
            else file.readLines().filter { it.isNotBlank() }
                .takeLast(MAX_QUEUED_REPORTS)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Synchronous append + fsync: the crash path relies on this
     *  being durable BEFORE the dying process is killed. Never
     *  throws. Safe to call from any thread (including the main
     *  thread — disk only, no network). */
    private fun enqueue(context: Context, payload: JSONObject) {
        synchronized(queueLock) {
            try {
                val file = queueFile(context)
                FileOutputStream(file, true).use { out ->
                    out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                // v1.0.5 (R-08): cap the queue at the newest 100
                // reports — an unreachable endpoint must never let
                // the file grow without bound.
                val lines = file.readLines().filter { it.isNotBlank() }
                if (lines.size > MAX_QUEUED_REPORTS) {
                    file.writeText(
                        lines.takeLast(MAX_QUEUED_REPORTS)
                            .joinToString("\n", postfix = "\n")
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Remove ONE occurrence of [payload] from the queue (a report
     *  that was just sent). Re-reads the file under the lock, so
     *  reports enqueued concurrently are preserved. Never throws.
     *  Call only from [ioScope]. */
    private fun removeFromQueue(context: Context, payload: JSONObject) {
        synchronized(queueLock) {
            removeLines(context, listOf(payload.toString()))
        }
    }

    /** Remove one occurrence of each line in [lines] from the queue
     *  file, reading the CURRENT content (reports enqueued after the
     *  flush started are kept). Caller must hold [queueLock]. */
    private fun removeLines(context: Context, lines: List<String>) {
        try {
            val file = queueFile(context)
            if (!file.exists() || lines.isEmpty()) return
            val remaining = file.readLines().filter { it.isNotBlank() }.toMutableList()
            for (line in lines) remaining.remove(line) // first occurrence only
            if (remaining.isEmpty()) file.delete()
            else file.writeText(remaining.joinToString("\n", postfix = "\n"))
        } catch (_: Exception) {
        }
    }

    /** Blocking POST. Background thread ONLY — never call this from
     *  the main thread (NetworkOnMainThreadException) or from the
     *  crash handler (dying process). Never throws. */
    private fun sendPayload(payload: JSONObject): Boolean {        return try {
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(ENDPOINT).post(body).build()
            http.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Flush the pending queue (call on app start). Returns
     * IMMEDIATELY — all work runs on the background [ioScope], so
     * this is safe to call from Application.onCreate on the main
     * thread (the old synchronous version did network on the main
     * thread and could never succeed). Sends every queued scrubbed
     * report; reports that still fail stay queued for the next
     * start. A second call while a flush is running is skipped.
     * Never throws.
     */
    fun flushPendingReports(context: Context) {
        if (!reportingEnabled()) return
        if (!flushInFlight.compareAndSet(false, true)) return
        ioScope.launch {
            try {
                val appContext = context.applicationContext
                var pass = 0
                while (pass < 3) {
                    pass++
                    val lines = synchronized(queueLock) {
                        val file = queueFile(appContext)
                        if (!file.exists()) emptyList()
                        else file.readLines().filter { it.isNotBlank() }
                    }
                    if (lines.isEmpty()) break
                    val sent = mutableListOf<String>()
                    for (line in lines) {
                        val payload = try {
                            JSONObject(line)
                        } catch (_: Exception) {
                            null
                        }
                        // Corrupt line: mark sent so it is dropped
                        // instead of retried on every start.
                        if (payload == null || sendPayload(payload)) sent += line
                    }
                    synchronized(queueLock) { removeLines(appContext, sent) }
                    if (sent.size < lines.size) break // rest failed: retry next start
                }
            } catch (_: Exception) {
            } finally {
                flushInFlight.set(false)
            }
        }
    }

    // ------------------------------------------------------------------
    // Previous-session marker (crashes the handler never sees).
    // ------------------------------------------------------------------

    private fun markerFile(context: Context): File =
        File(context.applicationContext.filesDir, SESSION_MARKER_FILE)

    /**
     * Called by the PlaybackService while an item is loaded (engine +
     * live/VOD only — never a title or a URL). Deleted on a clean stop.
     * Also the "playing" phase breadcrumb (v1.0.5): playback has
     * started, so any report from here on is a playback report.
     */
    fun markPlaybackSessionActive(context: Context, engine: String, isLive: Boolean) {
        setPhase("playing")
        try {
            markerFile(context).writeText(
                "engine=$engine;live=$isLive;startedAt=${System.currentTimeMillis()}"
            )
        } catch (_: Exception) {
        }
    }

    /** Called by the PlaybackService on a clean stop. */
    fun clearPlaybackSessionMarker(context: Context) {
        try {
            markerFile(context).delete()
        } catch (_: Exception) {
        }
    }

    /**
     * Call on app start: if the marker is present, the previous session
     * ended while playback was active (crash inside the video engine /
     * native code, or a kill) — send that scrubbed context, then clear
     * the marker. Never throws. This only covers playback; crashes
     * elsewhere (login, library, …) are covered by the generic
     * session flag — [reportPreviousSessionCrashed].
     */
    fun checkPreviousSession(context: Context) {
        try {
            val marker = markerFile(context)
            if (!marker.exists()) return
            val raw = marker.readText().trim()
            marker.delete()
            if (!reportingEnabled()) return
            val engine = Regex("engine=([^;]+)").find(raw)?.groupValues?.get(1) ?: "unknown"
            val isLive = raw.contains("live=true")
            val startedAt = Regex("startedAt=(\\d+)").find(raw)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val ageSec = if (startedAt > 0) {
                (System.currentTimeMillis() - startedAt) / 1000
            } else {
                -1
            }
            report(
                context, "prev-session-interrupted",
                "Previous session ended while playback was active",
                extra = mapOf(
                    "engine" to CrashScrubber.scrub(engine),
                    "live" to isLive.toString(),
                    "sessionAgeSec" to ageSec.toString()
                )
            )
        } catch (_: Exception) {
        }
    }
}
