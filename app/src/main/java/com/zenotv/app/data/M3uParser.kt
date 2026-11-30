package com.zenotv.app.data

import java.io.BufferedReader

/**
 * #EXTM3U parser + content classification.
 *
 * When a list contains many channels, many films and many series, the
 * app separates the content into THREE separate interfaces:
 * Channels / Films / Series. Classification rules:
 *  - group-title containing "série/series/مسلسل" or a S01E01 pattern
 *    in the title -> SERIES (episode)
 *  - group-title containing "film/movie/سينما" or a video file
 *    extension (.mkv/.mp4/.avi) in a VOD group -> FILM
 *  - otherwise (live stream, no file extension) -> CHANNEL
 *
 * COMPLETE-LOAD RULE (no omissions): the parser NEVER silently drops
 * an entry. Unusual characters, missing logos and duplicate names or
 * duplicate URLs are all kept — every playable line becomes an entry.
 * The only lines that cannot become entries are #EXTINF headers with
 * no URL after them; those are COUNTED as malformed and reported to
 * the caller (never hidden). Bare URL lines (no #EXTINF above them)
 * become entries titled from the file name. Parsing is streaming
 * (line by line, background thread, progress callback) so lists of
 * tens of thousands of entries work without blocking the UI.
 *
 * Real-provider variants handled here (they used to lose entries):
 *  - `#EXTGRP:<group>` between (or before) #EXTINF and its URL: it
 *    is the entry's group, it never kills the pending entry — and
 *    it belongs to THAT entry only, never to the entries after it.
 *  - Any other `#` directive between #EXTINF and its URL: ignored,
 *    it does not end the entry either — only a new #EXTINF, a
 *    second #EXTM3U, or end-of-file closes a pending entry.
 *  - A title containing commas: the title starts after the FIRST
 *    comma OUTSIDE quotes (a comma inside a quoted attribute is
 *    not the delimiter).
 *  - A leading UTF-8 BOM, single-quoted / unquoted attributes,
 *    `Group-Title` capitalisation, and a blank group-title (=
 *    no group, never the list name).
 *  - `.ts` URLs are live transport streams (CHANNEL), not films:
 *    only real VOD extensions (.mkv/.mp4/.avi/.mov/.webm/.m4v)
 *    make a FILM on their own.
 *  - `mediaPlaylist` is true ONLY when HLS markers are seen AND
 *    no channel-like #EXTINF was seen (a segment `#EXTINF:10.0,`
 *    line of a media playlist has no attributes and no title, so
 *    it does not count): a real channel list that happens to
 *    contain an #EXT-X-… line is a list, never one stream.
 *
 * EPG: none. `tvg-id` / `tvg-logo` / `tvg-name` are kept as plain
 * attributes (logo + display name only). `x-tvg-url` (an EPG playlist
 * URL that some providers put in the #EXTM3U header) is IGNORED —
 * never read, never fetched. There is no EPG in Zeno TV.
 */
object M3uParser {

    data class M3uEntry(
        val title: String,
        val url: String,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val kind: ContentKind,
        /** Series base title ("Breaking Bad" for "Breaking Bad S01E01"). */
        val seriesTitle: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    )

    data class Classification(
        val channels: List<M3uEntry>,
        val films: List<M3uEntry>,
        val series: List<M3uEntry>
    )

    /** Result of a full parse: every entry, plus what could not be one. */
    data class ParseResult(
        val entries: List<M3uEntry>,
        /** #EXTINF headers with no playable URL after them. */
        val malformedLines: Int,
        /**
         * True when the text is a single HLS *media* playlist (one
         * stream: #EXT-X-STREAM-INF / #EXT-X-TARGETDURATION /
         * #EXT-X-MEDIA-SEQUENCE) AND no channel-like #EXTINF entry
         * was seen (segment `#EXTINF:10.0,` lines do not count).
         * The importer treats such a source as one channel instead
         * of parsing its media segments as channels. A real list
         * (with #EXTINF entries) is never a media playlist, even
         * if it contains an #EXT-X-… line.
         */
        val mediaPlaylist: Boolean = false
    )

    private val SERIES_EPISODE = Regex("(?i)s\\d{1,2}e\\d{1,3}")
    private val SERIES_EPISODE_FULL = Regex("(?i)\\bs(\\d{1,2})e(\\d{1,3})\\b")
    private val VIDEO_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|ts)$")
    /** VOD file extensions only — .ts is a live stream, not a film. */
    private val VOD_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v)$")
    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS = listOf("film", "movie", "cinéma", "cinema", "vod", "فيلم", "أفلام", "افلام")
    private val URL_LIKE = Regex("(?i)^(https?|rtsp|rtmp|rtmps|mms|ftp|file)://.+")
    private val MEDIA_PLAYLIST_MARKERS = listOf(
        "#EXT-X-STREAM-INF", "#EXT-X-TARGETDURATION", "#EXT-X-MEDIA-SEQUENCE"
    )

    /** Streaming parse: reads line by line, reports progress. */
    fun parse(reader: BufferedReader, onProgress: (scanned: Int) -> Unit = {}): ParseResult {
        val entries = mutableListOf<M3uEntry>()
        val outcome = scanLines(reader, onProgress) { entries += it }
        return ParseResult(entries, outcome.malformed, outcome.mediaPlaylist)
    }

    /**
     * Exact counts from one streaming discovery pass ([discover]):
     * series are DISTINCT series (one per series title + group),
     * never episode lines; packages are distinct (kind, group).
     */
    data class Discovery(
        val channels: Int,
        val films: Int,
        val series: Int,
        val packages: Int,
        /** All entry lines: channels + films + individual episodes. */
        val totalEntries: Int,
        val malformed: Int,
        val mediaPlaylist: Boolean = false
    )

    /**
     * Phase-1 discovery (v1.0.5): one streaming pass that counts
     * exactly — channels / films / distinct series / distinct
     * packages — WITHOUT retaining any entry. The only sets kept
     * are the distinct series keys and package keys: series keys
     * are 128-bit MD5 hashes of (series title, group), so even a
     * 150 000-series list holds ~32 bytes per series, never the
     * titles themselves. (Two different series sharing one MD5 is
     * a ~2^-70 event at this scale — exact for every real list.)
     * The returned [Discovery.totalEntries] is the load phase's
     * progress total (channels + films + episode lines).
     */
    fun discover(reader: BufferedReader, onProgress: (scanned: Int) -> Unit = {}): Discovery {
        var channels = 0
        var films = 0
        var episodeLines = 0
        val md = java.security.MessageDigest.getInstance("MD5")
        val seriesKeys = HashSet<Pair<Long, Long>>()
        val packageKeys = HashSet<String>()
        val outcome = scanLines(reader, onProgress) { e ->
            val group = e.group ?: "Sans groupe"
            packageKeys += when (e.kind) {
                ContentKind.CHANNEL -> "CHANNEL"
                ContentKind.FILM -> "MOVIE"
                else -> "SERIES"
            } + "\u0001" + group
            when (e.kind) {
                ContentKind.CHANNEL -> channels++
                ContentKind.FILM -> films++
                ContentKind.SERIES -> {
                    episodeLines++
                    md.reset()
                    md.update((e.seriesTitle ?: e.title).toByteArray(Charsets.UTF_8))
                    md.update(1)
                    md.update(group.toByteArray(Charsets.UTF_8))
                    val d = md.digest()
                    var hi = 0L
                    var lo = 0L
                    for (i in 0 until 8) hi = (hi shl 8) or (d[i].toLong() and 0xFFL)
                    for (i in 8 until 16) lo = (lo shl 8) or (d[i].toLong() and 0xFFL)
                    seriesKeys += hi to lo
                }
                else -> Unit
            }
        }
        return Discovery(
            channels = channels, films = films, series = seriesKeys.size,
            packages = packageKeys.size,
            totalEntries = channels + films + episodeLines,
            malformed = outcome.malformed, mediaPlaylist = outcome.mediaPlaylist
        )
    }

    /**
     * Streaming entry pass (v1.0.5): feeds each entry to [onEntry]
     * as it is read and then drops it — the caller must never
     * accumulate the entries. The reader is closed by this call.
     */
    fun forEachEntry(
        reader: BufferedReader,
        onEntry: (M3uEntry) -> Unit,
        onProgress: (scanned: Int) -> Unit = {}
    ) {
        scanLines(reader, onProgress, onEntry)
    }

    internal class ScanOutcomeBox(var malformed: Int = 0, var mediaPlaylist: Boolean = false)

    /**
     * Pull-based entry stream (v1.0.5): the same line state
     * machine as [parse]/[discover], but as a lazy [Sequence] —
     * the caller pulls one entry at a time and may do suspend
     * work (database writes) between pulls. Nothing is ever
     * accumulated: one line in, one entry out. [malformed] and
     * [mediaPlaylist] are valid once the sequence is exhausted.
     * The caller owns the reader and must close it (e.g. with
     * `use`) after the loop.
     */
    class EntryStream internal constructor(
        private val sequence: Sequence<M3uEntry>,
        private val outcome: ScanOutcomeBox
    ) : Sequence<M3uEntry> by sequence {
        /** #EXTINF headers with no playable URL after them. */
        val malformed: Int get() = outcome.malformed
        /**
         * True when the text is a single HLS *media* playlist —
         * see [ParseResult.mediaPlaylist].
         */
        val mediaPlaylist: Boolean get() = outcome.mediaPlaylist
    }

    /**
     * Streaming entry source for the importer: each pull reads
     * the next entry from the reader, nothing is retained.
     */
    fun streamEntries(
        reader: BufferedReader,
        onProgress: (scanned: Int) -> Unit = {}
    ): EntryStream {
        val outcome = ScanOutcomeBox()
        val seq = sequence {
            var malformed = 0
            var scanned = 0
            var mediaPlaylist = false
            var sawChannelExtinf = false
            var pending: PendingExtinf? = null
            // Last #EXTGRP seen: the group of the NEXT #EXTINF only
            // (some providers put #EXTGRP before #EXTINF, others
            // between #EXTINF and its URL). It is consumed by that
            // one entry and never leaks to the entries after it.
            var lastExtgrp: String? = null

            for (raw in reader.lineSequence()) {
                val line = raw.trim().removePrefix("\uFEFF")
                scanned++
                if (scanned % 200 == 0) onProgress(scanned)
                if (line.isEmpty()) continue
                if (MEDIA_PLAYLIST_MARKERS.any { line.startsWith(it) }) {
                    mediaPlaylist = true
                }
                when {
                    line.startsWith("#EXTM3U") -> {
                        // An #EXTM3U header ends a pending entry with no URL.
                        // (Any x-tvg-url=... in this header is ignored: no EPG.)
                        if (pending != null) { malformed++; pending = null }
                    }
                    line.startsWith("#EXTINF:") -> {
                        // Previous #EXTINF never got its URL line.
                        if (pending != null) malformed++
                        // v1.0.6: attributes are scanned from the
                        // HEADER only (before the title comma) —
                        // the title after the comma is free text
                        // and must never feed the attribute scan
                        // (a long title used to make the old regex
                        // scan quadratic and freeze the import).
                        val attrs = parseAttrs(headerBeforeTitle(line)).toMutableMap()
                        if (attrs["group-title"].isNullOrBlank()) {
                            lastExtgrp?.let { attrs["group-title"] = it }
                        }
                        lastExtgrp = null // consumed by this entry only
                        // Channel-like #EXTINF: attributes or a title.
                        // A media-playlist segment (#EXTINF:10.0,)
                        // has neither and does not count.
                        if (attrs.isNotEmpty() || titleFromExtinf(line).isNotEmpty()) {
                            sawChannelExtinf = true
                        }
                        pending = PendingExtinf(attrs, line)
                    }
                    line.startsWith("#EXTGRP:") -> {
                        // The group of the pending entry (when it
                        // follows #EXTINF) or of the NEXT #EXTINF
                        // (when it precedes it) — never a lost entry,
                        // and never the group of later entries.
                        val grp = line.removePrefix("#EXTGRP:").trim()
                        if (grp.isNotEmpty()) {
                            val p = pending
                            if (p != null) {
                                if (p.attrs["group-title"].isNullOrBlank()) {
                                    pending = p.copy(attrs = p.attrs + ("group-title" to grp))
                                }
                            } else {
                                lastExtgrp = grp
                            }
                        }
                    }
                    line.startsWith("#EXTVLCOPT") -> {
                        // Player option for the pending entry: ignorable,
                        // it does not end the entry.
                    }
                    line.startsWith("#") -> {
                        // Other directives (#EXT-X-…, comments, …):
                        // ignorable — they do NOT end a pending
                        // entry, the URL may still follow. Only a
                        // new #EXTINF / #EXTM3U (above) or the end
                        // of the file closes a pending entry.
                    }
                    else -> {
                        // A URL line: it belongs to the pending #EXTINF,
                        // or it is a bare URL (its own entry).
                        val p = pending
                        if (p != null) {
                            val title = titleFromExtinf(p.line)
                                .ifEmpty { p.attrs["tvg-name"] ?: "Sans titre" }
                            yield(
                                toEntry(
                                    title, line, p.attrs["tvg-logo"],
                                    p.attrs["group-title"], p.attrs["tvg-id"]
                                )
                            )
                            pending = null
                        } else if (looksLikeMediaUrl(line)) {
                            val title = titleFromUrl(line)
                            yield(toEntry(title, line, null, null, null))
                        }
                    }
                }
            }
            if (pending != null) malformed++
            onProgress(scanned)
            outcome.malformed = malformed
            // A media playlist has no channel-like #EXTINF entries at
            // all: only then may the importer collapse the source to
            // one channel.
            outcome.mediaPlaylist = mediaPlaylist && !sawChannelExtinf
        }
        return EntryStream(seq, outcome)
    }

    private data class ScanOutcome(val malformed: Int, val mediaPlaylist: Boolean)

    /**
     * The single line state machine behind [parse], [discover]
     * and [forEachEntry]: identical behaviour for all three —
     * a list parsed, counted or streamed is the same list.
     * (Pull-based: [streamEntries] is the implementation; this
     * is the push-based adapter over it.)
     */
    private fun scanLines(
        reader: BufferedReader,
        onProgress: (scanned: Int) -> Unit = {},
        onEntry: (M3uEntry) -> Unit
    ): ScanOutcome {
        val stream = streamEntries(reader, onProgress)
        reader.use {
            for (e in stream) onEntry(e)
        }
        return ScanOutcome(stream.malformed, stream.mediaPlaylist)
    }

    private data class PendingExtinf(val attrs: Map<String, String>, val line: String)

    private fun toEntry(
        title: String, url: String, logo: String?, group: String?, tvgId: String?
    ): M3uEntry {
        // A blank group is no group: the importer falls back to
        // "Sans groupe", never to the list name.
        val cleanGroup = group?.ifBlank { null }
        val kind = classify(title, url, cleanGroup)
        val ep = if (kind == ContentKind.SERIES) parseEpisodeInfo(title) else null
        return M3uEntry(
            title = title, url = url, logo = logo, group = cleanGroup, tvgId = tvgId,
            kind = kind, seriesTitle = ep?.first, season = ep?.second,
            episode = ep?.third
        )
    }

    /**
     * Title of an #EXTINF line: text after the FIRST comma OUTSIDE
     * quotes. `#EXTINF:-1 tvg-name="A, B",Real Title` -> "Real Title"
     * (substringAfterLast(",") used to return " B", and
     * substringAfter(",") would return ` B",Real Title`).
     */
    private fun titleFromExtinf(line: String): String {
        val i = titleCommaIndex(line)
        return if (i < 0) "" else line.substring(i + 1).trim()
    }

    /**
     * Index of the first comma OUTSIDE quotes: the attributes end
     * here and the title begins. `#EXTINF:-1 <attrs>,<title>` —
     * everything before this comma is the header, everything after
     * it is free title text that must never be scanned as
     * attributes (see [parseAttrs]).
     */
    private fun titleCommaIndex(line: String): Int {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) return i
        }
        return -1
    }

    /**
     * Header of an #EXTINF line: the part before the title comma
     * (the whole line when there is no title comma). Only this
     * part may contain attributes.
     */
    private fun headerBeforeTitle(line: String): String {
        val i = titleCommaIndex(line)
        return if (i < 0) line else line.substring(0, i)
    }

    /**
     * "Breaking Bad S01E01 - Pilot" -> ("Breaking Bad", 1, 1).
     * No SxxExx pattern -> (title, null, null).
     */
    fun parseEpisodeInfo(title: String): Triple<String, Int?, Int?> {
        val m = SERIES_EPISODE_FULL.find(title) ?: return Triple(title, null, null)
        val base = title.substring(0, m.range.first)
            .trim().removeSuffix("-").removeSuffix(":").trim()
            .ifEmpty { title }
        return Triple(
            base,
            m.groupValues[1].toIntOrNull(),
            m.groupValues[2].toIntOrNull()
        )
    }

    private fun looksLikeMediaUrl(line: String): Boolean {
        if (URL_LIKE.containsMatchIn(line)) return true
        // Bare path / file name: no spaces, no markup — an HTML
        // error page (or any junk line) must never become entries.
        if (line.contains(' ') || line.contains('<') || line.contains('>')) return false
        // Local path or bare file name with a media extension.
        // v1.0.3: also .m3u / .ts playlist or stream links and bare
        // provider links such as `get.php?...` — the URL extension
        // NEVER decides the type on its own; only the fetched
        // content does.
        val beforeQuery = line.substringBefore('?')
        return VIDEO_EXT.containsMatchIn(beforeQuery) ||
            beforeQuery.endsWith(".m3u", ignoreCase = true) ||
            beforeQuery.endsWith(".m3u8", ignoreCase = true) ||
            beforeQuery.endsWith(".ts", ignoreCase = true) ||
            beforeQuery.contains("get.php", ignoreCase = true)
    }

    private fun titleFromUrl(url: String): String {
        val name = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return name.ifEmpty { url }
    }

    /** In-memory parse (kept for the self-test and small inputs). */
    fun parse(text: String): List<M3uEntry> =
        parse(text.reader().buffered()).entries

    fun classify(entries: List<M3uEntry>): Classification {
        return Classification(
            channels = entries.filter { it.kind == ContentKind.CHANNEL },
            films = entries.filter { it.kind == ContentKind.FILM },
            series = entries.filter { it.kind == ContentKind.SERIES }
        )
    }

    private fun classify(title: String, url: String, group: String?): ContentKind {
        val g = group?.lowercase().orEmpty()
        if (SERIES_WORDS.any { g.contains(it) } || SERIES_EPISODE.containsMatchIn(title)) {
            return ContentKind.SERIES
        }
        if (FILM_WORDS.any { g.contains(it) }) {
            return ContentKind.FILM
        }
        // A VOD file extension on its own is a film — but NOT .ts:
        // a live transport-stream URL is a channel, not a film.
        if (VOD_EXT.containsMatchIn(url.substringBefore('?'))) {
            return ContentKind.FILM
        }
        return ContentKind.CHANNEL
    }

    /**
     * Attributes of an #EXTINF header (v1.0.6 — rewritten).
     *
     * THE v1.0.5 STALL (coach 2026-11-30: import frozen at
     * «Chargement… 41800 / 150429», no crash, no report): the old
     * code ran TWO backtracking regexes over the WHOLE #EXTINF
     * line — title included. On a long unbroken run of word
     * characters (`[\w-]+` grabbing the run, then backtracking
     * char by char looking for `=`), both regexes are QUADRATIC:
     * measured on the real parser — a 50 000-char title costs
     * 6.6 s (quoted) + 14.0 s (bare) for ONE entry, a 200 KB line
     * more than 60 s — and the same line is parsed in all three
     * passes (discovery + load 2a + load 2b), so one pathological
     * entry freezes the import thread for minutes with no
     * exception, no Failed and no crash report, while the UI
     * stays alive on the frozen counter. A title with spaces is
     * safe (spaces break the runs); the trigger is one long
     * unbroken word run (long slug / id / token in the title, or
     * in an attribute value).
     *
     * The fix has two layers:
     *  1. ONLY the header (before the title comma) is scanned —
     *     attributes live there by the M3U format; title text
     *     after the comma is never attribute input. This also
     *     fixes a latent misparse: title text such as
     *     `tvg-logo="…"` after the comma used to inject phantom
     *     attributes (a logo from the title when the line had
     *     none).
     *  2. NO regex at all: a single linear hand-rolled scan
     *     (`key=value`, double- or single-quoted value, or bare
     *     value up to whitespace / quote / comma). Quoted values
     *     are collected first, then bare ones — the same
     *     precedence as the old two-regex version. Keys are
     *     lower-cased (some providers write Group-Title) and the
     *     first occurrence wins. A value without a closing quote
     *     is taken to the end of the header (more forgiving than
     *     the old code, which dropped it) — a malformed line
     *     still yields its entry instead of stalling or losing it.
     *  Measured after the fix: the 50 000-char title line scans
     *  in < 1 ms (was 20.6 s); the 200 KB line in < 1 ms.
     */
    private fun parseAttrs(header: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        // Quoted values first, then bare ones (old precedence).
        scanAttrs(header, out, quotedOnly = true)
        scanAttrs(header, out, quotedOnly = false)
        return out
    }

    /** One linear pass over [header], collecting either the quoted
     *  or the bare `key=value` pairs into [out] (first wins). */
    private fun scanAttrs(header: String, out: MutableMap<String, String>, quotedOnly: Boolean) {
        var i = 0
        val n = header.length
        while (i < n) {
            // Skip separators and stray chars (':' after #EXTINF,
            // quotes, commas…).
            while (i < n && (header[i] == ' ' || header[i] == '\t')) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && isAttrKeyChar(header[i])) i++
            if (i == keyStart) {
                i++
                continue
            }
            val keyEnd = i
            if (i >= n || header[i] != '=') continue
            i++ // '='
            if (i >= n) break
            val q = header[i]
            val isQuoted = q == '"' || q == '\''
            if (isQuoted != quotedOnly) {
                // Wrong kind for this pass: skip the value.
                if (isQuoted) {
                    i++
                    while (i < n && header[i] != '"' && header[i] != '\'') i++
                    if (i < n) i++
                } else {
                    while (i < n && !isAttrValueEnd(header[i])) i++
                }
                continue
            }
            val value: String
            if (isQuoted) {
                i++
                val vStart = i
                while (i < n && header[i] != '"' && header[i] != '\'') i++
                value = header.substring(vStart, i)
                if (i < n) i++ // closing quote (either kind)
            } else {
                val vStart = i
                while (i < n && !isAttrValueEnd(header[i])) i++
                value = header.substring(vStart, i)
            }
            // A bare value must be non-empty (the old bare regex
            // `+` required at least one char); a quoted value may
            // be empty (`a=""` — the old quoted regex `*` kept it).
            if (isQuoted || value.isNotEmpty()) {
                out.putIfAbsent(header.substring(keyStart, keyEnd).lowercase(), value)
            }
        }
    }

    /** `[\w-]` exactly: ASCII letters / digits / '_' / '-'. */
    private fun isAttrKeyChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

    /** Ends a bare attribute value (same set as the old bare regex
     *  `[^\s"',]+` stops at, plus comma). */
    private fun isAttrValueEnd(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '"' || c == '\'' || c == ','

    /**
     * Whether a URL *may* be a playlist (m3u, or m3u8).
     * Extension-agnostic (v1.0.3 — coach's order: ALL m3u/m3u8
     * links, every extension): ANY http(s) URL may be a playlist —
     * `get.php?...`, extensionless links, `.ts` links — only
     * fetching and sniffing its content
     * ([ParseResult.mediaPlaylist]) decides. A .m3u8 URL can be
     * either a list or a single HLS stream; never gate on the
     * extension in the URL.
     */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.trim().lowercase()
        return u.startsWith("http://") || u.startsWith("https://")
    }
}
