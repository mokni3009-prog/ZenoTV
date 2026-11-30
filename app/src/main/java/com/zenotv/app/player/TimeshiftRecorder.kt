package com.zenotv.app.player

import android.content.Context
import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * T-124 — Pause Live TV / timeshift buffer (prism-tv pattern, MIT —
 * quoted with attribution where the shape is borrowed).
 *
 * For HLS live sources only: the recorder polls the source manifest
 * every few seconds, downloads each NEW segment once, and writes a
 * local rolling `.m3u8` index over the downloaded segments (cache
 * dir, pruned to a 2 h window). Pausing live starts the recording;
 * resuming plays the local index from the pause point; "Go live"
 * stops the recorder and returns to the live edge.
 *
 * A raw `.ts` live stream has no segments to cache, so timeshift
 * is unavailable for it — [isSupported] says so up front, and the
 * controller never starts the recorder there. The recorder is a
 * second, independent fetch of the same stream (the engines cannot
 * hand over their bytes); it uses the source's own headers, so an
 * authenticated stream records exactly what the player plays.
 */
class TimeshiftRecorder(
    context: Context,
    private val source: PlaySource,
    private val scope: CoroutineScope
) {
    companion object {
        /** Segments older than this are pruned. */
        const val WINDOW_MS = 2 * 60 * 60_000L

        /** Poll interval for the live manifest. */
        const val POLL_MS = 4_000L

        fun isSupported(source: PlaySource): Boolean {
            val lower = source.uri.lowercase().substringBefore('?')
            return lower.endsWith(".m3u8") || source.manifestType?.lowercase() == "hls"
        }
    }

    private val dir = File(context.cacheDir, "timeshift/${source.id.hashCode()}").apply {
        mkdirs()
    }
    private val indexFile = File(dir, "index.m3u8")
    private val pauseIndexFile = File(dir, "index-pause.m3u8")

    private val client = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private data class Segment(val name: String, val durationSec: Double, val startMs: Long)

    private val segments = ArrayList<Segment>()
    private val seenUris = HashSet<String>()
    private var job: Job? = null
    private var running: Boolean = false
    private var totalMs: Long = 0L

    /** Buffered duration (ms) currently on disk. */
    fun bufferedMs(): Long = totalMs

    /** The local index URI the engine plays for timeshift. */
    fun localIndexUri(): String = indexFile.absolutePath

    fun isRunning(): Boolean = running

    fun start() {
        if (running) return
        running = true
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    pollOnce()
                } catch (_: Exception) {
                }
                delay(POLL_MS)
            }
        }
    }

    /** Index of the segments from the pause point on: preparing it
     *  at position 0 resumes exactly where the user paused. */
    fun pauseIndexUri(): String? {
        val at = pausePointMs ?: return null
        synchronized(segments) {
            val from = segments.indexOfFirst { it.startMs + it.durationSec * 1000 >= at }
            if (from < 0) return null
            writeIndex(pauseIndexFile, segments.subList(from, segments.size), from)
        }
        return pauseIndexFile.absolutePath
    }

    private var pausePointMs: Long? = null

    /** Mark the pause point (the buffered duration at pause time). */
    fun markPausePoint() {
        pausePointMs = totalMs
    }

    fun clearPausePoint() {
        pausePointMs = null
    }

    fun stop() {
        running = false
        job?.cancel()
        job = null
        try {
            dir.deleteRecursively()
        } catch (_: Exception) {
        }
        synchronized(segments) {
            segments.clear()
            seenUris.clear()
        }
        totalMs = 0L
        pausePointMs = null
    }

    private suspend fun pollOnce() {
        val manifest = fetchText(source.uri) ?: return
        val lines = manifest.lines()
        var pendingDuration = 0.0
        val fresh = ArrayList<Pair<String, Double>>()
        for (line in lines) {
            val t = line.trim()
            if (t.startsWith("#EXTINF:")) {
                pendingDuration = t.removePrefix("#EXTINF:")
                    .substringBefore(',').toDoubleOrNull() ?: 0.0
            } else if (t.isNotEmpty() && !t.startsWith("#")) {
                fresh += resolveUri(source.uri, t) to pendingDuration
                pendingDuration = 0.0
            }
        }
        for ((uri, dur) in fresh) {
            if (uri in seenUris) continue
            val name = "seg-${segments.size}.ts"
            val file = File(dir, name)
            if (downloadTo(uri, file)) {
                seenUris += uri
                synchronized(segments) {
                    segments += Segment(name, dur, totalMs)
                    totalMs += (dur * 1000).toLong()
                }
                prune()
                writeIndex(indexFile, segments, 0)
            }
        }
    }

    private fun prune() {
        synchronized(segments) {
            var cut = 0L
            while (segments.size > 1 && totalMs - cut > WINDOW_MS) {
                val first = segments.first()
                cut += (first.durationSec * 1000).toLong()
                try {
                    File(dir, first.name).delete()
                } catch (_: Exception) {
                }
                segments.removeAt(0)
            }
            totalMs -= cut
            pausePointMs = pausePointMs?.minus(cut)?.coerceAtLeast(0L)
        }
    }

    private fun writeIndex(file: File, segs: List<Segment>, sequenceBase: Int) {
        try {
            val sb = StringBuilder()
            sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
            val target = segs.maxOfOrNull { it.durationSec }?.toInt()?.coerceAtLeast(1) ?: 6
            sb.append("#EXT-X-TARGETDURATION:$target\n")
            sb.append("#EXT-X-MEDIA-SEQUENCE:$sequenceBase\n")
            for (seg in segs) {
                sb.append("#EXTINF:${seg.durationSec},\n${seg.name}\n")
            }
            file.writeText(sb.toString())
        } catch (_: Exception) {
        }
    }

    private suspend fun fetchText(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder().url(url)
            for ((k, v) in source.headers) builder.header(k, v)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadTo(url: String, file: File): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(url)
                for ((k, v) in source.headers) builder.header(k, v)
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext false
                    val body = resp.body ?: return@withContext false
                    body.byteStream().use { input ->
                        file.outputStream().use { out -> input.copyTo(out) }
                    }
                    true
                }
            } catch (_: Exception) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                false
            }
        }

    private fun resolveUri(base: String, ref: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        return try {
            java.net.URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }
}
