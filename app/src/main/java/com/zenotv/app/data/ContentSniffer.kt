package com.zenotv.app.data

import com.zenotv.app.VlcUserAgent
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * T-036 — Content sniff for ambiguous links (OwnTV pattern, studied
 * only) + T-061 probe timeouts.
 *
 * Only links with no usable extension and no declared manifest type
 * are probed — clear links skip the probe entirely (no extra request
 * on the fast path). The probe is a single ranged GET of the first
 * 16 KB (with the default VLC UA) plus the Content-Type header:
 *   - `#EXTM3U` at the start → HLS playlist
 *   - `application/vnd.apple.mpegurl` / `application/x-mpegURL` → HLS
 *   - `0x47` sync byte (MPEG-TS) → TS
 *   - anything else → unknown (the engine decides from the bytes)
 *
 * Probe timeouts (T-061): connect 2.5 s, read/call 6 s — a slow
 * probe must never stall a tune. Results are cached per URL
 * (in-memory, cap 128) so a zap back to the same channel costs
 * nothing. The cache is process-local: a wrong sniff never survives
 * a restart.
 */
class ContentSniffer(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(6_000, TimeUnit.MILLISECONDS)
        .callTimeout(6_000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()
) {
    enum class Sniffed { HLS, TS, UNKNOWN }

    companion object {
        const val PROBE_BYTES = 16 * 1024
        const val CACHE_MAX = 128

        /** True when a URL needs a sniff at all (no extension, no manifest type). */
        fun needsSniff(uri: String, manifestType: String?): Boolean {
            if (manifestType != null) return false
            val lower = uri.lowercase().substringBefore('?')
            if (lower.endsWith(".m3u8") || lower.endsWith(".ts") ||
                lower.endsWith(".mp4") || lower.endsWith(".mkv") ||
                lower.endsWith(".mpd") || lower.endsWith(".flv") ||
                lower.endsWith(".m3u")
            ) return false
            return uri.startsWith("http://") || uri.startsWith("https://")
        }

        /** Classify the first bytes + Content-Type. Pure, unit-tested. */
        fun classify(firstBytes: ByteArray, contentType: String?): Sniffed {
            val ct = contentType?.lowercase().orEmpty()
            if ("mpegurl" in ct || "x-mpegurl" in ct) return Sniffed.HLS
            if (firstBytes.size >= 7) {
                val head = String(firstBytes, 0, minOf(7, firstBytes.size), Charsets.UTF_8)
                if (head.startsWith("#EXTM3U")) return Sniffed.HLS
            }
            if (firstBytes.isNotEmpty() && firstBytes[0] == 0x47.toByte()) return Sniffed.TS
            return Sniffed.UNKNOWN
        }
    }

    private val cache = object : LinkedHashMap<String, Sniffed>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Sniffed>): Boolean =
            size > CACHE_MAX
    }

    /** Blocking probe — call off the main thread (the engine does). */
    fun sniff(uri: String, headers: Map<String, String> = emptyMap()): Sniffed {
        synchronized(cache) { cache[uri]?.let { return it } }
        val result = probe(uri, headers)
        synchronized(cache) { cache[uri] = result }
        return result
    }

    private fun probe(uri: String, headers: Map<String, String>): Sniffed {
        val builder = Request.Builder()
            .url(uri)
            .header("Range", "bytes=0-${PROBE_BYTES - 1}")
            .header("User-Agent", VlcUserAgent.value)
        for ((k, v) in headers) builder.header(k, v)
        return try {
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return Sniffed.UNKNOWN
                val body = resp.body ?: return Sniffed.UNKNOWN
                val bytes = body.byteStream().use { it.readNBytes(PROBE_BYTES) }
                classify(bytes, resp.header("Content-Type"))
            }
        } catch (_: Exception) {
            Sniffed.UNKNOWN
        }
    }
}
