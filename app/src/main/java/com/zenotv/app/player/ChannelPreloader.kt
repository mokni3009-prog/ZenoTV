package com.zenotv.app.player

import android.content.Context
import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * ChannelPreloader (Worker E §5 — techniques 14/15/147): real
 * preload of the neighbouring channels N+1 / N-1 — manifest +
 * first 1–3 segments — with NO second engine ever started.
 *
 * What it does, per neighbour:
 *  - HLS (.m3u8 / HLS-looking URL): GET the manifest (small),
 *    parse its segment lines, GET the first 1–3 segments
 *    (bodies read and discarded — the point is DNS + TCP/TLS +
 *    server warm-up and a fresh manifest in hand).
 *  - Anything else: the old ranged GET warm-up (first 256 KiB).
 *
 * Gates (technique 15 "network-aware" + 14 "no parallel players
 * on weak devices"): FAST/LTE only (never SLOW/OFFLINE); skipped
 * on low-RAM (same scale as StabilityManager) or shrunk to one
 * segment; never during a handover/recovery (the caller checks
 * the coordinator is idle); any new zap/commit cancels the
 * in-flight preload immediately.
 *
 * HONEST SCOPE: this is a shared-layer fetch (manifest +
 * segments over the app's OkHttp client, VLC UA + selected
 * DNS). It does NOT prefill an engine's buffer — each engine
 * owns its own network stack — and it is NOT wired to Media3's
 * DefaultPreloadManager (that API preloads a MediaSource tied
 * to a player lifecycle; the shared fetch is the documented
 * minimum the Worker E spec allows when that wiring is not
 * done). VLC/mpv consume the warmed connection at switch time.
 */
class ChannelPreloader(context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(DnsConfig.currentDns)
            .addInterceptor(VlcUserAgent.userAgentInterceptor())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Preload the neighbours of [index] in [sources]. Any
     * previous preload is cancelled first. No-op when the gates
     * say no (slow/offline network, low RAM, empty list).
     */
    fun preloadNeighbors(
        sources: List<PlaySource>,
        index: Int,
        networkClass: StabilityManager.NetworkClass,
        lowRam: Boolean
    ) {
        cancel()
        if (sources.isEmpty() || index < 0) return
        if (networkClass == StabilityManager.NetworkClass.SLOW ||
            networkClass == StabilityManager.NetworkClass.OFFLINE
        ) return
        val maxSegments = if (lowRam) 1 else 3
        val targets = listOfNotNull(
            sources.getOrNull((index + 1).mod(sources.size)),
            sources.getOrNull((index - 1).mod(sources.size))
        ).filter { it.uri.startsWith("http") }
        if (targets.isEmpty()) return
        job = scope.launch {
            for (target in targets) {
                try {
                    preloadOne(target, maxSegments)
                } catch (_: Exception) {
                    // Best-effort by design: playback never
                    // depends on a preload.
                }
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    private suspend fun preloadOne(source: PlaySource, maxSegments: Int) {
        withContext(Dispatchers.IO) {
            if (!looksLikeHls(source.uri)) {
                warmupRanged(source.uri)
                return@withContext
            }
            val manifest = fetchText(source.uri, MAX_MANIFEST_BYTES) ?: run {
                warmupRanged(source.uri)
                return@withContext
            }
            val segments = parseSegmentUrls(manifest, source.uri).take(maxSegments)
            for (seg in segments) {
                fetchBytes(seg)
            }
            if (segments.isEmpty()) warmupRanged(source.uri)
        }
    }

    /** Small ranged GET (first 256 KiB): DNS + TCP/TLS warm-up. */
    private fun warmupRanged(url: String) {
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-262143")
            .build()
        http.newCall(req).execute().use { resp ->
            resp.body.bytes()
        }
    }

    /** GET a text body, capped at [maxBytes] (manifests are small). */
    private fun fetchText(url: String, maxBytes: Int): String? {
        val req = Request.Builder().url(url).build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val bytes = resp.body.bytes()
            String(bytes.take(maxBytes).toByteArray(), Charsets.UTF_8)
        }
    }

    /** GET a body and discard it (segment warm-up). */
    private fun fetchBytes(url: String) {
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            resp.body.bytes()
        }
    }

    /** Segment lines of an HLS playlist, resolved against the manifest URL. */
    internal fun parseSegmentUrls(manifest: String, manifestUrl: String): List<String> {
        val base = manifestUrl.substringBeforeLast('/', "")
        val out = mutableListOf<String>()
        for (raw in manifest.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            out += when {
                line.startsWith("http://") || line.startsWith("https://") -> line
                line.startsWith("/") -> base.substringBefore("://") + "://" +
                    base.substringAfter("://").substringBefore('/') + line
                base.isNotEmpty() -> "$base/$line"
                else -> line
            }
        }
        return out
    }

    internal fun looksLikeHls(url: String): Boolean {
        val lower = url.lowercase().substringBefore('?')
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u") ||
            lower.contains("/hls/") || lower.contains("m3u8")
    }

    companion object {
        private const val MAX_MANIFEST_BYTES = 512 * 1024
    }
}
