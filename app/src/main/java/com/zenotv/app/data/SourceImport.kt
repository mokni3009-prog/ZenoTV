package com.zenotv.app.data

import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.util.UUID
import java.util.concurrent.TimeUnit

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
        val malformed: Int
    )

    sealed class ImportProgress {
        data class Discovering(val scanned: Int) : ImportProgress()
        data class Discovered(val counts: SourceCounts, val malformed: Int) : ImportProgress()
        data class Loading(val loaded: Int, val total: Int) : ImportProgress()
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
            val exactMatch: Boolean
        ) : ImportProgress()
        data class Failed(val message: String) : ImportProgress()
    }

    private const val BATCH = 500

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
    internal fun safeImportMessage(t: Throwable): String {
        android.util.Log.e("SourceImporter", "import failed: ${t.javaClass.simpleName}")
        return when (t) {
            is android.database.sqlite.SQLiteException ->
                "Échec de l'enregistrement : veuillez réessayer"
            is java.io.IOException ->
                "Échec du chargement : vérifiez votre connexion et réessayez"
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

    /** True when the buffered stream holds zero bytes (mark/reset peek). */
    private fun isEmptyBody(stream: java.io.BufferedInputStream): Boolean {
        return try {
            stream.mark(1)
            val b = stream.read()
            stream.reset()
            b < 0
        } catch (_: Exception) {
            false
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
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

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

    /** m3u list from a URL (streamed — never held whole in memory).
     *
     * HTTP 884 (v1.0.3 — coach's direct order «خلي التطبيق يقبل
     * http 884»): 884 is NOT a standard HTTP code (absent from the
     * IANA registry); it is a custom code returned by some Xtream-style
     * provider servers on `get.php?...&type=m3u_plus&output=m3u8`
     * even when the body IS a valid playlist (documented: IPTV-Player
     * CLAUDE.md — «one returns a bare HTTP 884 for it regardless of
     * User-Agent while player_api.php answers normally»; VodMax /
     * kensat report the same 884). The request DID reach the server,
     * so the VLC User-Agent (rule 12-ب) and DNS-over-HTTPS (rule 12-ج)
     * are exonerated and unchanged, and the protocol-correct route
     * (player_api.php / Xtream API) stays forbidden — Xtream is
     * permanently removed by the coach's standing order. So 884 is
     * treated as SUCCESS here: the body is read and parsed as a list
     * through the exact same [importReader] path as any 2xx answer.
     * If the 884 body does not parse as a list, the failure message
     * still shows the code and a short excerpt of the server's
     * answer — «HTTP 884 — <excerpt>», or «HTTP 884 — réponse vide
     * du serveur» for a bare 884 (coach's order 2026-11-30 11:25:
     * he wants to see what the server said) — so the 884 code is
     * ALWAYS visible in the message. Same privacy rule: UI-only,
     * never sent to ErrorReporter.
     *
     * What a list link may be (v1.0.3 — coach's order: ALL m3u/m3u8
     * links, every extension): a plain `.m3u` / `.m3u8` URL, an
     * Xtream-style `get.php?...&output=m3u8` / `output=ts` URL, an
     * extensionless URL, http or https, with redirects. The TYPE is
     * NEVER decided from the URL extension — only the fetched
     * CONTENT decides (see [importReader]): a body starting with
     * `#EXTM3U` is a list; HLS `#EXT-X-…` markers without channel
     * `#EXTINF` lines are a single media playlist; a raw stream
     * body (MPEG-TS sync bytes or a video Content-Type, on
     * EITHER the M3U or the M3U8 path — bytes that can only be a
     * stream) is a single channel. A text body that is none of
     * those is a clear error, never a phantom channel.
     *
     * Privacy (strict): the server-error snippet below is shown in
     * the UI ONLY (via [ImportProgress.Failed] → errorText). It is
     * NEVER sent to ErrorReporter — there is no ErrorReporter call
     * anywhere on the import path, and none must ever be added here.
     */
    suspend fun importM3uUrl(
        profileId: String, url: String, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        if (url.isBlank()) {
            onProgress(ImportProgress.Failed("Adresse vide"))
            return@withContext null
        }
        val req = Request.Builder().url(url).build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != HTTP_884_ACCEPTED) {
                    val snippet = serverErrorSnippet(readFirstChars(resp.body, 400))
                    val msg = if (snippet.isEmpty()) "HTTP ${resp.code}"
                    else "HTTP ${resp.code} — $snippet"
                    onProgress(ImportProgress.Failed(msg))
                    return@withContext null
                }
                val rawStream = resp.body?.byteStream()
                    ?: run {
                        onProgress(ImportProgress.Failed("Réponse vide du serveur"))
                        return@withContext null
                    }
                // Raw-stream sniff on the BYTES, before any text
                // decoding: a raw .ts stream is binary, not playlist
                // text. Runs on BOTH paths — TS bytes / a video
                // Content-Type can only be a stream, never an error page.
                val buffered = rawStream.buffered()
                // v1.0.4: an EMPTY body is a failure, never a list —
                // even on 884. The provider server answers 884 with
                // 0 bytes most of the time (seen 2026-11-30: one 200
                // with a real list, then 884 + empty body); there is
                // nothing to parse, so accepting the code must not
                // produce a phantom channel or an empty Live TV.
                if (isEmptyBody(buffered)) {
                    val msg = if (resp.code == HTTP_884_ACCEPTED) {
                        "Le serveur a refusé (HTTP 884) — réponse vide"
                    } else {
                        "Réponse vide du serveur"
                    }
                    onProgress(ImportProgress.Failed(msg))
                    return@withContext null
                }
                val forceSingle =
                    looksLikeRawStream(buffered, resp.header("Content-Type"))
                val reader = playlistReader(buffered, resp.header("Content-Type"))
                // 884 only: peek at the first chars (mark/reset, the
                // stream is NOT consumed) so that, if the body turns
                // out not to be a list, the failure message can show
                // the 884 code + the server's own words (coach's
                // order 2026-11-30 11:25). 2xx answers keep the plain
                // «Liste vide / illisible» messages.
                var httpFailure: Pair<Int, String>? = null
                if (resp.code == HTTP_884_ACCEPTED) {
                    httpFailure = HTTP_884_ACCEPTED to peekSnippet(reader)
                }
                importReader(profileId, url, reader, db, onProgress, httpFailure, forceSingle)
            }
        } catch (e: Throwable) {
            // Throwable, not just Exception (v1.0.4): an Error during
            // import must land on the Failed path too — never escape
            // as an uncaught error that kills the process and strands
            // the user on an empty Live TV.
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            null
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
        val reader = try {
            if (uri.scheme == "file") {
                playlistReader(java.io.FileInputStream(java.io.File(uri.path ?: "")), null)
            } else {
                context.contentResolver.openInputStream(uri)?.let { playlistReader(it, null) }
                    ?: run {
                        onProgress(ImportProgress.Failed("Impossible de lire le fichier"))
                        return@withContext null
                    }
            }
        } catch (e: Exception) {
            android.util.Log.e("SourceImporter", "local import read failed: ${e.javaClass.simpleName}")
            onProgress(ImportProgress.Failed("Impossible de lire le fichier"))
            return@withContext null
        }
        try {
            importReader(profileId, uri.toString(), reader, db, onProgress)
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

    private suspend fun importReader(
        profileId: String, sourceRef: String, reader: BufferedReader,
        db: AppDatabase, onProgress: (ImportProgress) -> Unit,
        httpFailure: Pair<Int, String>? = null,
        forceSingleStream: Boolean = false
    ): ImportResult? {
        // Phase 1 — DISCOVERY: parse the whole list, count exactly.
        // Content decides the type (v1.0.3): `#EXTM3U` first → list;
        // HLS `#EXT-X-…` markers without channel `#EXTINF` → one
        // media-playlist stream; a raw stream ([forceSingleStream])
        // → one channel. Anything else that parses to zero entries
        // is a clear error, never a phantom.
        val parsed: M3uParser.ParseResult?
        val entries: List<M3uParser.M3uEntry>
        if (forceSingleStream) {
            parsed = null
            entries = listOf(singleChannelEntry(sourceRef))
        } else {
            parsed = M3uParser.parse(reader) { scanned ->
                onProgress(ImportProgress.Discovering(scanned))
            }
            entries = when {
                parsed.mediaPlaylist -> listOf(singleChannelEntry(sourceRef))
                parsed.entries.isEmpty() -> {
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
                    } else if (parsed.malformedLines > 0) {
                        "Liste illisible : ${parsed.malformedLines} entrée(s) sans adresse, " +
                            "aucune chaîne trouvée"
                    } else {
                        "Liste vide : aucune chaîne, aucun film, aucune série trouvée"
                    }
                    onProgress(ImportProgress.Failed(msg))
                    return null
                }
                else -> parsed.entries
            }
        }
        // Raw-stream path: nothing was parsed, zero malformed lines.
        val malformed = parsed?.malformedLines ?: 0
        val cls = M3uParser.classify(entries)
        // Series are counted as SERIES (grouped by title), not as
        // episode entries — the loaded count is the series rows.
        val discoveredSeries = entries
            .filter { it.kind == ContentKind.SERIES }
            .map {
                (it.seriesTitle ?: it.title) to
                    (it.group ?: defaultPackageName(PackageKind.SERIES))
            }.distinct().size
        val discoveredPackages = entries.map {
            val kind = when (it.kind) {
                ContentKind.CHANNEL -> PackageKind.CHANNEL
                ContentKind.FILM -> PackageKind.MOVIE
                else -> PackageKind.SERIES
            }
            kind to (it.group ?: defaultPackageName(kind))
        }.distinct().size
        val discovered = SourceCounts(
            channels = cls.channels.size, films = cls.films.size,
            series = discoveredSeries, packages = discoveredPackages
        )
        onProgress(ImportProgress.Discovered(discovered, malformed))

        // Phases 2 + 3 — load + verify in ONE transaction. Any
        // mismatch throws inside the transaction and rolls back.
        val loaded: SourceCounts
        try {
            loaded = db.withTransaction {
                loadIntoProfile(db, profileId, entries, discovered, onProgress)
            }
        } catch (e: Throwable) {
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            return null
        }
        // GOLDEN RULE (v1.0.4 — the 2026-11-30 empty-screens bug):
        // the loading page must NEVER advance on a transaction
        // receipt alone. Re-read the rows from the database AFTER
        // the transaction committed — a fresh read, outside the
        // transaction — and only report Done when the profile row
        // exists AND the counts read back match the discovered
        // counts AND at least one item is really stored. Any
        // mismatch (a save that vanished, a wrong profileId, a
        // write the transaction thought it made) is a FAILURE:
        // back to the add screen with a clear message, never an
        // empty Live TV that looks like success. The caller deletes
        // the empty profile on Failed, so no phantom profile stays.
        val committed = try {
            val catalog = db.catalogDao()
            val profile = db.profileDao().byId(profileId)
            profile != null && SourceCounts(
                channels = catalog.countChannelsByProfile(profileId),
                films = catalog.countMoviesByProfile(profileId),
                series = catalog.countSeriesByProfile(profileId),
                packages = catalog.countProviderPackagesByProfile(profileId)
            ) == discovered && discovered.itemsTotal > 0
        } catch (e: Throwable) {
            android.util.Log.e(
                "SourceImporter",
                "post-commit verify failed: ${e.javaClass.simpleName}"
            )
            false
        }
        if (!committed) {
            onProgress(
                ImportProgress.Failed("Échec de l'enregistrement : veuillez réessayer")
            )
            return null
        }
        onProgress(ImportProgress.Done(discovered, loaded, malformed, true))
        return ImportResult(profileId, discovered, loaded, malformed)
    }

    /**
     * The single channel built from a stream URL (media playlist or
     * raw stream). Its title comes from the STREAM URL itself —
     * NEVER the profile / list name, so a list can never collapse
     * into a phantom item named after the list.
     */
    private fun singleChannelEntry(sourceRef: String): M3uParser.M3uEntry =
        M3uParser.M3uEntry(
            title = titleFromUrl(sourceRef),
            url = sourceRef, logo = null, group = null,
            tvgId = null, kind = ContentKind.CHANNEL
        )

    private fun titleFromUrl(url: String): String {
        val name = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return name.ifEmpty { url }
    }

    /**
     * The load itself. Must run inside [withTransaction].
     * Returns the counts read back from the database; throws when
     * they differ from [discovered] (the transaction then rolls back).
     */
    private suspend fun loadIntoProfile(
        db: AppDatabase, profileId: String, entries: List<M3uParser.M3uEntry>,
        discovered: SourceCounts, onProgress: (ImportProgress) -> Unit
    ): SourceCounts {
        val catalog = db.catalogDao()
        val profiles = db.profileDao()
        val favorites = db.favoriteDao()

        // ---- existing state (for matching, management is preserved) ----
        // Provider packages only for matching: a user package that
        // happens to share a provider group's name is NOT the same package.
        val existingPkgs = catalog.packagesByProfile(profileId)
        val pkgByKey = existingPkgs.filter { !it.userCreated }
            .associateBy { it.kind to it.sourcePackageId }
        // Seeded AFTER the matching queues are built (below): a new
        // item's sortOrder must follow the highest ITEM sortOrder in
        // its package, not the package's own sortOrder among packages
        // (v1.0.4: a package at sortOrder 2 holding 500 channels gave
        // every new channel sortOrder 3 — colliding with an existing
        // row and bunching the new ones at the top of the package).
        val pkgSortNext = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) pkgSortNext[pkg.id] = 0
        val maxPkgSort = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) {
            val cur = maxPkgSort[pkg.kind] ?: -1
            if (pkg.sortOrder > cur) maxPkgSort[pkg.kind] = pkg.sortOrder
        }

        fun groupOf(e: M3uParser.M3uEntry, kind: PackageKind): String =
            e.group?.ifBlank { null } ?: defaultPackageName(kind)

        // Package lookup/creation, in first-seen order. New provider
        // packages are appended at the end (highest sortOrder).
        val pkgUpserts = mutableListOf<PackageEntity>()
        val pkgByKeyLive = pkgByKey.toMutableMap()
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
            pkgByKeyLive[key]?.let { return it }
            val sort = (maxPkgSort[kind.name] ?: -1) + 1
            maxPkgSort[kind.name] = sort
            val pkg = PackageEntity(
                id = UUID.randomUUID().toString(),
                profileId = profileId, sourcePackageId = group, name = group,
                kind = kind.name,
                hidden = !Prefs.newPackagesVisible,
                sortOrder = sort, originSortOrder = pkgOriginIndex
            )
            pkgOriginIndex++
            pkgByKeyLive[key] = pkg
            pkgUpserts += pkg
            pkgSortNext[pkg.id] = 0
            return pkg
        }

        // ---- existing items, keyed by natural key (occurrence queues) ----
        // The key is (URL, title) — NEVER the current package (v1.0.4):
        // the old key (URL + title + CURRENT package name) matched
        // nothing when the provider renamed a package, or when the user
        // had moved the item to their own package — so the row was
        // deleted as stale (favorites and §41 edits died with it) and
        // a brand-new row was created. The package is resolved at
        // match time instead (see the insert loop): a row the user
        // moved stays where they put it; a row still in its provider
        // package follows the provider's current package.
        val channelQueue = mutableMapOf<String, ArrayDeque<ChannelEntity>>()
        for (c in catalog.channelsByProfile(profileId)) {
            val key = listOf(c.sourceUrl, c.name).joinToString("\u0001")
            channelQueue.getOrPut(key) { ArrayDeque() }.addLast(c)
        }
        val movieQueue = mutableMapOf<String, ArrayDeque<MovieEntity>>()
        for (m in catalog.moviesByProfile(profileId)) {
            val key = listOf(m.sourceUrl, m.title).joinToString("\u0001")
            movieQueue.getOrPut(key) { ArrayDeque() }.addLast(m)
        }
        val seriesQueue = mutableMapOf<String, ArrayDeque<SeriesEntity>>()
        for (s in catalog.seriesByProfile(profileId)) {
            val key = s.title
            seriesQueue.getOrPut(key) { ArrayDeque() }.addLast(s)
        }
        // Episodes of ALL series in batched queries (≤500 ids per
        // statement — SQLite's variable limit), not one query per
        // series (v1.0.4: thousands of series meant thousands of
        // round-trips inside one transaction).
        val episodeQueues = mutableMapOf<String, MutableMap<String, ArrayDeque<EpisodeEntity>>>()
        for (s in seriesQueue.values.flatten()) {
            episodeQueues[s.id] = mutableMapOf()
        }
        for (chunk in episodeQueues.keys.toList().chunked(BATCH)) {
            for (e in catalog.episodesBySeriesIds(chunk)) {
                val key = "${e.seasonNumber}:${e.episodeNumber}"
                episodeQueues.getOrPut(e.seriesId) { mutableMapOf() }
                    .getOrPut(key) { ArrayDeque() }.addLast(e)
            }
        }

        // Seed nextSort from the highest stored ITEM sortOrder per
        // package (channels + films + series) — see the pkgSortNext
        // note above.
        for (c in channelQueue.values.flatten()) {
            val cur = pkgSortNext[c.packageId] ?: 0
            if (c.sortOrder + 1 > cur) pkgSortNext[c.packageId] = c.sortOrder + 1
        }
        for (m in movieQueue.values.flatten()) {
            val cur = pkgSortNext[m.packageId] ?: 0
            if (m.sortOrder + 1 > cur) pkgSortNext[m.packageId] = m.sortOrder + 1
        }
        for (s in seriesQueue.values.flatten()) {
            val cur = pkgSortNext[s.packageId] ?: 0
            if (s.sortOrder + 1 > cur) pkgSortNext[s.packageId] = s.sortOrder + 1
        }

        val channelUpserts = mutableListOf<ChannelEntity>()
        val movieUpserts = mutableListOf<MovieEntity>()
        val seriesUpserts = mutableListOf<SeriesEntity>()
        val episodeUpserts = mutableListOf<EpisodeEntity>()
        val keptPackageIds = existingPkgs.filter { it.userCreated }.map { it.id }.toMutableSet()
        val keptChannelIds = mutableSetOf<String>()
        val keptMovieIds = mutableSetOf<String>()
        val keptSeriesIds = mutableSetOf<String>()
        val deletedIds = mutableSetOf<String>()
        var channelNumber = 0
        var processed = 0
        // What the 150 429 counter means (v1.0.3): totalItems is the
        // number of ENTRIES = channels + films + INDIVIDUAL EPISODES
        // (every S01E01 line is one entry). It is the amount of work
        // being done, so Loading shows it. The FINAL counts shown
        // (Done / toast) are the GROUPED ones: series count as one
        // series row each, not as episode entries.
        val totalItems = entries.size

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

        // ---- series entries are grouped: one Series + its Episodes ----
        val seriesGroups = LinkedHashMap<String, MutableList<M3uParser.M3uEntry>>()
        val ordered = mutableListOf<M3uParser.M3uEntry>()
        for (e in entries) {
            if (e.kind == ContentKind.SERIES) {
                val base = e.seriesTitle ?: e.title
                val g = groupOf(e, PackageKind.SERIES)
                seriesGroups.getOrPut("$base\u0001$g") { mutableListOf() }.add(e)
            } else {
                ordered.add(e)
            }
        }

        // ---- channels & films ----
        for (e in ordered) {
            when (e.kind) {
                ContentKind.CHANNEL -> {
                    val pkg = ensurePackage(PackageKind.CHANNEL, groupOf(e, PackageKind.CHANNEL))
                    keptPackageIds += pkg.id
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
                        channelUpserts += old.copy(
                            sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                            channelNumber = channelNumber,
                            packageId = if (moved) pkg.id else old.packageId,
                            sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                            originSortOrder = origin, originPackageId = pkg.id
                        )
                    } else {
                        channelUpserts += ChannelEntity(
                            id = UUID.randomUUID().toString(),
                            profileId = profileId, packageId = pkg.id,
                            sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                            channelNumber = channelNumber,
                            sortOrder = nextSort(pkg.id), originSortOrder = origin,
                            originPackageId = pkg.id
                        ).also { keptChannelIds += it.id }
                    }
                }
                ContentKind.FILM -> {
                    val pkg = ensurePackage(PackageKind.MOVIE, groupOf(e, PackageKind.MOVIE))
                    keptPackageIds += pkg.id
                    val key = listOf(e.url, e.title).joinToString("\u0001")
                    val old = movieQueue[key]?.removeFirstOrNull()
                    val origin = nextOrigin(pkg.id)
                    if (old != null) {
                        keptMovieIds += old.id
                        // Same package-follow rule as channels (see above).
                        val moved = old.packageId == old.originPackageId &&
                            old.packageId != pkg.id
                        movieUpserts += old.copy(
                            sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                            packageId = if (moved) pkg.id else old.packageId,
                            sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                            originSortOrder = origin, originPackageId = pkg.id
                        )
                    } else {
                        movieUpserts += MovieEntity(
                            id = UUID.randomUUID().toString(),
                            profileId = profileId, packageId = pkg.id,
                            sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                            sortOrder = nextSort(pkg.id), originSortOrder = origin,
                            originPackageId = pkg.id
                        ).also { keptMovieIds += it.id }
                    }
                }
                else -> Unit
            }
            processed++
            if (processed % 200 == 0) {
                onProgress(ImportProgress.Loading(processed, totalItems))
            }
        }

        // ---- series + episodes ----
        for ((_, eps) in seriesGroups) {
            val first = eps.first()
            val pkg = ensurePackage(PackageKind.SERIES, groupOf(first, PackageKind.SERIES))
            keptPackageIds += pkg.id
            val base = first.seriesTitle ?: first.title
            val key = base
            val old = seriesQueue[key]?.removeFirstOrNull()
            val origin = nextOrigin(pkg.id)
            val seriesId: String
            var maxSeason = 0
            if (old != null) {
                seriesId = old.id
                keptSeriesIds += old.id
                // Same package-follow rule as channels (see above).
                val moved = old.packageId == old.originPackageId &&
                    old.packageId != pkg.id
                seriesUpserts += old.copy(
                    sourceUrl = first.url, title = base, posterUrl = first.logo,
                    packageId = if (moved) pkg.id else old.packageId,
                    sortOrder = if (moved) nextSort(pkg.id) else old.sortOrder,
                    originSortOrder = origin, originPackageId = pkg.id
                )
            } else {
                seriesId = UUID.randomUUID().toString()
                seriesUpserts += SeriesEntity(
                    id = seriesId, profileId = profileId, packageId = pkg.id,
                    sourceUrl = first.url, title = base, posterUrl = first.logo,
                    sortOrder = nextSort(pkg.id), originSortOrder = origin,
                    originPackageId = pkg.id
                )
                keptSeriesIds += seriesId
            }
            val epQueue = episodeQueues[seriesId]
            var nextEp = 1
            for (ep in eps) {
                val season = ep.season ?: 1
                val episodeNo = ep.episode ?: nextEp
                if (episodeNo >= nextEp) nextEp = episodeNo + 1
                if (season > maxSeason) maxSeason = season
                val epKey = "$season:$episodeNo"
                val oldEp = epQueue?.get(epKey)?.removeFirstOrNull()
                if (oldEp != null) {
                    episodeUpserts += oldEp.copy(
                        title = ep.title, sourceUrl = ep.url, thumbUrl = ep.logo
                    )
                } else {
                    episodeUpserts += EpisodeEntity(
                        id = UUID.randomUUID().toString(), seriesId = seriesId,
                        seasonNumber = season, episodeNumber = episodeNo,
                        title = ep.title, sourceUrl = ep.url, thumbUrl = ep.logo
                    )
                }
                processed++
                if (processed % 200 == 0) {
                    onProgress(ImportProgress.Loading(processed, totalItems))
                }
            }
            val idx = seriesUpserts.indexOfLast { it.id == seriesId }
            if (idx >= 0) {
                val s = seriesUpserts[idx]
                // The fresh import IS the truth: a season the provider
                // removed must drop the count (the old maxOf() kept a
                // removed season displayed forever, v1.0.4).
                seriesUpserts[idx] = s.copy(seasonsCount = maxSeason)
            }
        }
        onProgress(ImportProgress.Loading(processed, totalItems))

        // ---- write (batched) + deletes (chunked, profile-scoped) ----
        //
        // v1.0.3 — the 2026-11-30 stall + "too many SQL variables":
        // the write phase ran with NO progress after the last
        // Loading(150429, 150429), and then a single
        // `DELETE ... NOT IN (:keepIds)` with ~150 000 placeholders
        // exceeded SQLite's variable limit (999 on API 28 / 32766
        // max) and failed. Two fixes:
        //
        // 1. Deletes remove EXACTLY the stale ids, computed from this
        //    profile's own matching queues (kept ∪ stale == every row
        //    that existed at import start, so this removes precisely
        //    what NOT IN removed), via the *ByIds DAO methods with
        //    `IN (:ids)`, chunked to ≤500 ids per statement. A NOT IN
        //    list must NEVER be chunked: `NOT IN (chunk1)` would
        //    delete the rows of every other chunk. The delete-all-by-
        //    profile branch is kept ONLY when the kept set is empty
        //    (no placeholders — safe). Every delete here is scoped
        //    to the profile being imported — no other profile's rows
        //    are ever touched (coach's standing rule: adding a new
        //    list never deletes the old lists).
        //
        // 2. Progress is emitted during the whole write (Saving,
        //    then Verifying), so the bar never stands still at 100%.
        // Existing provider packages keep their stored order; only
        // refresh originSortOrder for packages seen in this import.
        for (pkg in existingPkgs) {
            if (!pkg.userCreated) {
                val origin = pkgOrigin[pkg.kind to pkg.sourcePackageId]
                if (origin != null && pkg.originSortOrder != origin) {
                    pkgUpserts += pkg.copy(originSortOrder = origin)
                }
            }
        }
        // Stale rows: leftovers of the matching queues (this profile only).
        val staleChannelIds = channelQueue.values.flatten().map { it.id }
        val staleMovieIds = movieQueue.values.flatten().map { it.id }
        val staleSeriesIds = seriesQueue.values.flatten().map { it.id }
        // Episodes, split by series: stale episodes of kept series
        // vs. episodes of removed series (deleted explicitly before
        // their series rows; the FK CASCADE would also remove them).
        val staleEpisodesOfKeptSeries: Map<String, List<String>> =
            keptSeriesIds.associateWith { seriesId ->
                episodeQueues[seriesId]?.values?.flatten().orEmpty().map { it.id }
            }
        val staleEpisodesOfRemovedSeries: List<String> = episodeQueues
            .filterKeys { it !in keptSeriesIds }
            .values.flatMap { it.values.flatten() }.map { it.id }
        val staleEpisodeIds =
            staleEpisodesOfKeptSeries.values.flatten() + staleEpisodesOfRemovedSeries
        // Episodes of kept series, grouped ONCE (filtering
        // episodeUpserts per series inside the loop was
        // O(series × episodes) — minutes on a big series list).
        val episodesBySeriesUpsert = episodeUpserts.groupBy { it.seriesId }
        // Provider packages this profile lost, per kind.
        val stalePackageIdsByKind: Map<String, List<String>> =
            PackageKind.values().associate { kind ->
                kind.name to existingPkgs
                    .filter { it.kind == kind.name && !it.userCreated && it.id !in keptPackageIds }
                    .map { it.id }
            }
        // Kept provider packages per kind (for the empty-kept branch).
        val keptPackageIdsByKind: Map<String, List<String>> =
            PackageKind.values().associate { kind ->
                val keptForKind = existingPkgs
                    .filter { it.kind == kind.name && !it.userCreated && it.id in keptPackageIds }
                    .map { it.id } + pkgUpserts
                    .filter { it.kind == kind.name }
                    .map { it.id }
                kind.name to keptForKind
            }
        // Favorites of removed items go with them (chunked below).
        deletedIds.addAll(staleChannelIds + staleMovieIds + staleSeriesIds + staleEpisodeIds)

        fun chunks(n: Int): Int = (n + BATCH - 1) / BATCH
        var writeTotal = chunks(pkgUpserts.size) + chunks(channelUpserts.size) +
            chunks(movieUpserts.size) + chunks(seriesUpserts.size) +
            chunks(episodeUpserts.size) + chunks(deletedIds.size)
        writeTotal += if (keptChannelIds.isEmpty()) 1 else chunks(staleChannelIds.size)
        writeTotal += if (keptMovieIds.isEmpty()) 1 else chunks(staleMovieIds.size)
        var episodeSteps = 0
        for (seriesId in keptSeriesIds) {
            val keptEp = episodesBySeriesUpsert[seriesId].orEmpty()
            episodeSteps += if (keptEp.isEmpty()) 1
            else chunks(staleEpisodesOfKeptSeries[seriesId].orEmpty().size)
        }
        episodeSteps += chunks(staleEpisodesOfRemovedSeries.size)
        writeTotal += episodeSteps
        writeTotal += if (keptSeriesIds.isEmpty()) 1 else chunks(staleSeriesIds.size)
        for (kind in PackageKind.values()) {
            val keptForKind = keptPackageIdsByKind[kind.name].orEmpty()
            val stalePkgs = stalePackageIdsByKind[kind.name].orEmpty()
            writeTotal += if (keptForKind.isEmpty()) {
                existingPkgs.count { it.kind == kind.name && !it.userCreated }
            } else chunks(stalePkgs.size)
        }
        writeTotal = writeTotal.coerceAtLeast(1)
        var writeDone = 0
        fun emitSaving() {
            onProgress(ImportProgress.Saving(writeDone, writeTotal))
        }
        suspend fun step(block: suspend () -> Unit) {
            block()
            writeDone++
            emitSaving()
        }
        emitSaving()
        for (batch in pkgUpserts.chunked(BATCH)) step { catalog.upsertPackages(batch) }
        for (batch in channelUpserts.chunked(BATCH)) step { catalog.upsertChannels(batch) }
        for (batch in movieUpserts.chunked(BATCH)) step { catalog.upsertMovies(batch) }
        for (batch in seriesUpserts.chunked(BATCH)) step { catalog.upsertSeriesList(batch) }
        for (batch in episodeUpserts.chunked(BATCH)) step { catalog.upsertEpisodes(batch) }

        // ---- delete what the provider removed (favorites go with it) ----
        for (ids in deletedIds.toList().chunked(BATCH)) step { favorites.deleteByIds(ids) }
        if (keptChannelIds.isEmpty()) {
            step { catalog.deleteChannelsByProfile(profileId) }
        } else {
            for (ids in staleChannelIds.chunked(BATCH)) step { catalog.deleteChannelsByIds(ids) }
        }
        if (keptMovieIds.isEmpty()) {
            step { catalog.deleteMoviesByProfile(profileId) }
        } else {
            for (ids in staleMovieIds.chunked(BATCH)) step { catalog.deleteMoviesByIds(ids) }
        }
        // Episodes first (FK to series), then the series rows.
        for (seriesId in keptSeriesIds) {
            val keptEp = episodesBySeriesUpsert[seriesId].orEmpty()
            if (keptEp.isEmpty()) {
                step { catalog.deleteEpisodesBySeries(seriesId) }
            } else {
                for (ids in staleEpisodesOfKeptSeries[seriesId].orEmpty().chunked(BATCH)) {
                    step { catalog.deleteEpisodesByIds(ids) }
                }
            }
        }
        for (ids in staleEpisodesOfRemovedSeries.chunked(BATCH)) {
            step { catalog.deleteEpisodesByIds(ids) }
        }
        if (keptSeriesIds.isEmpty()) {
            step { catalog.deleteSeriesByProfile(profileId) }
        } else {
            for (ids in staleSeriesIds.chunked(BATCH)) step { catalog.deleteSeriesByIds(ids) }
        }
        // Provider packages not seen in this import are deleted.
        // User packages are never deleted by an import.
        for (kind in PackageKind.values()) {
            val keptForKind = keptPackageIdsByKind[kind.name].orEmpty()
            val stalePkgs = stalePackageIdsByKind[kind.name].orEmpty()
            if (keptForKind.isEmpty()) {
                for (pkg in existingPkgs) {
                    if (pkg.kind == kind.name && !pkg.userCreated) {
                        step { catalog.deletePackage(pkg.id) }
                    }
                }
            } else {
                for (ids in stalePkgs.chunked(BATCH)) step { catalog.deletePackagesByIds(ids) }
            }
        }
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
        if (loaded != discovered) {
            throw IllegalStateException(
                "counts mismatch: discovered=$discovered loaded=$loaded"
            )
        }
        profiles.setCounts(
            profileId, loaded.packages, loaded.channels, loaded.films, loaded.series
        )
        return loaded
    }
}
