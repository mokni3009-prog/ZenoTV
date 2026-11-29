package com.zenotv.app.report

import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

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
 * RELIABILITY — Zeno Player v1.0.1 lesson, applied from v1.0.0 here:
 *  - the crash handler ALWAYS saves the crash to Logs/zeno-tv.log,
 *  - the report is persisted to a local queue FIRST, then sent; if the
 *    send fails (dying process, no network), the queued report is
 *    flushed on the next app start ([flushPendingReports]),
 *  - a "previous session ended while the player service was active"
 *    marker ([PlaybackService] writes it, [checkPreviousSession]
 *    reads it) catches crashes inside the video engine / native code
 *    that the exception handler never sees.
 */
object ErrorReporter {

    private const val ENDPOINT = "https://zeno-crash-reporter.streammaster.workers.dev/report"

    /** Pending (unsent) reports, one JSON object per line. Private files dir. */
    private const val QUEUE_FILE = "pending-crash-reports.jsonl"

    /** Written by the PlaybackService while an item is loaded; deleted
     *  on a clean stop. Present at startup = the previous session ended
     *  while playback was active (crash or kill). Technical context
     *  ONLY — engine, live/VOD, timestamp. Never a title or a URL. */
    private const val SESSION_MARKER_FILE = "playback-session.marker"

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var appVersion = "1.0.0"

    fun init(version: String) {
        appVersion = version
    }

    /**
     * Global crash handler (real, from v1.0.0 — not a comment claiming
     * one): (a) ALWAYS saves the full stack trace to Logs/zeno-tv.log
     * on the device (no network, no privacy issue), (b) persists the
     * scrubbed report to the local queue and tries to send it
     * synchronously with short timeouts (the process is dying, an
     * async coroutine would never finish), (c) chains to the previous
     * default handler so the system still shows the crash dialog.
     * Reporting is ON by default, opt-out in Settings.
     */
    fun installCrashHandler(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try {
                com.zenotv.app.data.DeviceStorage.writeLog(
                    appContext, "crash",
                    "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString()}"
                )
            } catch (_: Exception) {
            }
            try {
                if (com.zenotv.app.Prefs.errorReporting) {
                    val payload = buildPayload(
                        "crash",
                        t.message ?: t.javaClass.simpleName,
                        t.stackTraceToString()
                    )
                    if (payload != null) {
                        enqueue(appContext, payload)
                        sendSync(payload)
                    } else {
                        com.zenotv.app.data.DeviceStorage.writeLog(
                            appContext, "crash",
                            "Report rejeté : données utilisateur après nettoyage"
                        )
                    }
                }
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, t)
        }
    }

    /** Blocking POST with short timeouts (crash path only — the
     *  process is dying, waiting is pointless). Never throws. */
    private fun sendSync(payload: JSONObject): Boolean {
        return try {
            val client = OkHttpClient.Builder()
                .addInterceptor(VlcUserAgent.userAgentInterceptor())
                .dns(DnsConfig.currentDns)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(ENDPOINT).post(body).build()
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Build a report payload. Returns null when the report contains
     * user data that cannot be cleaned — the caller must DROP it.
     * Only generic technical fields are ever put in the payload.
     */
    private fun buildPayload(
        type: String,
        message: String,
        stackTrace: String?,
        extra: Map<String, String> = emptyMap()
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
        if (!com.zenotv.app.Prefs.errorReporting) return
        val payload = buildPayload(type, message, stackTrace, extra) ?: run {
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
        CoroutineScope(Dispatchers.IO).launch {
            enqueue(context.applicationContext, payload)
            if (!sendPayload(payload)) {
                // Stays queued — flushed on the next app start.
            } else {
                removeFromQueue(context.applicationContext, payload)
            }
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
    // Pending-report queue (private files dir — never leaves the device
    // except as a scrubbed report to the crash endpoint).
    // ------------------------------------------------------------------

    private fun queueFile(context: Context): File =
        File(context.applicationContext.filesDir, QUEUE_FILE)

    @Synchronized
    private fun enqueue(context: Context, payload: JSONObject) {
        try {
            queueFile(context).appendText(payload.toString() + "\n")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun removeFromQueue(context: Context, payload: JSONObject) {
        try {
            val file = queueFile(context)
            if (!file.exists()) return
            val wanted = payload.toString()
            val remaining = file.readLines().filter { it != wanted }
            if (remaining.isEmpty()) file.delete()
            else file.writeText(remaining.joinToString("\n", postfix = "\n"))
        } catch (_: Exception) {
        }
    }

    private fun sendPayload(payload: JSONObject): Boolean {
        return try {
            val body = payload.toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(ENDPOINT).post(body).build()
            http.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Flush the pending queue (call on app start). Sends every queued
     * scrubbed report; reports that still fail stay queued for the
     * next start. Never throws.
     */
    fun flushPendingReports(context: Context) {
        if (!com.zenotv.app.Prefs.errorReporting) return
        try {
            val file = queueFile(context)
            if (!file.exists()) return
            val lines = file.readLines().filter { it.isNotBlank() }
            val remaining = mutableListOf<String>()
            for (line in lines) {
                val payload = try {
                    JSONObject(line)
                } catch (_: Exception) {
                    null
                }
                if (payload == null) continue // corrupt line: drop it
                if (!sendPayload(payload)) remaining += line
            }
            if (remaining.isEmpty()) file.delete()
            else file.writeText(remaining.joinToString("\n", postfix = "\n"))
        } catch (_: Exception) {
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
     */
    fun markPlaybackSessionActive(context: Context, engine: String, isLive: Boolean) {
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
     * the marker. Never throws.
     */
    fun checkPreviousSession(context: Context) {
        try {
            val marker = markerFile(context)
            if (!marker.exists()) return
            val raw = marker.readText().trim()
            marker.delete()
            if (!com.zenotv.app.Prefs.errorReporting) return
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
