package com.zenotv.app.data

import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.player.HostCooldown

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Complete source import — the no-omissions rule (rule 12-أ).
 *
 * Three import methods, nothing else: m3u URL / m3u8 URL / local m3u
 * file. Every source is loaded in THREE phases:
 *  1. DISCOVERY — the whole list is scanned first and counted
 *     exactly (packages / channels / films / series). Nothing is
 *     stored yet.
 *  2. LOAD — every single discovered entry is stored, in batches,
 *     with progress. No limits, no truncation, no silently dropped
 *     entries: duplicate names, duplicate URLs, missing logos and
 *     unusual characters are all kept.
 *  3. VERIFICATION — the database is counted again per kind and
 *     the loaded totals must EXACTLY match the discovered counts.
 *     Any difference is a FAILURE: the transaction is rolled back
 *     and [ImportProgress.Failed] is reported, never hidden.
 *
 * Management is preserved (§41): on re-import, items are matched
 * by their natural key (profile + URL + title + source group,
 * occurrence among duplicates), so their ids — and therefore
 * their hidden / locked / order / current package and their
 * favorites — survive a refresh. Items the provider removed are
 * deleted; brand-new provider packages appear at the end and stay
 * visible when [Prefs.newPackagesVisible] is on.
 *
 * An m3u8 URL can be a channel LIST or a single HLS stream. The
 * content decides ([M3uParser.ParseResult.mediaPlaylist]): a media
 * playlist becomes ONE channel; a list is imported as a list.
 * No EPG is ever fetched (no x-tvg-url, no guide).
 *
 * Everything runs on Dispatchers.IO with progress callbacks; the UI
 * only renders what the callbacks report.
 */
object SourceImporter {

    data class SourceCounts(
        val channels: Int,
        val films: Int,
        val series: Int,
        val packages: Int = 0
    ) {
        val total: Int get() = channels + films + series + packages
        val itemsTotal: Int get() = channels + films + series
    }

    data class ImportResult(
        val profileId: String,
        val discovered: SourceCounts,
        val loaded: SourceCounts,
        val malformed: Int,
        /** T4/T5: the stale prune was skipped (guard tripped) —
         *  old rows were kept on purpose, so loaded may exceed
         *  discovered. The UI says so with a second toast. */
        val pruneSkipped: Boolean = false
    )

    sealed class ImportProgress {
        /** T-010: download phase — bytes copied to the temp file so far. */
        data class Downloading(val bytes: Long, val total: Long?) : ImportProgress()
        data class Discovering(val scanned: Int, val bytesRead: Long = 0L) : ImportProgress()
        data class Discovered(val counts: SourceCounts, val malformed: Int) : ImportProgress()
        data class Loading(val loaded: Int, val total: Int, val bytesRead: Long = 0L) : ImportProgress()
        /**
         * Write phase (v1.0.3): rows are being saved to Room, in
         * batches of 500. The bar left the user at "100%" with no
         * movement while the (long) write ran — Saving keeps it
         * moving with its own label until verification starts.
         */
        data class Saving(val done: Int, val total: Int) : ImportProgress()
        /** Verification phase (v1.0.3): counts are read back from Room. */
        object Verifying : ImportProgress()
        data class Done(
            val counts: SourceCounts,
            val loaded: SourceCounts,
            val malformed: Int,
            val exactMatch: Boolean,
            /** T-033: the server answered 304 — the list did not
             *  change, so nothing was parsed, written or deleted. */
            val notModified: Boolean = false,
            /** T4/T5: the stale prune was skipped — see [ImportResult]. */
            val pruneSkipped: Boolean = false
        ) : ImportProgress()
        data class Failed(val message: String) : ImportProgress()
    }

    private const val BATCH = 500

    /** Streaming import batch: entries held in memory at once (v1.0.5). */
    private const val LOAD_BATCH = 1000

    /** Stale-sweep id page size (v1.0.5). */
    private const val ID_PAGE = 1000

    /**
     * Stall guard (v1.0.6): no progress emission for this long
     * means the import is stuck — a hung Room write, a dead
     * reader, a parser spin the UI watchdog cannot see — and the
     * import must fail loudly with the last counts instead of
     * standing on the loading page for ever. 90 s is far above
     * any legitimate gap between emissions (a 1000-entry batch
     * with its database writes takes seconds even on a slow
     * phone; the heartbeat below emits at least every 1000
     * scanned lines). The UI watchdog (45 s, AddListActivity)
     * fires first in the normal case; this is the backstop for
     * when the activity is gone or its handler is not running.
     */
    internal const val STALL_TIMEOUT_MS = 90_000L

    /**
     * v1.0.6 — the import made no progress for [STALL_TIMEOUT_MS].
     * Carries the last counts so the failure message can say
     * exactly where it stopped («… à X / Y»).
     */
    internal class ImportStalledException(val loaded: Int, val total: Int) :
        IllegalStateException("import stalled at $loaded / $total")

    /**
     * T-01 (Worker E): headers deadline for the list hop, ms. The
     * download runs first and alone; a server that never answers
     * headers fails here instead of hanging the import.
     */
    internal const val RESPONSE_DEADLINE_MS = 4_000L

    /**
     * Outcome of the streaming load: the counts read back plus
     * whether the stale prune was skipped (T4/T5 guard).
     */
    internal data class LoadOutcome(val counts: SourceCounts, val pruneSkipped: Boolean)

    /**
     * Non-standard HTTP status some Xtream-style provider servers
     * return on `get.php` M3U export even with a VALID playlist in
     * the body (see [importM3uUrl]). Accepted as success, per the
     * coach's direct order. 884 is not an IANA-registered code.
     */
    internal const val HTTP_884_ACCEPTED = 884

    /**
     * Pure formatter for the server-error snippet shown in the UI
     * on a failed import: first ~300 chars of the server's answer,
     * all whitespace runs collapsed to a single space, trimmed.
     * UI-ONLY — the result must never be sent to ErrorReporter.
     * Pure (no Android / no OkHttp) so it is unit-testable with
     * plain kotlinc.
     */
    internal fun serverErrorSnippet(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.take(300).replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Short French failure message for the UI — NEVER the raw
     * exception message: SQLite / network messages embed the full
     * SQL statement (on 2026-11-30 a "too many SQL variables"
     * message carried the whole DELETE with ~150 000 "?"
     * placeholders and filled the screen with red "?" marks) or
     * the URL. Only the error TYPE is logged (class name, no
     * message, no SQL, no URL) for diagnostics. UI-only, and the
     * import path still never calls ErrorReporter.
     */
    internal fun safeImportMessage(e: Exception): String = safeImportMessage(e as Throwable)

    /**
     * Throwable overload (v1.0.4): an Error during import (e.g. an
     * OutOfMemoryError on a 150 000-entry list) must surface as a
     * clear Failed message — never kill the process silently and
     * strand the user on an empty Live TV that looks like success.
     * Only the error TYPE is logged, never the message (it can
     * embed SQL or a URL).
     */
    /**
     * T-011 — classified failure messages: the user sees WHAT went
     * wrong and what to do, not a generic "try again". Only the
     * error TYPE is logged, never the message (it can embed SQL or
     * a URL). UI-only, and the import path still never calls
     * ErrorReporter.
     */
    internal fun safeImportMessage(t: Throwable): String {
        android.util.Log.e("SourceImporter", "import failed: ${t.javaClass.simpleName}")
        return when (t) {
            is android.database.sqlite.SQLiteException ->
                "Échec de l'enregistrement : veuillez réessayer"
            is java.net.SocketTimeoutException ->
                "Le serveur met trop de temps à répondre — vérifiez votre connexion et réessayez"
            is java.net.UnknownHostException ->
                "Serveur introuvable : vérifiez l'adresse et votre connexion"
            is java.net.ConnectException ->
                "Impossible de joindre le serveur : vérifiez l'adresse et réessayez"
            is javax.net.ssl.SSLException ->
                "Connexion sécurisée refusée par le serveur"
            is java.io.FileNotFoundException ->
                "Fichier introuvable : vérifiez le chemin"
            is java.io.IOException ->
                "Échec du chargement : vérifiez votre connexion et réessayez"
            is OutOfMemoryError ->
                "Liste trop lourde pour la mémoire de l'appareil"
            else -> "Échec du chargement : veuillez réessayer"
        }
    }

    /** Reads at most [maxChars] chars of an OkHttp body (error path only). */
    private fun readFirstChars(body: okhttp3.ResponseBody?, maxChars: Int): String {
        if (body == null) return ""
        return try {
            body.charStream().use { r ->
                val buf = CharArray(maxChars)
                var read = 0
                while (read < maxChars) {
                    val n = r.read(buf, read, maxChars - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read)
            }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Peeks at the first chars of a [BufferedReader] WITHOUT consuming
     * it (mark/reset): the snippet for a failed 884 import. Returns
     * "" when the stream is empty or the peek fails. The caller must
     * pass a reader that supports marking (the import reader does).
     */
    private fun peekSnippet(reader: BufferedReader): String {
        return try {
            reader.mark(512)
            val buf = CharArray(400)
            var read = 0
            while (read < buf.size) {
                val n = reader.read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            try {
                reader.reset()
            } catch (_: Exception) {
                // Reset failed: the peeked chars are lost to the
                // parser — report no snippet rather than crash.
                return ""
            }
            serverErrorSnippet(String(buf, 0, read))
        } catch (_: Exception) {
            ""
        }
    }

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        // Redirects are followed explicitly (v1.0.3: a list link may
        // answer 301/302 to the real list — OkHttp's default is to
        // follow, but the behaviour is load-bearing here, so it is
        // pinned rather than left implicit).
        .followRedirects(true)
        .followSslRedirects(true)
        // v1.0.4: EXACTLY one request per import — no automatic
        // retry. The provider server answers 884 intermittently
        // (rate-limit / instability, seen 2026-11-30: one 200 with
        // a real list, then 884 + empty body most of the time);
        // fast repeated retries can only trigger its ban. On
        // failure the user retries manually from the add screen.
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        // T-007: per-read idle timeout 20 s + a 120 s total call
        // cap. readTimeout is per-read IDLE time: a slow server
        // that keeps trickling bytes is never cut mid-download —
        // only a stalled connection is. The call cap bounds the
        // whole download (a 150 000-entry list at a crawl still
        // finishes inside it; a dead connection does not hang
        // the import for ever).
        // T-110: this client is the import pool — its own instance,
        // never shared with playback (ExoEngine builds its own
        // OkHttpDataSource client), so a huge download cannot
        // starve the player of connections.
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    // ------------------------------------------------------------------
    // Download helpers (v1.0.7): cooldown, probe, conditional fetch,
    // byte progress, diagnostics, truncated-list detection.
    // ------------------------------------------------------------------

    /** T-005: host cooldowns, process-local (see HostCooldown). */
    private val hostCooldown = HostCooldown()

    private fun hostOf(url: String): String = try {
        java.net.URI(url).host?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }

    /**
     * T-112 — redact a URL before it is ever logged: userinfo,
     * tokens, passwords, MACs and keys in the query or the path
     * are replaced by `***`. The URL itself is never logged
     * unredacted on the import path. Pure, unit-tested.
     */
    internal fun redactUrl(url: String): String {
        var out = url
        // userinfo: scheme://user:pass@host → scheme://***@host
        out = out.replace(Regex("://[^/@\\s]+@"), "://***@")
        // sensitive query / path params: name=value → name=***
        val sensitive = Regex(
            "(?i)(token|password|passwd|pass|mac|username|user|api[-_]?key|key|secret|auth)=[^&\\s/]*"
        )
        out = sensitive.replace(out) { it.groupValues[1] + "=***" }
        return out
    }

    /**
     * T-009 — true when the downloaded file looks cut short: its
     * last line is an `#EXTINF` with no URL after it, or its last
     * line is another `#` directive with no trailing newline (a
     * list that ends mid-directive). A media playlist ending with
     * `#EXT-X-ENDLIST` is complete, with or without a newline.
     * Pure file read (last 4 KiB only), unit-tested.
     */
    internal fun tailLooksCut(file: java.io.File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        return try {
            val size = file.length()
            val take = minOf(size, 4096L).toInt()
            val buf = ByteArray(take)
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(size - take)
                raf.readFully(buf)
            }
            val text = String(buf, Charsets.UTF_8)
            val endsWithNewline = text.endsWith("\n")
            val lastLine = text.substringAfterLast('\n').trim()
            if (lastLine.startsWith("#EXTINF")) return true
            if (!endsWithNewline && lastLine.startsWith("#") &&
                lastLine != "#EXT-X-ENDLIST"
            ) return true
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Counts bytes pulled through the stream (T-010 progress). */
    private class CountingInputStream(
        input: java.io.InputStream, private val counter: AtomicLong
    ) : java.io.FilterInputStream(input) {
        override fun read(): Int {
            val b = super.read()
            if (b >= 0) counter.addAndGet(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) counter.addAndGet(n.toLong())
            return n
        }
    }

    /** One downloaded list (temp file) + its response validators. */
    private data class DownloadedList(
        val file: java.io.File,
        val contentType: String?,
        val forceSingleStream: Boolean,
        val httpFailure: Pair<Int, String>?,
        /** T-033: validators the server sent with this response. */
        val etag: String?,
        val lastModified: String?
    )

    /** Result of one HTTP attempt (T-006 / T-032 / T-033). */
    private sealed class DownloadOutcome {
        data class Ok(val downloaded: DownloadedList) : DownloadOutcome()
        /** T-033: HTTP 304 — the list did not change. */
        object NotModified : DownloadOutcome()
        /** Empty 884 body (T-006: one delayed last request follows). */
        object Empty884 : DownloadOutcome()
        data class Failed(
            val message: String,
            /** The server refused (429 / 503 / 884): T-005 cooldown applies. */
            val refused: Boolean = false,
            val code: Int = 0,
            val retryAfterSeconds: Long? = null
        ) : DownloadOutcome()
    }

    /**
     * One HTTP attempt for a list URL. Emits [ImportProgress.Downloading]
     * every 256 KiB or 150 ms while copying to the temp file (T-010).
     * Sends the conditional validators when known (T-033) and the
     * override UA when given (T-032). Never throws: every failure is
     * a [DownloadOutcome]. T-111: one diagnostics line at the end
     * (code, length, encoding, time-to-first-byte, bytes/s, REDACTED
     * url) — Log only, never ErrorReporter.
     */
    private suspend fun downloadOnce(
        url: String,
        etag: String?,
        lastModified: String?,
        uaOverride: String?,
        onProgress: (ImportProgress) -> Unit
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val reqBuilder = Request.Builder().url(url)
        if (etag != null) reqBuilder.header("If-None-Match", etag)
        if (lastModified != null) reqBuilder.header("If-Modified-Since", lastModified)
        if (uaOverride != null) reqBuilder.header("User-Agent", uaOverride)
        val req = reqBuilder.build()
        // T-01 (Worker E): 4 s deadline on the headers hop. The
        // call runs on IO and is cancelled on timeout (a blocking
        // execute() alone would ignore withTimeout); the response
        // body streams to the temp file afterwards, outside this
        // deadline.
        val call = http.newCall(req)
        val firstResp = try {
            withTimeout(RESPONSE_DEADLINE_MS) {
                withContext(Dispatchers.IO) { call.execute() }
            }
        } catch (e: TimeoutCancellationException) {
            call.cancel()
            return@withContext DownloadOutcome.Failed(
                "Échec du chargement : vérifiez votre connexion et réessayez"
            )
        }
        try {
            firstResp.use { resp ->
                val ttfbMs = SystemClock.elapsedRealtime() - t0
                val total = resp.header("Content-Length")?.toLongOrNull()
                // T-033: the list did not change — success, no body.
                if (resp.code == 304) {
                    android.util.Log.d(
                        "SourceImporter",
                        "download 304 not-modified ttfb=${ttfbMs}ms url=${redactUrl(url)}"
                    )
                    return@withContext DownloadOutcome.NotModified
                }
                if (!resp.isSuccessful && resp.code != HTTP_884_ACCEPTED) {
                    val snippet = serverErrorSnippet(readFirstChars(resp.body, 400))
                    val msg = if (snippet.isEmpty()) "HTTP ${resp.code}"
                    else "HTTP ${resp.code} — $snippet"
                    val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                    val refused = resp.code == 429 || resp.code == 503
                    android.util.Log.d(
                        "SourceImporter",
                        "download failed code=${resp.code} ttfb=${ttfbMs}ms url=${redactUrl(url)}"
                    )
                    return@withContext DownloadOutcome.Failed(
                        msg, refused, resp.code, retryAfter
                    )
                }
                val rawStream = resp.body?.byteStream()
                if (rawStream == null) {
                    return@withContext DownloadOutcome.Failed("Réponse vide du serveur")
                }
                val tmp = try {
                    createImportTempFile()
                } catch (e: Exception) {
                    return@withContext DownloadOutcome.Failed(safeImportMessage(e))
                }
                try {
                    var copied = 0L
                    var lastEmitMs = SystemClock.elapsedRealtime()
                    val buf = ByteArray(8192)
                    rawStream.buffered().use { input ->
                        tmp.outputStream().buffered().use { out ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                val now = SystemClock.elapsedRealtime()
                                if (copied % (256 * 1024) < 8192 ||
                                    now - lastEmitMs >= 150
                                ) {
                                    lastEmitMs = now
                                    onProgress(ImportProgress.Downloading(copied, total))
                                }
                            }
                        }
                    }
                    val totalMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
                    val rate = copied * 1000 / totalMs
                    android.util.Log.d(
                        "SourceImporter",
                        "download code=${resp.code} len=$copied " +
                            "enc=${resp.header("Content-Encoding") ?: "-"} " +
                            "ttfb=${ttfbMs}ms ${rate}B/s url=${redactUrl(url)}"
                    )
                    if (copied == 0L) {
                        tmp.delete()
                        return@withContext if (resp.code == HTTP_884_ACCEPTED) {
                            DownloadOutcome.Empty884
                        } else {
                            DownloadOutcome.Failed("Réponse vide du serveur")
                        }
                    }
                    // T-009: a cut-short list fails here, with a
                    // clear message and no fast automatic retry.
                    if (tailLooksCut(tmp)) {
                        tmp.delete()
                        return@withContext DownloadOutcome.Failed(
                            "Liste incomplète : le téléchargement semble coupé — veuillez réessayer"
                        )
                    }
                    val contentType = resp.header("Content-Type")
                    val forceSingle = try {
                        java.io.FileInputStream(tmp).buffered().use { buffered ->
                            looksLikeRawStream(buffered, contentType)
                        }
                    } catch (_: Exception) {
                        false
                    }
                    var httpFailure: Pair<Int, String>? = null
                    if (resp.code == HTTP_884_ACCEPTED) {
                        httpFailure = HTTP_884_ACCEPTED to
                            peekSnippetFromFile(tmp, contentType)
                    }
                    DownloadOutcome.Ok(
                        DownloadedList(
                            tmp, contentType, forceSingle, httpFailure,
                            resp.header("ETag"), resp.header("Last-Modified")
                        )
                    )
                } catch (e: Throwable) {
                    tmp.delete()
                    throw e
                }
            }
        } catch (e: Throwable) {
            DownloadOutcome.Failed(safeImportMessage(e))
        }
    }

    /**
     * T-032 — light probe with the fallback browser UA: the first
     * 1024 bytes of the list. True only when the server answers
     * with a playlist (HTTP 200/206 + `#EXTM3U` or a playlist
     * Content-Type). A failed probe means the browser UA does not
     * help either — no full retry follows.
     */
    private suspend fun probeWithBrowserUa(url: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url)
                    .header("Range", "bytes=0-1023")
                    .header("User-Agent", VlcUserAgent.FALLBACK_BROWSER_UA)
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@withContext false
                    val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                    if ("mpegurl" in ct || "m3u" in ct) return@withContext true
                    val body = resp.body ?: return@withContext false
                    val bytes = body.byteStream().use { it.readNBytes(1024) }
                    val head = String(bytes, Charsets.UTF_8)
                    head.startsWith("#EXTM3U")
                }
            } catch (_: Exception) {
                false
            }
        }

    /**
     * T-113 — index drop for a first import: on a profile whose
     * tables are empty, non-unique indexes on the catalog tables
     * are dropped before the write phase (bulk inserts run
     * without maintaining them) and recreated after the load,
     * followed by ANALYZE. Best-effort: any failure returns an
     * empty list and the import proceeds with its indexes.
     * Returns the CREATE statements needed to restore them.
     */
    private fun dropImportIndexes(db: AppDatabase): List<String> {
        val sqls = mutableListOf<String>()
        try {
            val conn = db.openHelper.writableDatabase
            val cursor = conn.query(
                "SELECT name, sql FROM sqlite_master WHERE type = 'index' " +
                    "AND tbl_name IN ('channels','movies','series','episodes','packages') " +
                    "AND sql IS NOT NULL"
            )
            cursor.use {
                while (it.moveToNext()) {
                    val name = it.getString(0) ?: continue
                    val sql = it.getString(1) ?: continue
                    if (sql.isBlank()) continue
                    sqls += sql
                    try {
                        conn.execSQL("DROP INDEX IF EXISTS \"$name\"")
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return sqls
    }

    private fun restoreImportIndexes(db: AppDatabase, sqls: List<String>) {
        if (sqls.isEmpty()) return
        try {
            val conn = db.openHelper.writableDatabase
            for (sql in sqls) {
                try {
                    conn.execSQL(sql)
                } catch (_: Exception) {
                }
            }
            try {
                conn.execSQL("ANALYZE")
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Text reader for a playlist byte stream, encoding-aware (v1.0.3).
     * The type of a list is NEVER decided from its URL extension, so
     * its bytes must be readable whatever the server sends: a BOM
     * selects the charset (UTF-8 / UTF-16LE / UTF-16BE); otherwise
     * the Content-Type charset is honoured (windows-1252 /
     * ISO-8859-1 and friends); otherwise UTF-8. The stream is only
     * peeked (mark/reset), never consumed — parsing still streams.
     * Pure JDK, unit-testable with plain kotlinc.
     */
    internal fun playlistReader(
        input: java.io.InputStream, contentType: String?
    ): BufferedReader {
        val buffered = if (input is java.io.BufferedInputStream) input
        else java.io.BufferedInputStream(input)
        buffered.mark(8)
        val head = ByteArray(4)
        var n = 0
        while (n < 4) {
            val r = buffered.read(head, n, 4 - n)
            if (r < 0) break
            n += r
        }
        buffered.reset()
        // Java's UTF-8 / UTF-16LE decoders do NOT swallow the BOM —
        // it would surface as a leading U+FEFF character. Consume
        // it here so every downstream reader sees a clean stream
        // (the parser strips a stray U+FEFF per line as a second
        // layer of defence).
        var hasBom = false
        val charset: java.nio.charset.Charset = when {
            n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() &&
                head[2] == 0xBF.toByte() -> {
                hasBom = true
                Charsets.UTF_8
            }
            n >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte() -> {
                hasBom = true
                Charsets.UTF_16LE
            }
            n >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte() -> {
                hasBom = true
                Charsets.UTF_16BE
            }
            else -> charsetFromContentType(contentType) ?: Charsets.UTF_8
        }
        // BufferedReader (not a bare InputStreamReader): its mark(1)
        // / reset() replays the one peeked char from its own char
        // buffer, so the BOM check can never invalidate the stream.
        val reader = buffered.reader(charset).buffered()
        if (hasBom) {
            reader.mark(1)
            if (reader.read() != 0xFEFF) reader.reset()
        }
        return reader
    }

    /** Charset from a `Content-Type: …; charset=…` header, if usable. */
    internal fun charsetFromContentType(contentType: String?): java.nio.charset.Charset? {
        val ct = contentType ?: return null
        val m = Regex("charset=([^;\\s\"']+)").find(ct) ?: return null
        return try {
            java.nio.charset.Charset.forName(m.groupValues[1].trim())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * True when the peeked bytes are a RAW stream, not a playlist
     * text (v1.0.3): a video Content-Type, or MPEG-TS sync
     * bytes (0x47 at offsets 0, 188, 376). A text error page
     * ("Provider says: access denied…") is NOT a stream — it must
     * still fail with a clear message, never become a phantom
     * channel. Pure JDK, unit-testable with plain kotlinc.
     */
    internal fun looksLikeRawStream(
        stream: java.io.BufferedInputStream, contentType: String?
    ): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct.startsWith("video/")) return true
        return try {
            stream.mark(2048)
            val buf = ByteArray(1024)
            var read = 0
            while (read < buf.size) {
                val n = stream.read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            stream.reset()
            read >= 377 && buf[0] == 0x47.toByte() &&
                buf[188] == 0x47.toByte() && buf[376] == 0x47.toByte()
        } catch (_: Exception) {
            try {
                stream.reset()
            } catch (_: Exception) {
            }
            false
        }
    }

    /** Default package when an entry has no group-title: "Sans groupe"
     *  — NEVER the profile/list name. A missing group must never
     *  create a phantom package (or item) named after the list. */
    private fun defaultPackageName(kind: PackageKind): String = "Sans groupe"

    // ------------------------------------------------------------------
    // Primary API — import into an existing profile
    // ------------------------------------------------------------------

    /**
     * Where a downloaded list is staged (v1.0.5): the HTTP body
     * is streamed to this temp file (never held in memory), then
     * the import reads the file twice — discovery, then load.
     * The file is deleted when the import ends, success or not.
     * ([DownloadedList] itself lives with the download helpers
     * above — it also carries the T-033 validators.)
     */

    /**
     * Temp file for one download. `File.createTempFile` with no
     * directory uses `java.io.tmpdir`, which on Android is the
     * app's cache dir — no new permission, and the OS may clear
     * it. Falls back to /data/local/tmp when that fails.
     * The file name is random (never a URL or list name).
     */
    /** T-100 — startup cleanup of interrupted downloads (IPVIO
     *  cleanupStale pattern): import temp files (`zeno-tv-import-*`
     *  `.m3u`) and `.part` / `.tmp` partials older than 2 days are
     *  deleted from the cache dir. Never touches a complete file or
     *  one in use: import temp files are random-named and only ever
     *  written by a finished import, and anything younger than 2
     *  days is left alone. Best-effort — never throws, never blocks
     *  startup. Returns the number of files removed. */
    fun cleanupStalePartials(cacheDir: java.io.File): Int {
        val maxAgeMs = 2L * 24 * 60 * 60 * 1000
        val cutoff = System.currentTimeMillis() - maxAgeMs
        var removed = 0
        try {
            val files = cacheDir.listFiles() ?: return 0
            for (f in files) {
                try {
                    if (!f.isFile) continue
                    if (f.lastModified() > cutoff) continue
                    val name = f.name
                    val stalePartial = name.startsWith("zeno-tv-import-") ||
                        name.endsWith(".part") || name.endsWith(".tmp")
                    if (stalePartial && f.delete()) removed++
                } catch (_: Exception) {
                    // One bad entry never stops the sweep.
                }
            }
        } catch (_: Exception) {
        }
        return removed
    }

    private fun createImportTempFile(): java.io.File {
        return try {
            java.io.File.createTempFile("zeno-tv-import-", ".m3u")
        } catch (_: Exception) {
            java.io.File.createTempFile(
                "zeno-tv-import-", ".m3u", java.io.File("/data/local/tmp")
            )
        }
    }

    /** First ~400 chars of a downloaded file, for a 884 failure message (UI-only). */
    private fun peekSnippetFromFile(file: java.io.File, contentType: String?): String {
        return try {
            playlistReader(java.io.FileInputStream(file), contentType).use { reader ->
                peekSnippet(reader)
            }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * m3u list from a URL (streamed — never held whole in memory).
     *
     * HTTP 884 (v1.0.3 — coach's direct order): 884 is NOT a
     * standard HTTP code; it is a custom code returned by some
     * Xtream-style provider servers on `get.php?...` even when
     * the body IS a valid playlist. The request DID reach the
     * server, so 884 is treated as SUCCESS here: the body is
     * downloaded and parsed as a list through the exact same
     * [importReader] path as any 2xx answer. If the 884 body
     * does not parse as a list, the failure message still shows
     * the code and a short excerpt of the server's answer —
     * «HTTP 884 — <excerpt>», or «HTTP 884 — réponse vide du
     * serveur» for a bare 884 (coach's order 2026-11-30 11:25:
     * he wants to see what the server said) — so the 884 code
     * is ALWAYS visible in the message. Same privacy rule:
     * UI-only, never sent to ErrorReporter.
     *
     * What a list link may be (v1.0.3 — coach's order: ALL
     * m3u/m3u8 links, every extension): a plain `.m3u` / `.m3u8`
     * URL, an Xtream-style `get.php?...&output=m3u8` /
     * `output=ts` URL, an extensionless URL, http or https, with
     * redirects. The TYPE is NEVER decided from the URL
     * extension — only the fetched CONTENT decides (see
     * [importReader]): a body starting with `#EXTM3U` is a
     * list; HLS `#EXT-X-…` markers without channel `#EXTINF`
     * lines are a single media playlist; a raw stream body
     * (MPEG-TS sync bytes or a video Content-Type) is a single
     * channel. A text body that is none of those is a clear
     * error, never a phantom channel.
     *
     * Download (v1.0.5): the body is streamed to a temp file in
     * the cache dir ([DownloadedList]) and the HTTP response is
     * closed BEFORE the import starts — the import then reads
     * the file twice (discovery, then load) without a second
     * request. Exactly one request per import (v1.0.4): no
     * retry, no re-fetch. The temp file is deleted afterwards.
     *
     * Privacy (strict): the server-error snippet below is shown
     * in the UI ONLY (via [ImportProgress.Failed] → errorText).
     * It is NEVER sent to ErrorReporter — there is no
     * ErrorReporter call anywhere on the import path, and none
     * must ever be added here.
     */
    /**
     * Download + import of a list URL. The download is one HTTP
     * attempt ([downloadOnce]); on an empty 884 it gets ONE delayed
     * last request 5 s later (T-006); on a 403 (or a still-empty
     * 884) a light browser-UA probe may authorise one full retry
     * with that UA for this import only (T-032). A host that just
     * refused is not contacted at all (T-005). A 304 means the
     * list did not change: success without parse / write / delete
     * (T-033).
     */
    suspend fun importM3uUrl(
        profileId: String, url: String, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        if (url.isBlank()) {
            onProgress(ImportProgress.Failed("Adresse vide"))
            return@withContext null
        }
        // Never import into the void (see [requireProfileForImport]).
        if (!requireProfileForImport(db, profileId, onProgress)) {
            return@withContext null
        }
        val host = hostOf(url)
        // T-005: a host in cooldown fails immediately — no
        // connection is opened at all.
        val cooledMs = hostCooldown.remainingMs(host)
        if (cooledMs > 0) {
            onProgress(
                ImportProgress.Failed(
                    "Le serveur a refusé la dernière demande — " +
                        "réessayez dans ${cooledMs / 1000} s"
                )
            )
            deleteOrphanProfile(db, profileId)
            return@withContext null
        }
        val profile = db.profileDao().byId(profileId)
        var outcome = downloadOnce(
            url, profile?.etag, profile?.lastModified, null, onProgress
        )
        // T-006: an empty 884 gets one delayed last request, 5 s
        // later — a single last chance, not a fast retry loop.
        if (outcome is DownloadOutcome.Empty884) {
            kotlinx.coroutines.delay(5_000)
            outcome = downloadOnce(
                url, profile?.etag, profile?.lastModified, null, onProgress
            )
        }
        // T-032: a 403 (or a still-empty 884) smells like UA
        // filtering. Probe 1 KiB with the fallback browser UA;
        // only when the probe succeeds is the full download
        // retried with that UA, for this import only. The default
        // UA stays VLC everywhere else.
        if ((outcome is DownloadOutcome.Failed && outcome.code == 403) ||
            outcome is DownloadOutcome.Empty884
        ) {
            if (probeWithBrowserUa(url)) {
                outcome = downloadOnce(
                    url, profile?.etag, profile?.lastModified,
                    VlcUserAgent.FALLBACK_BROWSER_UA, onProgress
                )
            }
        }
        when (outcome) {
            is DownloadOutcome.NotModified -> {
                // T-033: the list did not change — success with
                // the stored counts, without parse / write /
                // delete. lastImportAt is refreshed via setCounts.
                val p = db.profileDao().byId(profileId)
                val counts = SourceCounts(
                    p?.channelsCount ?: 0, p?.filmsCount ?: 0,
                    p?.seriesCount ?: 0, p?.packagesCount ?: 0
                )
                if (p != null) {
                    db.profileDao().setCounts(
                        profileId, counts.packages, counts.channels,
                        counts.films, counts.series
                    )
                }
                onProgress(
                    ImportProgress.Done(
                        counts, counts, 0,
                        exactMatch = true, notModified = true
                    )
                )
                ImportResult(profileId, counts, counts, 0)
            }
            is DownloadOutcome.Ok -> {
                hostCooldown.clear(host)
                val downloaded = outcome.downloaded
                try {
                    importReader(
                        profileId, url,
                        { java.io.FileInputStream(downloaded.file) },
                        downloaded.contentType, db, onProgress,
                        downloaded.httpFailure, downloaded.forceSingleStream,
                        downloaded.etag, downloaded.lastModified
                    )
                } catch (e: Throwable) {
                    onProgress(ImportProgress.Failed(safeImportMessage(e)))
                    null
                } finally {
                    downloaded.file.delete()
                }
            }
            is DownloadOutcome.Failed -> {
                // T-005: a refusal cools the host (30 s, doubling
                // to 10 min; Retry-After wins when present).
                if (outcome.refused) {
                    hostCooldown.recordRefusal(host, outcome.retryAfterSeconds)
                }
                onProgress(ImportProgress.Failed(outcome.message))
                deleteOrphanProfile(db, profileId)
                null
            }
            is DownloadOutcome.Empty884 -> {
                hostCooldown.recordRefusal(host)
                onProgress(
                    ImportProgress.Failed(
                        "Le serveur a refusé (HTTP 884) — réponse vide"
                    )
                )
                deleteOrphanProfile(db, profileId)
                null
            }
        }
    }

    /**
     * m3u8 link: a channel list (imported as a list) or a single HLS
     * stream (imported as one channel). The content decides — the
     * URL extension never does. A raw stream body (no playlist text
     * at all) also becomes one channel.
     */
    suspend fun importM3u8Url(
        profileId: String, url: String, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = importM3uUrl(profileId, url, db, onProgress)

    /** Local m3u file on the device (SAF Uri, or file:// Uri). */
    suspend fun importLocalM3u(
        profileId: String, context: Context, uri: Uri, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        // Never import into the void (see [requireProfileForImport]).
        if (!requireProfileForImport(db, profileId, onProgress)) {
            return@withContext null
        }
        // A fresh stream per pass (v1.0.5): the file is read
        // twice — discovery, then load — straight from the Uri,
        // never copied to a temp file and never held in memory.
        // The first open also proves the file is readable before
        // the import starts.
        val openStream: () -> java.io.InputStream = {
            if (uri.scheme == "file") {
                java.io.FileInputStream(java.io.File(uri.path ?: ""))
            } else {
                context.contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("open failed")
            }
        }
        try {
            openStream().close()
        } catch (e: Exception) {
            android.util.Log.e("SourceImporter", "local import read failed: ${e.javaClass.simpleName}")
            onProgress(ImportProgress.Failed("Impossible de lire le fichier"))
            deleteOrphanProfile(db, profileId)
            return@withContext null
        }
        try {
            importReader(profileId, uri.toString(), openStream, null, db, onProgress)
        } catch (e: Throwable) {
            // Parse / load failures must land on the Failed path
            // (back to the add-list screen with a short message),
            // never escape as an uncaught exception — and never as
            // an uncaught Error either (v1.0.4).
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            null
        }
    }

    // The old create-then-import overloads were removed in the
    // integration pass: AddListActivity now creates the profile
    // first (ProfileRepository) and calls the primary API above, so
    // an edit re-imports into the SAME profile instead of creating
    // a new one (which failed at the 20-profile limit and lost
    // favorites / §41 state) — and a local file keeps the name the
    // user typed instead of "Fichier local".

    // ------------------------------------------------------------------
    // Shared parse + load
    // ------------------------------------------------------------------

    /**
     * The import NEVER assumes the profile exists (v1.0.5 —
     * profile creation itself crashes in v1.0.4, so a missing
     * or broken profile is a live possibility): the profile row
     * is checked before any read or write. When the row is
     * missing → clear Failed, nothing is written into the void
     * (writing rows for a nonexistent profile would only die
     * on the FK check, after the whole list was parsed). When
     * the row exists but is disabled → it is re-enabled: the
     * user just asked to import into this list, and a disabled
     * profile contributes nothing to any screen, so importing
     * into it without re-enabling would look exactly like the
     * empty-lists bug. (Creation itself lives in
     * ProfileRepository / the add UI, outside this file — this
     * check is the import side's defence, not a replacement.)
     */
    private suspend fun requireProfileForImport(
        db: AppDatabase, profileId: String, onProgress: (ImportProgress) -> Unit
    ): Boolean {
        val profile = db.profileDao().byId(profileId)
        if (profile == null) {
            onProgress(
                ImportProgress.Failed("Profil introuvable : veuillez créer la liste à nouveau")
            )
            return false
        }
        if (!profile.enabled) {
            db.profileDao().setEnabled(profileId, true)
        }
        return true
    }

    private suspend fun importReader(
        profileId: String, sourceRef: String, openStream: () -> java.io.InputStream,
        contentType: String?, db: AppDatabase, onProgress: (ImportProgress) -> Unit,
        httpFailure: Pair<Int, String>? = null,
        forceSingleStream: Boolean = false,
        /** T-033: validators of the response that produced this import. */
        newEtag: String? = null,
        newLastModified: String? = null
    ): ImportResult? {
        // Never import into the void (see [requireProfileForImport]).
        if (!requireProfileForImport(db, profileId, onProgress)) return null
        // T-010: bytes read across the two passes (discovery +
        // load), counted at the stream. Reset per pass so the
        // progress bar shows this pass's bytes, not both.
        val bytesRead = AtomicLong(0L)
        fun openCountedReader(): BufferedReader {
            bytesRead.set(0L)
            return playlistReader(CountingInputStream(openStream(), bytesRead), contentType)
        }
        // Phase 1 — DISCOVERY (streaming): the whole list is
        // counted exactly, keeping nothing but the counts.
        // Content decides the type (v1.0.3): `#EXTM3U` first →
        // list; HLS `#EXT-X-…` markers without channel `#EXTINF`
        // → one media-playlist stream; a raw stream
        // ([forceSingleStream]) → one channel. Anything else
        // that parses to zero entries is a clear error, never a
        // phantom.
        if (forceSingleStream) {
            val single = singleChannelEntry(sourceRef)
            val discovered = SourceCounts(channels = 1, films = 0, series = 0, packages = 1)
            onProgress(ImportProgress.Discovered(discovered, 0))
            return runStreamingLoad(
                profileId, db, onProgress, null, single, discovered, 0, 1,
                newEtag, newLastModified
            )
        }
        val discovery: M3uParser.Discovery
        try {
            discovery = openCountedReader().use { reader ->
                M3uParser.discover(reader) { scanned ->
                    onProgress(ImportProgress.Discovering(scanned, bytesRead.get()))
                }
            }
        } catch (e: Throwable) {
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            deleteOrphanProfile(db, profileId)
            return null
        }
        if (discovery.mediaPlaylist) {
            val single = singleChannelEntry(sourceRef)
            val discovered = SourceCounts(channels = 1, films = 0, series = 0, packages = 1)
            onProgress(ImportProgress.Discovered(discovered, discovery.malformed))
            return runStreamingLoad(
                profileId, db, onProgress, null, single,
                discovered, discovery.malformed, 1,
                newEtag, newLastModified
            )
        }
        if (discovery.totalEntries == 0) {
            // A real failure: show a clear error and STOP here.
            // Nothing is stored, no profile is left with zero
            // items, and the UI never opens an empty Live TV.
            // 884 case (coach's order 2026-11-30 11:25): the code
            // + the server's own words are ALWAYS shown, so the
            // coach sees what the server said. The snippet is
            // UI-only and is never sent to ErrorReporter.
            val msg = if (httpFailure != null) {
                val (code, snippet) = httpFailure
                if (snippet.isNotEmpty()) "HTTP $code — $snippet"
                else "Le serveur a refusé (HTTP $code) — réponse vide"
            } else if (discovery.malformed > 0) {
                "Liste illisible : ${discovery.malformed} entrée(s) sans adresse, " +
                    "aucune chaîne trouvée"
            } else {
                "Liste vide : aucune chaîne, aucun film, aucune série trouvée"
            }
            onProgress(ImportProgress.Failed(msg))
            deleteOrphanProfile(db, profileId)
            return null
        }
        val discovered = SourceCounts(
            channels = discovery.channels, films = discovery.films,
            series = discovery.series, packages = discovery.packages
        )
        onProgress(ImportProgress.Discovered(discovered, discovery.malformed))
        return runStreamingLoad(
            profileId, db, onProgress, ::openCountedReader, null,
            discovered, discovery.malformed, discovery.totalEntries,
            newEtag, newLastModified
        ) { bytesRead.get() }
    }

    /**
     * Phases 2 + 3 — streaming load + verification. The load
     * runs in ONE transaction (all-or-nothing, as before) that
     * never holds more than the current 1000-entry batch in
     * memory (plus the bounded matching / kept-id state — see
     * [loadStreaming]); a failure rolls everything back.
     * Then the GOLDEN RULE (v1.0.4, strengthened v1.0.5): the
     * rows are re-read AFTER commit, outside any transaction —
     * counts AND at least one row of each present kind, read
     * through the same paged queries the UI reads — before Done
     * is ever emitted. A failed import deletes an orphan profile
     * (R-00B) so no empty profile is left behind.
     */
    private suspend fun runStreamingLoad(
        profileId: String, db: AppDatabase, onProgress: (ImportProgress) -> Unit,
        openReader: (() -> BufferedReader)?, singleEntry: M3uParser.M3uEntry?,
        discovered: SourceCounts, malformed: Int, totalEntries: Int,
        /** T-033: validators to store on success (null = none sent). */
        newEtag: String? = null,
        newLastModified: String? = null,
        /** T-010: bytes read in the current pass (null = unknown). */
        byteCounter: (() -> Long)? = null
    ): ImportResult? {
        val outcome: LoadOutcome
        try {
            outcome = db.withTransaction {
                loadStreaming(
                    db, profileId, openReader, singleEntry,
                    discovered, totalEntries, malformed, onProgress,
                    newEtag, newLastModified, byteCounter
                )
            }
        } catch (e: Throwable) {
            // v1.0.6: a stalled import names where it stopped
            // («… à X / Y») instead of the generic message — the
            // user (and the next diagnosis) must see the exact
            // point, and the orphan profile is still deleted.
            val msg = if (e is ImportStalledException) {
                "Chargement interrompu à ${e.loaded} / ${e.total} — veuillez réessayer"
            } else {
                safeImportMessage(e)
            }
            onProgress(ImportProgress.Failed(msg))
            deleteOrphanProfile(db, profileId)
            return null
        }
        // GOLDEN RULE (v1.0.4 — the 2026-11-30 empty-screens bug):
        // the loading page must NEVER advance on a transaction
        // receipt alone. Re-read the rows from the database AFTER
        // the transaction committed — a fresh read, outside the
        // transaction — and only report Done when the profile row
        // exists AND the counts read back match the discovered
        // counts AND at least one item is really stored (and
        // readable through the UI's paged queries). Any mismatch
        // is a FAILURE: back to the add screen with a clear
        // message, never an empty Live TV that looks like
        // success. The caller deletes the empty profile on
        // Failed, so no phantom profile stays.
        // T4/T5: when the prune was skipped, old rows stay on
        // purpose — the gate compares counts >= discovered
        // per kind instead of == (the surplus is protected old
        // content, not a failure).
        val loaded = outcome.counts
        val pruneSkipped = outcome.pruneSkipped
        if (!verifyCommitted(db, profileId, discovered, pruneSkipped)) {
            onProgress(
                ImportProgress.Failed("Échec de l'enregistrement : veuillez réessayer")
            )
            deleteOrphanProfile(db, profileId)
            return null
        }
        // R-11: exactMatch is computed, never a literal — both
        // gates above already guarantee it, but the flag must
        // say what was actually checked. With a skipped prune
        // the discovered items are all saved (verify passed),
        // so the import is exact for what was discovered.
        val exactMatch = pruneSkipped || loaded == discovered
        if (!exactMatch) {
            onProgress(
                ImportProgress.Failed("Échec de l'enregistrement : veuillez réessayer")
            )
            deleteOrphanProfile(db, profileId)
            return null
        }
        onProgress(
            ImportProgress.Done(
                discovered, loaded, malformed, exactMatch,
                pruneSkipped = pruneSkipped
            )
        )
        return ImportResult(profileId, discovered, loaded, malformed, pruneSkipped)
    }

    /**
     * Post-commit gate (v1.0.5 — strengthened): fresh reads
     * OUTSIDE any transaction. Counts must match AND at least
     * one row of each present kind must be readable through the
     * paged queries that read the same tables / entities the UI
     * reads (channels / movies / series / episodes by profile).
     * A count can pass while a row is unreadable; a row read
     * proves the commit is visible through Room. The UI's
     * full-library load is deliberately NOT used here — it
     * would OOM on a 150 000-row library.
     */
    private suspend fun verifyCommitted(
        db: AppDatabase, profileId: String, discovered: SourceCounts,
        pruneSkipped: Boolean = false
    ): Boolean {
        return try {
            db.profileDao().byId(profileId) ?: return false
            val catalog = db.catalogDao()
            val counts = SourceCounts(
                channels = catalog.countChannelsByProfile(profileId),
                films = catalog.countMoviesByProfile(profileId),
                series = catalog.countSeriesByProfile(profileId),
                packages = catalog.countProviderPackagesByProfile(profileId)
            )
            // T4/T5: a skipped prune keeps old rows — counts may
            // exceed discovered per kind; only a shortfall fails.
            val countsOk = if (pruneSkipped) {
                counts.channels >= discovered.channels &&
                    counts.films >= discovered.films &&
                    counts.series >= discovered.series &&
                    counts.packages >= discovered.packages
            } else {
                counts == discovered
            }
            if (!countsOk || discovered.itemsTotal <= 0) return false
            // Packages too: the screens derive their package
            // lists from the packages table, so at least one
            // provider package must be readable when any was
            // discovered (a count can pass while the rows the UI
            // groups by are gone).
            if (discovered.packages > 0 &&
                catalog.packagesByProfile(profileId)
                    .none { !it.userCreated }
            ) return false
            val ids = listOf(profileId)
            if (discovered.channels > 0 &&
                catalog.channelsByProfilesPaged(ids, 1, 0).isEmpty()
            ) return false
            if (discovered.films > 0 &&
                catalog.moviesByProfilesPaged(ids, 1, 0).isEmpty()
            ) return false
            if (discovered.series > 0) {
                val first = catalog.seriesByProfilesPaged(ids, 1, 0)
                if (first.isEmpty()) return false
                if (catalog.episodesBySeriesPaged(first[0].id, 1, 0).isEmpty()) return false
            }
            true
        } catch (e: Throwable) {
            android.util.Log.e(
                "SourceImporter",
                "post-commit verify failed: ${e.javaClass.simpleName}"
            )
            false
        }
    }

    /**
     * R-00B: a profile that never completed an import
     * (`lastImportAt == null`) and holds zero rows is an orphan
     * left by a failed import — delete it so no empty profile
     * can open an empty Live TV. NEVER deletes a profile that
     * completed an import (`lastImportAt != null`) or that still
     * holds rows (e.g. an edit whose re-import failed keeps its
     * old content). Best-effort: never throws.
     */
    private suspend fun deleteOrphanProfile(db: AppDatabase, profileId: String) {
        try {
            val profile = db.profileDao().byId(profileId) ?: return
            if (profile.lastImportAt != null) return
            val catalog = db.catalogDao()
            val rows = catalog.countChannelsByProfile(profileId) +
                catalog.countMoviesByProfile(profileId) +
                catalog.countSeriesByProfile(profileId)
            if (rows == 0) db.profileDao().delete(profileId)
        } catch (_: Throwable) {
            // Best-effort only.
        }
    }

    /**
     * R-00B startup sweep (call once at startup, e.g. from the
     * splash, BEFORE routing to Live TV): deletes every orphan
     * profile — never imported AND zero rows — left behind by a
     * process death mid-import, which no in-import cleanup can
     * ever see. Profiles that completed an import, or that hold
     * any rows, are never touched. Returns how many were
     * deleted. (Not called from the import path itself; the
     * coordinator wires the call site — SplashActivity is
     * outside this task's files.)
     */
    suspend fun deleteOrphanedProfiles(db: AppDatabase): Int {
        var deleted = 0
        try {
            val catalog = db.catalogDao()
            for (profile in db.profileDao().withNoImport()) {
                val rows = catalog.countChannelsByProfile(profile.id) +
                    catalog.countMoviesByProfile(profile.id) +
                    catalog.countSeriesByProfile(profile.id)
                if (rows == 0) {
                    db.profileDao().delete(profile.id)
                    deleted++
                }
            }
        } catch (_: Throwable) {
            // Best-effort only.
        }
        return deleted
    }

    /**
     * The single channel built from a stream URL (media playlist or
     * raw stream). Its title comes from the STREAM URL itself —
     * NEVER the profile / list name, so a list can never collapse
     * into a phantom item named after the list.
     */
    private fun singleChannelEntry(sourceRef: String): M3uParser.M3uEntry {
        // T3: a single-stream URL may itself carry VLC `|`
        // headers — split them off so the stored URL is clean
        // and the headers travel with the channel.
        val (cleanUrl, headers) = M3uParser.parseUrlHeaders(sourceRef)
        return M3uParser.M3uEntry(
            title = titleFromUrl(cleanUrl),
            url = cleanUrl, logo = null, group = null,
            tvgId = null, kind = ContentKind.CHANNEL,
            headers = headers
        )
    }

    private fun titleFromUrl(url: String): String {
        val name = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return name.ifEmpty { url }
    }

    /**
     * Per-series streaming state (v1.0.5): one small record per
     * distinct series (title + group) — never the episode rows.
     * [row] is the series row as written (for the final
     * seasonsCount update); [nextEp] is the fallback episode
     * number for episodes without SxxExx.
     */
    private class SeriesState(
        val key: String,
        var row: SeriesEntity,
        var maxSeason: Int = 0,
        var nextEp: Int = 1
    )

    /**
     * The streaming load itself. MUST run inside [withTransaction]
     * (the caller wraps it): one transaction, all-or-nothing.
     *
     * Memory (v1.0.5): the source is streamed in two passes and
     * nothing grows with the list size except
     *  - the current 1000-entry pending batch + its upsert
     *    buffers (flushed per batch, then cleared),
     *  - one small [SeriesState] per distinct series,
     *  - the kept-id sets (one id string per kept row — the only
     *    unbounded state, ~150 k ids worst case),
     *  - the per-title series queues (existing rows with a title
     *    seen in this import; leftovers are the stale rows the
     *    sweep deletes).
     * In particular there is NO full entry list, NO full upsert
     * list, and NO full existing-rows queue — the three copies
     * that OOM-killed v1.0.4 on a 150 429-entry list (R-01).
     *
     * Matching keeps the old natural-key + occurrence semantics:
     * (URL, title) for channels / films, title for series,
     * (season, episode) for episodes — a stored row matches at
     * most one incoming entry; a repeated entry creates a new
     * row. Rows already consumed (in this import, any batch) are
     * never matched again: the batch queries re-read the table,
     * so a row upserted by an earlier batch is skipped via the
     * kept-id sets. Stale rows are found afterwards by paging
     * id-only scans and deleted chunked (≤500), never via a
     * NOT IN list.
     *
     * Returns the counts read back from the database plus whether
     * the stale prune was skipped (T4/T5); throws when they differ
     * from [discovered] (the transaction then rolls back).
     * With a skipped prune the counts may exceed [discovered] —
     * only a shortfall throws (see the T4/T5 block below).
     */
    private suspend fun loadStreaming(
        db: AppDatabase, profileId: String,
        openReader: (() -> BufferedReader)?, singleEntry: M3uParser.M3uEntry?,
        discovered: SourceCounts, totalEntries: Int, malformed: Int,
        onProgress: (ImportProgress) -> Unit,
        newEtag: String? = null,
        newLastModified: String? = null,
        byteCounter: (() -> Long)? = null
    ): LoadOutcome {
        val catalog = db.catalogDao()
        val profiles = db.profileDao()
        val favorites = db.favoriteDao()
        val history = db.historyDao()

        // T-012 generational switch: every row this import writes
        // is stamped with a new generation; the profile stores it
        // on success. A row is stale exactly when its generation
        // is older — equivalent by construction to the kept-set
        // sweep (every written row is stamped), but the decision
        // no longer needs the kept sets at all.
        val newGen = (profiles.byId(profileId)?.syncGen ?: 0L) + 1

        // ---- existing packages (small: bounded by package count) ----
        val existingPkgs = catalog.packagesByProfile(profileId)
        val pkgByKey = existingPkgs.filter { !it.userCreated }
            .associateBy { it.kind to it.sourcePackageId }.toMutableMap()
        val pkgSortNext = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) {
            // Next free ITEM sortOrder in this package, from the
            // highest stored item (v1.0.4 fix, now via MAX queries
            // instead of loading every row).
            val max = maxOf(
                catalog.maxChannelSortOrder(pkg.id),
                catalog.maxMovieSortOrder(pkg.id),
                catalog.maxSeriesSortOrder(pkg.id)
            )
            pkgSortNext[pkg.id] = max + 1
        }
        val maxPkgSort = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) {
            val cur = maxPkgSort[pkg.kind] ?: -1
            if (pkg.sortOrder > cur) maxPkgSort[pkg.kind] = pkg.sortOrder
        }

        fun groupOf(e: M3uParser.M3uEntry, kind: PackageKind): String =
            e.group?.ifBlank { null } ?: defaultPackageName(kind)

        // Package lookup/creation, in first-seen order. New provider
        // packages are appended at the end (highest sortOrder).
        // Pending new packages are flushed with every item batch
        // (never accumulated across the whole import).
        val pkgBatch = mutableListOf<PackageEntity>()
        val keptPackageIds = existingPkgs.filter { it.userCreated }.map { it.id }.toMutableSet()
        // T-012: packages seen in this import are stamped with the
        // new generation (once per package per import) so the
        // generational sweep keeps them.
        val existingPkgIds = existingPkgs.map { it.id }.toSet()
        val stampedPackages = mutableSetOf<String>()
        var pkgOriginIndex = 0
        val pkgOrigin = mutableMapOf<Pair<String, String>, Int>()
        for (pkg in existingPkgs) {
            if (!pkg.userCreated) {
                if (pkgOrigin.putIfAbsent(pkg.kind to pkg.sourcePackageId, pkgOriginIndex) == null) {
                    pkgOriginIndex++
                }
            }
        }
        fun ensurePackage(kind: PackageKind, group: String): PackageEntity {
            val key = kind.name to group
            pkgByKey[key]?.let {
                keptPackageIds += it.id
                // T-012: stamp a pre-existing package seen in this
                // import (once per package per import).
                if (it.id in existingPkgIds && stampedPackages.add(it.id)) {
                    pkgBatch += it.copy(syncGen = newGen)
                }
                return it
            }
            val sort = (maxPkgSort[kind.name] ?: -1) + 1
            maxPkgSort[kind.name] = sort
            val pkg = PackageEntity(
                id = UUID.randomUUID().toString(),
                profileId = profileId, sourcePackageId = group, name = group,
                kind = kind.name,
                hidden = !Prefs.newPackagesVisible,
                sortOrder = sort, originSortOrder = pkgOriginIndex,
                syncGen = newGen
            )
            pkgOriginIndex++
            pkgByKey[key] = pkg
            pkgBatch += pkg
            pkgSortNext[pkg.id] = 0
            keptPackageIds += pkg.id
            return pkg
        }

        // Origin order inside each package (for originSortOrder).
        val originIndexByPackage = mutableMapOf<String, Int>()
        fun nextSort(packageId: String): Int {
            val next = pkgSortNext[packageId] ?: 0
            pkgSortNext[packageId] = next + 1
            return next
        }
        fun nextOrigin(packageId: String): Int {
            val next = originIndexByPackage[packageId] ?: 0
            originIndexByPackage[packageId] = next + 1
            return next
        }

        // ---- kept ids (one id string per kept row — see header) ----
        val keptChannelIds = mutableSetOf<String>()
        val keptMovieIds = mutableSetOf<String>()
        val keptSeriesIds = mutableSetOf<String>()
        val keptEpisodeIds = mutableSetOf<String>()

        // ---- per-title series queues (existing rows, occurrence order) ----
        val seriesQueues = mutableMapOf<String, ArrayDeque<SeriesEntity>>()
        val seriesStates = LinkedHashMap<String, SeriesState>()

        // ---- batch buffers (flushed per LOAD_BATCH, then cleared) ----
        val channelBatch = mutableListOf<ChannelEntity>()
        val movieBatch = mutableListOf<MovieEntity>()
        val seriesBatch = mutableListOf<SeriesEntity>()
        val episodeBatch = mutableListOf<EpisodeEntity>()

        var channelNumber = 0
        var processed = 0

        // v1.0.6 — stall guard (heartbeat): every progress
        // emission refreshes this timestamp; if no emission
        // happens for STALL_TIMEOUT_MS the import is stuck and
        // [checkStall] throws [ImportStalledException] (caught by
        // runStreamingLoad as a clear Failed with the last
        // counts). Checked between batches and between sweep
        // pages — i.e. at every suspension point of the load. It
        // cannot interrupt a thread spinning INSIDE one parser
        // call (no suspension point there); that case is covered
        // by the UI watchdog in AddListActivity, which runs on
        // the main thread and fires even while the import thread
        // spins — and by the v1.0.6 parser fix, which removes
        // the only known spin (quadratic parseAttrs).
        var lastEmitMs = SystemClock.elapsedRealtime()
        fun touchProgress() {
            lastEmitMs = SystemClock.elapsedRealtime()
        }
        fun checkStall() {
            if (SystemClock.elapsedRealtime() - lastEmitMs > STALL_TIMEOUT_MS) {
                throw ImportStalledException(processed, totalEntries)
            }
        }

        suspend fun flushBatches() {
            if (pkgBatch.isNotEmpty()) {
                catalog.upsertPackages(pkgBatch.toList())
                pkgBatch.clear()
            }
            if (channelBatch.isNotEmpty()) {
                catalog.upsertChannels(channelBatch.toList())
                channelBatch.clear()
            }
            if (movieBatch.isNotEmpty()) {
                catalog.upsertMovies(movieBatch.toList())
                movieBatch.clear()
            }
            if (seriesBatch.isNotEmpty()) {
                catalog.upsertSeriesList(seriesBatch.toList())
                seriesBatch.clear()
            }
            if (episodeBatch.isNotEmpty()) {
                catalog.upsertEpisodes(episodeBatch.toList())
                episodeBatch.clear()
            }
        }

        fun emitLoading() {
            touchProgress()
            onProgress(
                ImportProgress.Loading(processed, totalEntries, byteCounter?.invoke() ?: 0L)
            )
        }

        /** Feeds every entry of the source to [consume], once. */
        suspend fun feedEntries(consume: suspend (M3uParser.M3uEntry) -> Unit) {
            val single = singleEntry
            if (single != null) {
                consume(single)
                return
            }
            openReader!!().use { reader ->
                // Heartbeat (v1.0.6): the parser reports every 200
                // scanned lines. During long runs of entries that
                // do not advance `processed` (series-only
                // stretches of pass 2a) the bar used to look
                // frozen while the import was working — re-emit
                // the current counts regularly so the UI (and its
                // stall watchdog) sees proof of life, and check
                // the stall deadline at every report.
                for (e in M3uParser.streamEntries(reader) { scanned ->
                    if (scanned % 1000 == 0) emitLoading()
                    checkStall()
                }) consume(e)
            }
        }

        /** First sight of a series (title + group): match the stored row or create it. */
        suspend fun ensureSeriesState(e: M3uParser.M3uEntry): SeriesState {
            val base = e.seriesTitle ?: e.title
            val group = groupOf(e, PackageKind.SERIES)
            val key = "$base\u0001$group"
            seriesStates[key]?.let { return it }
            val pkg = ensurePackage(PackageKind.SERIES, group)
            var queue = seriesQueues[base]
            if (queue == null) {
                val rows = catalog.seriesByProfileAndTitles(profileId, listOf(base))
                queue = ArrayDeque(rows.filter { it.id !in keptSeriesIds })
                seriesQueues[base] = queue
            }
            val old = queue.removeFirstOrNull()
            val origin = nextOrigin(pkg.id)
            val row: SeriesEntity
            if (old != null) {
                keptSeriesIds += old.id
                // Same package-follow rule as channels (see below).
                val moved = old.packageId == old.originPackageId &&
                    old.packageId != pkg.id
                row = old.copy(
                    sourceUrl = e.url, title = base, posterUrl = e.logo,
                    packageId = if (moved) pkg.id else old.packageId,
                    sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                    originSortOrder = origin, originPackageId = pkg.id,
                    syncGen = newGen
                )
            } else {
                row = SeriesEntity(
                    id = UUID.randomUUID().toString(), profileId = profileId, packageId = pkg.id,
                    sourceUrl = e.url, title = base, posterUrl = e.logo,
                    sortOrder = nextSort(pkg.id), originSortOrder = origin,
                    originPackageId = pkg.id, syncGen = newGen
                )
                keptSeriesIds += row.id
            }
            seriesBatch += row
            val state = SeriesState(key, row)
            seriesStates[key] = state
            return state
        }

        /** One 1000-entry batch of pass 2a: channels + films + series rows. */
        suspend fun processBatch2a(batch: List<M3uParser.M3uEntry>) {
            // Match existing channels / films by natural key, one
            // batched query per kind (URLs chunked ≤500). Rows
            // already consumed by an earlier batch are skipped
            // via the kept-id sets (the query re-reads the table,
            // so it also returns rows this import just wrote).
            val channelQueue = mutableMapOf<String, ArrayDeque<ChannelEntity>>()
            val movieQueue = mutableMapOf<String, ArrayDeque<MovieEntity>>()
            val urls = batch.filter { it.kind != ContentKind.SERIES }
                .map { it.url }.distinct()
            for (urlChunk in urls.chunked(BATCH)) {
                for (c in catalog.channelsByProfileAndUrls(profileId, urlChunk)) {
                    if (c.id in keptChannelIds) continue
                    val key = listOf(c.sourceUrl, c.name).joinToString("\u0001")
                    channelQueue.getOrPut(key) { ArrayDeque() }.addLast(c)
                }
                for (m in catalog.moviesByProfileAndUrls(profileId, urlChunk)) {
                    if (m.id in keptMovieIds) continue
                    val key = listOf(m.sourceUrl, m.title).joinToString("\u0001")
                    movieQueue.getOrPut(key) { ArrayDeque() }.addLast(m)
                }
            }
            for (e in batch) {
                when (e.kind) {
                    ContentKind.CHANNEL -> {
                        val pkg = ensurePackage(PackageKind.CHANNEL, groupOf(e, PackageKind.CHANNEL))
                        channelNumber++
                        val key = listOf(e.url, e.title).joinToString("\u0001")
                        val old = channelQueue[key]?.removeFirstOrNull()
                        val origin = nextOrigin(pkg.id)
                        if (old != null) {
                            keptChannelIds += old.id
                            // Package follow (v1.0.4): the row stays where
                            // the USER put it (packageId != originPackageId
                            // means the user moved it — a move survives
                            // re-import), but when the row still sits in
                            // its provider package it follows the
                            // provider's current package — a renamed
                            // package no longer orphans the row (its old
                            // package row is deleted as stale below) and
                            // no longer deletes it (favorites + §41 edits
                            // survive a rename). A row that changes
                            // package is appended at the end of the new
                            // package.
                            val moved = old.packageId == old.originPackageId &&
                                old.packageId != pkg.id
                            channelBatch += old.copy(
                                sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                                channelNumber = channelNumber,
                                packageId = if (moved) pkg.id else old.packageId,
                                sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                                originSortOrder = origin, originPackageId = pkg.id,
                                headersJson = M3uParser.encodeHeaders(e.headers),
                                manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                                manifestType = e.manifestType,
                                syncGen = newGen
                            )
                        } else {
                            channelBatch += ChannelEntity(
                                id = UUID.randomUUID().toString(),
                                profileId = profileId, packageId = pkg.id,
                                sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                                channelNumber = channelNumber,
                                sortOrder = nextSort(pkg.id), originSortOrder = origin,
                                originPackageId = pkg.id,
                                headersJson = M3uParser.encodeHeaders(e.headers),
                                manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                                manifestType = e.manifestType,
                                syncGen = newGen
                            ).also { keptChannelIds += it.id }
                        }
                        processed++
                        if (processed % 200 == 0) emitLoading()
                    }
                    ContentKind.FILM -> {
                        val pkg = ensurePackage(PackageKind.MOVIE, groupOf(e, PackageKind.MOVIE))
                        val key = listOf(e.url, e.title).joinToString("\u0001")
                        val old = movieQueue[key]?.removeFirstOrNull()
                        val origin = nextOrigin(pkg.id)
                        if (old != null) {
                            keptMovieIds += old.id
                            // Same package-follow rule as channels (see above).
                            val moved = old.packageId == old.originPackageId &&
                                old.packageId != pkg.id
                            movieBatch += old.copy(
                                sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                                packageId = if (moved) pkg.id else old.packageId,
                                sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                                originSortOrder = origin, originPackageId = pkg.id,
                                headersJson = M3uParser.encodeHeaders(e.headers),
                                manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                                manifestType = e.manifestType,
                                syncGen = newGen
                            )
                        } else {
                            movieBatch += MovieEntity(
                                id = UUID.randomUUID().toString(),
                                profileId = profileId, packageId = pkg.id,
                                sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                                sortOrder = nextSort(pkg.id), originSortOrder = origin,
                                originPackageId = pkg.id,
                                headersJson = M3uParser.encodeHeaders(e.headers),
                                manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                                manifestType = e.manifestType,
                                syncGen = newGen
                            ).also { keptMovieIds += it.id }
                        }
                        processed++
                        if (processed % 200 == 0) emitLoading()
                    }
                    ContentKind.SERIES -> {
                        // Series rows only here (first sight); the
                        // episodes themselves are written in pass
                        // 2b, and counted there.
                        ensureSeriesState(e)
                    }
                    else -> Unit
                }
            }
            flushBatches()
        }

        /** One 1000-entry batch of pass 2b: episodes of known series. */
        suspend fun processBatch2b(batch: List<M3uParser.M3uEntry>) {
            val batchStates = ArrayList<SeriesState>(batch.size)
            val stateById = LinkedHashMap<String, SeriesState>()
            for (e in batch) {
                val st = ensureSeriesState(e)
                batchStates += st
                stateById[st.row.id] = st
            }
            // Existing episodes of these series (chunked ≤500 ids
            // — the N+1-per-series pattern of v1.0.3 stays gone).
            // Rows already consumed by an earlier batch are
            // skipped via the kept-id set, as for channels.
            val epQueue = mutableMapOf<String, ArrayDeque<EpisodeEntity>>()
            for (idChunk in stateById.keys.chunked(BATCH)) {
                for (ep in catalog.episodesBySeriesIds(idChunk)) {
                    if (ep.id in keptEpisodeIds) continue
                    val key = ep.seriesId + "\u0001" + ep.seasonNumber + ":" + ep.episodeNumber
                    epQueue.getOrPut(key) { ArrayDeque() }.addLast(ep)
                }
            }
            for ((e, state) in batch.zip(batchStates)) {
                val seriesId = state.row.id
                val season = e.season ?: 1
                val episodeNo = e.episode ?: state.nextEp
                if (episodeNo >= state.nextEp) state.nextEp = episodeNo + 1
                if (season > state.maxSeason) state.maxSeason = season
                val key = seriesId + "\u0001" + season + ":" + episodeNo
                val oldEp = epQueue[key]?.removeFirstOrNull()
                if (oldEp != null) {
                    keptEpisodeIds += oldEp.id
                    episodeBatch += oldEp.copy(
                        title = e.title, sourceUrl = e.url, thumbUrl = e.logo,
                        headersJson = M3uParser.encodeHeaders(e.headers),
                        manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                        manifestType = e.manifestType,
                        syncGen = newGen
                    )
                } else {
                    episodeBatch += EpisodeEntity(
                        id = UUID.randomUUID().toString(), seriesId = seriesId,
                        seasonNumber = season, episodeNumber = episodeNo,
                        title = e.title, sourceUrl = e.url, thumbUrl = e.logo,
                        headersJson = M3uParser.encodeHeaders(e.headers),
                        manifestHeadersJson = M3uParser.encodeHeaders(e.manifestHeaders),
                        manifestType = e.manifestType,
                        syncGen = newGen
                    ).also { keptEpisodeIds += it.id }
                }
                processed++
                if (processed % 200 == 0) emitLoading()
            }
            flushBatches()
        }

        /**
         * T-012 — generational stale sweep: id+generation pages,
         * no entity materialised. A row is stale exactly when its
         * generation is older than this import's (every row this
         * import wrote is stamped [newGen]). Keyset pagination
         * (v1.0.6) keeps the sweep linear; kept ∪ stale is still
         * exactly every row of this profile (ids are unique,
         * nothing is inserted during the sweep — it runs inside
         * the import transaction). The sweep refreshes the
         * heartbeat and honours the stall deadline per page.
         */
        suspend fun staleIdsByGen(
            pageAfter: suspend (limit: Int, afterId: String) -> List<IdGen>,
            gen: Long
        ): List<String> {
            val stale = mutableListOf<String>()
            var afterId = ""
            while (true) {
                checkStall()
                val rows = pageAfter(ID_PAGE, afterId)
                if (rows.isEmpty()) break
                for (row in rows) if (row.syncGen < gen) stale += row.id
                touchProgress()
                if (rows.size < ID_PAGE) break
                afterId = rows.last().id
            }
            return stale
        }

        // T-113: first import of a big list — drop the non-unique
        // catalog indexes for the write phase (bulk inserts run
        // without maintaining them); restored after the load,
        // followed by ANALYZE. DDL is transactional in SQLite,
        // so a rollback restores the indexes by itself.
        val indexRestoreSqls = if (existingPkgs.isEmpty() && totalEntries >= 1000) {
            dropImportIndexes(db)
        } else {
            emptyList()
        }

        // ---- pass 2a: channels + films + series rows, streamed ----
        // What the 150 429 counter means (v1.0.3): totalItems is the
        // number of ENTRIES = channels + films + INDIVIDUAL EPISODES
        // (every S01E01 line is one entry). It is the amount of work
        // being done, so Loading shows it. The FINAL counts shown
        // (Done / toast) are the GROUPED ones: series count as one
        // series row each, not as episode entries.
        // T-098: catalogue fingerprint — xor + sum over the entry
        // URLs of this import (stable across profiles for the same
        // list: ids are UUIDs, URLs are not).
        var fpXor = 0L
        var fpSum = 0L
        val pending2a = ArrayList<M3uParser.M3uEntry>(LOAD_BATCH)
        suspend fun flushPending2a() {
            if (pending2a.isEmpty()) return
            processBatch2a(pending2a.toList())
            pending2a.clear()
        }
        feedEntries { e ->
            val h = e.url.hashCode().toLong()
            fpXor = fpXor xor h
            fpSum += h
            pending2a += e
            if (pending2a.size >= LOAD_BATCH) flushPending2a()
        }
        flushPending2a()
        flushBatches()

        // ---- pass 2b: episodes, streamed again ----
        val pending2b = ArrayList<M3uParser.M3uEntry>(LOAD_BATCH)
        suspend fun flushPending2b() {
            if (pending2b.isEmpty()) return
            processBatch2b(pending2b.toList())
            pending2b.clear()
        }
        feedEntries { e ->
            if (e.kind != ContentKind.SERIES) return@feedEntries
            pending2b += e
            if (pending2b.size >= LOAD_BATCH) flushPending2b()
        }
        flushPending2b()
        flushBatches()
        emitLoading()

        // ---- write (final) + deletes (chunked, profile-scoped) ----
        //
        // v1.0.3 — the 2026-11-30 stall + "too many SQL variables":
        // a single `DELETE ... NOT IN (:keepIds)` with ~150 000
        // placeholders exceeded SQLite's variable limit (999 on
        // API 28 / 32766 max) and failed. The sweep below deletes
        // EXACTLY the stale ids, computed from id-only page scans
        // (kept ∪ stale == every row of this profile), via the
        // *ByIds DAO methods with `IN (:ids)`, chunked to ≤500 ids
        // per statement. A NOT IN list must NEVER be chunked:
        // `NOT IN (chunk1)` would delete the rows of every other
        // chunk. Every delete here is scoped to the profile being
        // imported — no other profile's rows are ever touched
        // (coach's standing rule: adding a new list never deletes
        // the old lists).
        //
        // Progress is emitted during the whole write (Saving,
        // then Verifying), so the bar never stands still at 100%.
        val staleChannelIds = staleIdsByGen(
            { l, a -> catalog.channelIdGenByProfileAfter(profileId, l, a) }, newGen
        )
        val staleMovieIds = staleIdsByGen(
            { l, a -> catalog.movieIdGenByProfileAfter(profileId, l, a) }, newGen
        )
        val staleSeriesIds = staleIdsByGen(
            { l, a -> catalog.seriesIdGenByProfileAfter(profileId, l, a) }, newGen
        )
        val staleEpisodeIds = staleIdsByGen(
            { l, a -> catalog.episodeIdGenByProfileAfter(profileId, l, a) }, newGen
        )
        // Provider packages this profile lost, per kind.
        // T5 — per-kind prune gates (Worker E): a kind is pruned
        // only if this import discovered at least one of it, or
        // nothing was malformed at all. A whole section arriving
        // malformed (films = 0 with malformed > 0) must never
        // wipe the stored films as "stale". The single-stream
        // import prunes every kind BY DESIGN (the discovered
        // list IS one channel — "the list became one channel"
        // is an explicit decision, not a section failure).
        // T4 — shrink guard (Worker E, OwnTV pattern): a
        // re-import that would delete > 50% of a profile holding
        // > 100 rows is a truncated provider answer, not a real
        // removal. The prune is skipped, the old rows stay, and
        // the user is told (ImportProgress.Done.pruneSkipped).
        val isSingleStream = singleEntry != null
        val pruneChannels = isSingleStream || discovered.channels > 0 || malformed == 0
        val pruneMovies = isSingleStream || discovered.films > 0 || malformed == 0
        val pruneSeries = isSingleStream || discovered.series > 0 || malformed == 0
        val pruneEpisodes = pruneSeries // episodes follow their series
        var pruneSkipped = !pruneChannels || !pruneMovies || !pruneSeries
        val keptTotal = keptChannelIds.size + keptMovieIds.size +
            keptSeriesIds.size + keptEpisodeIds.size
        val staleTotal = staleChannelIds.size + staleMovieIds.size +
            staleSeriesIds.size + staleEpisodeIds.size
        val shrinkGuard = (keptTotal + staleTotal) > 100 &&
            staleTotal * 2 > (keptTotal + staleTotal)
        if (shrinkGuard) {
            pruneSkipped = true
            android.util.Log.w(
                "SourceImporter",
                "prune skipped: shrink guard (kept=$keptTotal stale=$staleTotal)"
            )
        } else if (pruneSkipped) {
            android.util.Log.w(
                "SourceImporter",
                "prune partially skipped: channels=$pruneChannels " +
                    "films=$pruneMovies series=$pruneSeries " +
                    "malformed=$malformed"
            )
        }
        val doPrune = !shrinkGuard
        val prunedChannelIds = if (doPrune && pruneChannels) staleChannelIds else emptyList()
        val prunedMovieIds = if (doPrune && pruneMovies) staleMovieIds else emptyList()
        val prunedSeriesIds = if (doPrune && pruneSeries) staleSeriesIds else emptyList()
        val prunedEpisodeIds = if (doPrune && pruneEpisodes) staleEpisodeIds else emptyList()
        val stalePackageIds = if (doPrune) existingPkgs
            .filter { !it.userCreated && it.id !in keptPackageIds }.map { it.id }
        else emptyList()
        // Favorites of removed items go with them (chunked below).
        // T6: watch_history rows of removed items go with them
        // too, in the same transaction (favorites + history are
        // only purged after a fully successful load — a failed
        // verification rolls the whole transaction back).
        val deletedIds = prunedChannelIds + prunedMovieIds + prunedSeriesIds + prunedEpisodeIds
        // Existing provider packages keep their stored order; only
        // refresh originSortOrder for packages seen in this import.
        val pkgRefresh = existingPkgs.filter { pkg ->
            !pkg.userCreated && pkg.id in keptPackageIds &&
                (pkgOrigin[pkg.kind to pkg.sourcePackageId] ?: pkg.originSortOrder) != pkg.originSortOrder
        }.map { pkg ->
            // T-012: a refreshed package is stamped too — this
            // upsert must not overwrite the generation stamped
            // during the passes with the row's old value.
            pkg.copy(
                originSortOrder = pkgOrigin[pkg.kind to pkg.sourcePackageId] ?: pkg.originSortOrder,
                syncGen = newGen
            )
        }

        fun chunks(n: Int): Int = (n + BATCH - 1) / BATCH
        val seriesUpdateChunks = chunks(seriesStates.size)
        var writeTotal = seriesUpdateChunks + chunks(pkgRefresh.size) +
            chunks(deletedIds.size) + chunks(prunedEpisodeIds.size) +
            chunks(prunedChannelIds.size) + chunks(prunedMovieIds.size) +
            chunks(prunedSeriesIds.size) + chunks(stalePackageIds.size)
        writeTotal = writeTotal.coerceAtLeast(1)
        var writeDone = 0
        fun emitSaving() {
            touchProgress()
            onProgress(ImportProgress.Saving(writeDone, writeTotal))
        }
        suspend fun step(block: suspend () -> Unit) {
            block()
            writeDone++
            emitSaving()
        }
        emitSaving()
        // Final series rows: seasonsCount is the truth of THIS
        // import (a season the provider removed must drop the
        // count — the old maxOf() kept a removed season displayed
        // forever, v1.0.4). Updated in chunks from the small
        // state map, never from a full list.
        for (chunk in seriesStates.values.chunked(BATCH)) {
            step {
                catalog.upsertSeriesList(chunk.map { it.row.copy(seasonsCount = it.maxSeason) })
            }
        }
        for (batch in pkgRefresh.chunked(BATCH)) step { catalog.upsertPackages(batch) }
        // ---- delete what the provider removed (favorites + history go with it) ----
        // T6: the history purge rides the same chunked loop as
        // favorites, in the same transaction.
        for (ids in deletedIds.chunked(BATCH)) step {
            favorites.deleteByIds(ids)
            history.deleteByIds(ids)
        }
        // Episodes first (FK to series), then the series rows.
        for (ids in prunedEpisodeIds.chunked(BATCH)) step { catalog.deleteEpisodesByIds(ids) }
        for (ids in prunedChannelIds.chunked(BATCH)) step { catalog.deleteChannelsByIds(ids) }
        for (ids in prunedMovieIds.chunked(BATCH)) step { catalog.deleteMoviesByIds(ids) }
        for (ids in prunedSeriesIds.chunked(BATCH)) step { catalog.deleteSeriesByIds(ids) }
        // Provider packages not seen in this import are deleted.
        // User packages are never deleted by an import.
        for (ids in stalePackageIds.chunked(BATCH)) step { catalog.deletePackagesByIds(ids) }
        // Clamp: the bar must reach the end of the saving phase even
        // if a step count above was off by one.
        if (writeDone < writeTotal) {
            writeDone = writeTotal
            emitSaving()
        }
        onProgress(ImportProgress.Verifying)

        // ---- verification (inside the transaction): counts must match ----
        // Packages are counted provider-only: user packages are not
        // part of the discovered counts.
        val loaded = SourceCounts(
            channels = catalog.countChannelsByProfile(profileId),
            films = catalog.countMoviesByProfile(profileId),
            series = catalog.countSeriesByProfile(profileId),
            packages = catalog.countProviderPackagesByProfile(profileId)
        )
        // T4/T5: with a skipped prune the old rows stay, so the
        // counts may EXCEED discovered — only a shortfall fails.
        val covers = loaded.channels >= discovered.channels &&
            loaded.films >= discovered.films &&
            loaded.series >= discovered.series &&
            loaded.packages >= discovered.packages
        if (pruneSkipped) {
            if (!covers) {
                throw IllegalStateException(
                    "counts shortfall after skipped prune: " +
                        "discovered=$discovered loaded=$loaded"
                )
            }
        } else if (loaded != discovered) {
            throw IllegalStateException(
                "counts mismatch: discovered=$discovered loaded=$loaded"
            )
        }
        // T-113: restore the indexes dropped for the write phase.
        restoreImportIndexes(db, indexRestoreSqls)
        profiles.setCounts(
            profileId, loaded.packages, loaded.channels, loaded.films, loaded.series
        )
        // T-012: the profile stores the generation of this import.
        profiles.setSyncGen(profileId, newGen)
        // T-033: remember the conditional validators of this import.
        if (newEtag != null || newLastModified != null) {
            profiles.setEtag(profileId, newEtag, newLastModified)
        }
        // T-098: catalogue fingerprint — row counts + xor + sum over
        // the entry URLs (stable across profiles for the same list).
        profiles.setCatalogFingerprint(
            profileId,
            "c${loaded.channels}:f${loaded.films}:s${loaded.series}:x$fpXor:s$fpSum"
        )
        return LoadOutcome(loaded, pruneSkipped)
    }
}
