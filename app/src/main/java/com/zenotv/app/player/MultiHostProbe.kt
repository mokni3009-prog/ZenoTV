package com.zenotv.app.player

import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * T-127 — multi-host probe: when a channel exists on several hosts
 * (same title, another list/URI), race-probe them and play the first
 * that answers, instead of blindly trying them in list order.
 *
 * - at most [MAX_HOSTS] hosts, raced in parallel;
 * - each probe is a ranged GET of the first [PROBE_MAX_BYTES] bytes
 *   (4 KB — enough to prove the host serves the stream, small enough
 *   to be cheap), [PROBE_TIMEOUT_MS] (2.5 s) per probe and overall;
 * - a probe that fails (or answers a non-2xx) simply loses; losers
 *   are cancelled;
 * - returns the winning URL, or null when no host answered in time.
 *
 * The probe sends the channel's own headers (the same headers
 * playback would send to the same hosts) and never logs the URL.
 * The graded watchdog + backoff around it are the coordinator's
 * retry tables (T-051/T-052) and the stall watchdogs (T-048/T-053).
 */
object MultiHostProbe {

    const val MAX_HOSTS = 3
    const val PROBE_TIMEOUT_MS = 2_500
    const val PROBE_MAX_BYTES = 4_096

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** One probe: true when the host answers 2xx with a non-empty body. */
    private fun probe(url: String, headers: Map<String, String>): Boolean {
        return try {
            val builder = Request.Builder().url(url)
                .header("Range", "bytes=0-${PROBE_MAX_BYTES - 1}")
            for ((k, v) in headers) builder.header(k, v)
            http.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body?.byteStream() ?: return false
                val buf = ByteArray(PROBE_MAX_BYTES)
                var read = 0
                var n: Int = 0
                while (read < PROBE_MAX_BYTES &&
                    body.read(buf, read, PROBE_MAX_BYTES - read)
                        .also { n = it } != -1
                ) {
                    read += n
                }
                read > 0
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Race [urls] (distinct, at most [MAX_HOSTS]): the first URL
     *  whose probe succeeds wins, or null when none answered. */
    suspend fun raceFirstAlive(
        urls: List<String>,
        headers: Map<String, String> = emptyMap()
    ): String? = coroutineScope {
        val targets = urls.distinct().take(MAX_HOSTS)
        if (targets.isEmpty()) return@coroutineScope null
        val jobs = targets.map { url ->
            async(Dispatchers.IO) { if (probe(url, headers)) url else null }
        }
        try {
            withTimeoutOrNull(PROBE_TIMEOUT_MS.toLong()) {
                var remaining = jobs
                while (remaining.isNotEmpty()) {
                    val done = remaining.firstOrNull { it.isCompleted }
                    if (done == null) {
                        delay(25)
                        continue
                    }
                    val hit = done.await()
                    if (hit != null) return@withTimeoutOrNull hit
                    remaining = remaining - done
                }
                null
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
    }
}
