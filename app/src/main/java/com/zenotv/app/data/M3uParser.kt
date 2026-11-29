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
         * #EXT-X-MEDIA-SEQUENCE), not a channel list. The importer
         * treats such a source as one channel instead of parsing
         * its media segments as channels.
         */
        val mediaPlaylist: Boolean = false
    )

    private val SERIES_EPISODE = Regex("(?i)s\\d{1,2}e\\d{1,3}")
    private val SERIES_EPISODE_FULL = Regex("(?i)\\bs(\\d{1,2})e(\\d{1,3})\\b")
    private val VIDEO_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|ts)$")
    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS = listOf("film", "movie", "cinéma", "cinema", "vod", "فيلم")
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
        var pending: PendingExtinf? = null

        reader.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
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
                        pending = PendingExtinf(parseAttrs(line), line)
                    }
                    line.startsWith("#EXTVLCOPT") -> {
                        // Player option for the pending entry: ignorable,
                        // it does not end the entry.
                    }
                    line.startsWith("#") -> {
                        // Other directives (#EXTGRP, …): a pending
                        // #EXTINF with no URL yet is malformed.
                        if (pending != null) { malformed++; pending = null }
                    }
                    else -> {
                        // A URL line: it belongs to the pending #EXTINF,
                        // or it is a bare URL (its own entry).
                        val p = pending
                        if (p != null) {
                            val title = p.line.substringAfterLast(",", "").trim()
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
        return ParseResult(entries, malformed, mediaPlaylist)
    }

    private data class PendingExtinf(val attrs: Map<String, String>, val line: String)

    private fun toEntry(
        title: String, url: String, logo: String?, group: String?, tvgId: String?
    ): M3uEntry {
        val kind = classify(title, url, group)
        val ep = if (kind == ContentKind.SERIES) parseEpisodeInfo(title) else null
        return M3uEntry(
            title = title, url = url, logo = logo, group = group, tvgId = tvgId,
            kind = kind, seriesTitle = ep?.first, season = ep?.second,
            episode = ep?.third
        )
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
        // Local path or bare file name with a media extension.
        return VIDEO_EXT.containsMatchIn(line.substringBefore('?')) ||
            line.endsWith(".m3u8", ignoreCase = true)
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
        if (FILM_WORDS.any { g.contains(it) } || VIDEO_EXT.containsMatchIn(url)) {
            // A video file in a series group is a series episode.
            if (SERIES_EPISODE.containsMatchIn(title)) return ContentKind.SERIES
            return ContentKind.FILM
        }
        return ContentKind.CHANNEL
    }

    private fun parseAttrs(line: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("""([\w-]+)="([^"]*)"""")
        for (m in re.findAll(line)) out[m.groupValues[1]] = m.groupValues[2]
        return out
    }

    /**
     * Whether a URL *may* be a playlist (m3u, or m3u8). A .m3u8 URL
     * can be either a list or a single HLS stream — only fetching
     * and sniffing its content ([ParseResult.mediaPlaylist]) decides.
     */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return u.endsWith(".m3u") || u.endsWith(".m3u8")
    }
}
