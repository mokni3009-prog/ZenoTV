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

        reader.useLines { lines ->
            for (raw in lines) {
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
                        val attrs = parseAttrs(line).toMutableMap()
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
                            entries += toEntry(
                                title, line, p.attrs["tvg-logo"],
                                p.attrs["group-title"], p.attrs["tvg-id"]
                            )
                            pending = null
                        } else if (looksLikeMediaUrl(line)) {
                            val title = titleFromUrl(line)
                            entries += toEntry(title, line, null, null, null)
                        }
                    }
                }
            }
        }
        if (pending != null) malformed++
        onProgress(scanned)
        // A media playlist has no channel-like #EXTINF entries at
        // all: only then may the importer collapse the source to
        // one channel.
        return ParseResult(entries, malformed, mediaPlaylist && !sawChannelExtinf)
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
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) return line.substring(i + 1).trim()
        }
        return ""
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

    private fun parseAttrs(line: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        // Double- or single-quoted values first, then unquoted ones.
        // Keys are lower-cased (some providers write Group-Title).
        val quoted = Regex("""([\w-]+)=["']([^"']*)["']""")
        for (m in quoted.findAll(line)) {
            out.putIfAbsent(m.groupValues[1].lowercase(), m.groupValues[2])
        }
        val bare = Regex("""([\w-]+)=([^\s"',]+)""")
        for (m in bare.findAll(line)) {
            out.putIfAbsent(m.groupValues[1].lowercase(), m.groupValues[2])
        }
        return out
    }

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
