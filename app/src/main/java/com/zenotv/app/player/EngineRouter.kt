package com.zenotv.app.player

/**
 * EngineRouter (plan §6): picks the FIRST engine from cheap information
 * only — source type, extension, MIME, protocol, DRM presence, subtitle
 * format — without starting any engine. The first pick is never final:
 * the fallback chain (§7) continues on its own if it fails.
 *
 * Decision table (Auto mode):
 *  MP4/WebM standard, device-supported codec  -> ExoPlayer
 *  HLS (m3u8) / DASH official                 -> ExoPlayer
 *  Widevine DRM (licensed, never Netflix)      -> ExoPlayer (only possible)
 *  m3u link after resolving                    -> ExoPlayer if standard, else VLC
 *  Heavy MKV, multi-audio                      -> ExoPlayer, then VLC
 *  Heavy ASS/SSA subtitles / advanced image
 *    processing (upscaling, tone-mapping)      -> mpv directly (ASS reference)
 *  Rare extension (old AVI, RM, FLV, raw TS,
 *    VOB, ISO/DVD)                             -> VLC directly
 *  RTSP / MMS / non-standard protocol          -> VLC directly
 *  Damaged / incomplete file                   -> VLC directly
 *  Totally unknown source                      -> ExoPlayer, then VLC, then mpv
 *
 * Single-engine mode (Settings: ExoPlayer / VLC / mpv): the chosen
 * engine is the ONLY engine. There is no fallback in that mode —
 * ever. On failure the controller shows «Lecture impossible».
 */
object EngineRouter {

    enum class Mode { AUTO, EXO_ONLY, VLC_ONLY, MPV_ONLY }

    private val VLC_DIRECT_EXTENSIONS = setOf(
        "avi", "rm", "rmvb", "flv", "vob", "iso", "img", "wmv", "asf",
        "divx", "xvid", "f4v", "swf", "3gp", "mts", "m2ts", "m2v", "vro",
        "ogv", "ogm", "dts", "ac3", "ape", "mpc", "wv", "tak", "opus"
    )

    private val VLC_DIRECT_SCHEMES = setOf("rtsp", "rtsps", "mms", "mmsh", "rtmp")

    /**
     * T-035 — routeFor: the declared manifest type wins over
     * inference, in this order:
     *  1. forced engine (Settings single-engine mode),
     *  2. declared manifest type (KODIPROP `manifest_type`):
     *     "hls" → ExoPlayer first (HLS is its home turf),
     *     "mpd" → ExoPlayer first (DASH),
     *  3. a known-host lesson (T-034): a host that proved to
     *     serve manifests from `.ts` URLs → ExoPlayer first,
     *  4. URL inference (the existing [chooseAuto] table),
     *  5. progressive default ([defaultEngine]).
     * [hostFormat] is the lesson's format for this source's host
     * (null = no lesson). Returns the first engine AND the format
     * the ladder starts on.
     */
    data class Route(val engine: EngineId, val format: LiveLadder.Format)

    fun routeFor(
        source: PlaySource, mode: Mode, defaultEngine: EngineId,
        hostFormat: LiveLadder.Format? = null
    ): Route {
        val engine = when (mode) {
            Mode.EXO_ONLY -> EngineId.EXO
            Mode.VLC_ONLY -> EngineId.VLC
            Mode.MPV_ONLY -> EngineId.MPV
            Mode.AUTO -> {
                val declared = source.manifestType?.lowercase()
                if (declared == "hls" || declared == "mpd") {
                    EngineId.EXO
                } else if (hostFormat != null) {
                    EngineId.EXO
                } else {
                    chooseAuto(source, defaultEngine)
                }
            }
        }
        val format = LiveLadder.formatOf(source.uri, source.manifestType)
        return Route(engine, format)
    }

    fun firstEngine(source: PlaySource, mode: Mode, defaultEngine: EngineId): EngineId {
        return when (mode) {
            Mode.EXO_ONLY -> EngineId.EXO
            Mode.VLC_ONLY -> EngineId.VLC
            Mode.MPV_ONLY -> EngineId.MPV
            Mode.AUTO -> chooseAuto(source, defaultEngine)
        }
    }

    private fun chooseAuto(source: PlaySource, defaultEngine: EngineId): EngineId {
        val uri = source.uri.lowercase()
        val scheme = uri.substringBefore("://", "")
        if (scheme in VLC_DIRECT_SCHEMES) return EngineId.VLC
        val ext = uri.substringAfterLast('.', "").substringBefore('?')
        if (ext in VLC_DIRECT_EXTENSIONS) return EngineId.VLC
        // DRM can only be ExoPlayer (Widevine).
        if (source.drmLicenseUrl != null) return EngineId.EXO
        // Heavy ASS/SSA subtitles: mpv is the reference renderer
        // (plan §6, §14) — go there first instead of losing the
        // formatting on ExoPlayer and switching afterwards.
        val sub = source.subtitleUri?.lowercase().orEmpty()
        if (sub.endsWith(".ass") || sub.endsWith(".ssa")) return EngineId.MPV
        // Damaged / incomplete local files go straight to VLC.
        if (isLikelyDamaged(source)) return EngineId.VLC
        return defaultEngine
    }

    /** A local file that is still downloading / truncated is a VLC job. */
    private fun isLikelyDamaged(source: PlaySource): Boolean {
        val uri = source.uri
        if (uri.startsWith("http")) return false
        return try {
            val f = java.io.File(uri.removePrefix("file://"))
            f.exists() && f.name.contains(".part", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    /** After a failure, which engine is next? At most two switches
     *  (§7): EXO -> VLC -> MPV, then an honest error. Never a loop. */
    fun nextEngine(failed: EngineId): EngineId? {
        return when (failed) {
            EngineId.EXO -> EngineId.VLC
            EngineId.VLC -> EngineId.MPV
            EngineId.MPV -> null // all three tried — honest error, no infinite loop
        }
    }

    /**
     * Crash guard (preview crash 2026-11-30, Infinix X650C / SDK 28):
     * a source with no usable stream address must NEVER reach an
     * engine. The phantom «dino» row (the playlist name stored as a
     * channel) carries an empty / scheme-less URI; handed verbatim to
     * ExoPlayer then libVLC/libmpv, it died inside unguarded native
     * code with no Java exception and no crash report. This is the
     * single gate every playback entry point checks first
     * (PlayerController.play, every engine's prepare, LiveTv preview).
     *
     * Accepts: http/https/rtsp(s)/rtmp/mms(s)/file/content URLs with a
     * non-empty address after "://", and absolute local paths
     * ("/storage/…"). Rejects: blank, bare words ("dino"), relative
     * paths, unknown schemes. A plain .m3u playlist URL is NOT
     * rejected here — VLC parses playlists natively.
     */
    fun isPlayableUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        val u = uri.trim()
        if (u.startsWith("/")) return true // absolute local file path
        val schemeEnd = u.indexOf("://")
        if (schemeEnd <= 0) return false // bare word / relative path
        val scheme = u.substring(0, schemeEnd).lowercase()
        if (scheme !in setOf(
                "http", "https", "rtsp", "rtsps", "rtmp",
                "mms", "mmsh", "file", "content"
            )
        ) return false
        return u.substring(schemeEnd + 3).isNotBlank()
    }

    /** Same gate for a whole [PlaySource]. */
    fun isPlayable(source: PlaySource): Boolean = isPlayableUri(source.uri)

    /** The full fallback chain in order (for the self-test / UI badge). */
    val FALLBACK_CHAIN: List<EngineId> = listOf(
        EngineId.EXO, EngineId.VLC, EngineId.MPV
    )
}
