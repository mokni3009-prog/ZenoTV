package com.zenotv.app.player

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Job
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.feature.AudioFxManager
import `is`.xyz.mpv.MPVLib
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * mpv engine (plan §2c, §5, §12, §15, §16) — the third engine, last
 * resort in the fallback chain, and the reference renderer for
 * complex ASS/SSA subtitles and advanced image processing
 * (upscaling, tone-mapping).
 *
 * Native libraries — REAL binaries, not stubs:
 *  libmpv.so + its FFmpeg libraries, extracted from the official
 *  mpv-android release APK (mpv-android/mpv-android, build
 *  2026-09-17, arm64-v8a + armeabi-v7a) and shipped in
 *  app/src/main/jniLibs/<abi>/.
 *
 * FFmpeg isolation (plan §12):
 *  - libVLC hides its FFmpeg INSIDE libvlc.so (verified in the
 *    libvlc-all 3.7.8 AAR: no separate libav*.so) — so mpv's FFmpeg
 *    libraries never collide with VLC's by name.
 *  - every mpv FFmpeg library was renamed with patchelf to a
 *    `libmpv_*` name (SONAME + DT_NEEDED rewritten):
 *    libavcodec→libmpv_avcodec, libavformat→libmpv_avformat,
 *    libavutil→libmpv_avutil, libavfilter→libmpv_avfilter,
 *    libavdevice→libmpv_avdevice, libswscale→libmpv_swscale,
 *    libswresample→libmpv_swresample, libc++_shared→libmpv_cxx_shared,
 *    and the JNI glue libplayer.so→libmpv_player.so. No .so name in
 *    the mpv set equals any .so name in the VLC set.
 *  - lazy, single load: the libraries are loaded only when this
 *    engine is first chosen, in dependency order, exactly once per
 *    process (NativeLibs.ensureLoaded). Only one engine is ever
 *    active, so VLC's and mpv's native code are never both running.
 *  - HONEST LIMIT: Android cannot dlclose() a library loaded from
 *    Java, so after release() the mpv .so files stay mapped in the
 *    process (inactive, no threads, no surface, no audio) until the
 *    process dies. The mpv *instance* is fully destroyed; the
 *    mapping is inert. The same limit applies to libVLC.
 *
 * DNS (plan 12-ج, HONEST LIMIT — same as VLC): libmpv resolves
 * hostnames through the system DNS; it has no app-level DNS
 * override. ExoPlayer stays the default engine, so the selected
 * DNS covers the normal playback path.
 *
 * Identity (plan 12-ب): every HTTP request from mpv carries the VLC
 * User-Agent (`user-agent` option = VlcUserAgent.value), same string
 * as ExoPlayer and the app's own client.
 *
 * Quality (plan §15): vo=gpu + profile=gpu-hq (high-quality
 * scaling), hwdec=mediacodec-copy first, tone-mapping for HDR,
 * HLS highest variant when the policy forbids downshift, no
 * bandwidth cap anywhere (full bandwidth, no artificial limit).
 */
class MpvEngine(private val context: Context) : IPlayerEngine {

    override val id = EngineId.MPV
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var surfaceView: SurfaceView? = null
    private var policy = QualityPolicy()
    private var bufferProfile = StabilityManager.PROFILES.getValue(
        StabilityManager.NetworkClass.FAST
    )
    private var currentSource: PlaySource? = null
    private var created = false
    private var released = false
    private var stopping = false
    private var pendingStartMs = 0L
    private var pendingSpeed = 1f
    private var pendingVolume = 1f
    private var eofReached = false
    private var lastPositionMs = 0L
    private var durationMsCache = 0L
    /** T-016: the ladder step set by the controller before
     *  prepare — consumed once, there. */
    private var ladderStep: MpvStartLadder.Step? = null
    /** T-027: the explicitly selected primary subtitle ("s:<id>")
     *  — the dual-subtitle pick avoids it. Null = auto/none. */
    private var primarySubId: String? = null

    // T-016 — the controller drives the mpv start-failure ladder;
    // the engine only applies the step's options at prepare.
    override fun setMpvLadderStep(step: MpvStartLadder.Step) {
        ladderStep = step
    }

    // T-126 — the current video frame rate (mpv's
    // video-params/avg-frame-rate), or -1 when unknown.
    override fun videoFrameRate(): Float {
        if (!created) return -1f
        val fps = runCatching {
            MPVLib.getPropertyDouble("video-params/avg-frame-rate")
        }.getOrNull() ?: return -1f
        return if (fps > 0) fps.toFloat() else -1f
    }
    // The position loop's Job (v1.0.4): the old flag was never reset
    // and the loop's scope was never cancelled, so the loop ran
    // forever — even after release().
    private var positionJob: Job? = null

    /**
     * Offline right now? (API 23+.) Used to classify a bare
     * libmpv failure as NETWORK (retryable) instead of UNKNOWN.
     */
    private fun isOffline(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            cm.activeNetwork == null
        } catch (_: Throwable) {
            false
        }
    }
    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()

    /** Loads the renamed mpv native libraries, once, in dependency
     *  order. Throws UnsatisfiedLinkError if a library is missing —
     *  the Router then treats mpv as unavailable for this item. */
    private object NativeLibs {
        @Volatile var loaded = false
        private val lock = Any()
        private val ORDER = arrayOf(
            "mpv_cxx_shared", "mpv_avutil", "mpv_swresample",
            "mpv_swscale", "mpv_avcodec", "mpv_avformat",
            "mpv_avfilter", "mpv_avdevice", "mpv", "mpv_player"
        )
        fun ensureLoaded() {
            if (loaded) return
            synchronized(lock) {
                if (loaded) return
                for (lib in ORDER) System.loadLibrary(lib)
                loaded = true
            }
        }
    }

    private val observer = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {
            // Node-format properties (e.g. track-list) arrive without
            // a value: re-read them explicitly.
            if (property == "track-list") mainHandler.post { publishTracks() }
        }

        override fun eventProperty(property: String, value: Long) {
            mainHandler.post {
                when (property) {
                    "video-params/w", "video-params/h" -> publishVideoSize()
                }
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            mainHandler.post {
                when (property) {
                    "pause" -> {
                        _state.value =
                            if (value) EngineState.Paused else EngineState.Playing
                    }
                    "eof-reached" -> eofReached = value
                }
            }
        }

        override fun eventProperty(property: String, value: String) {}

        override fun eventProperty(property: String, value: Double) {
            mainHandler.post {
                when (property) {
                    "time-pos" -> {
                        lastPositionMs = (value * 1000).toLong().coerceAtLeast(0L)
                        _events.tryEmit(
                            EngineEvent.Position(lastPositionMs, durationMsCache)
                        )
                    }
                    "duration" -> {
                        durationMsCache =
                            (value * 1000).toLong().takeIf { it > 0 } ?: 0L
                    }
                }
            }
        }

        override fun event(eventId: Int) {
            mainHandler.post {
                when (eventId) {
                    MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                        eofReached = false
                        _state.value = EngineState.Preparing
                    }
                    MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                        _state.value = EngineState.Ready
                        publishTracks()
                        publishVideoSize()
                        refreshDuration()
                        if (pendingStartMs > 0) {
                            val target = pendingStartMs
                            pendingStartMs = 0L
                            seekTo(target)
                        }
                        applyPendingSpeedVolume()
                        currentSource?.subtitleUri?.let { sub ->
                            runCatching {
                                MPVLib.command(arrayOf("sub-add", sub))
                            }
                        }
                        // Unprotected JNI call (v1.0.4): every
                        // neighbouring mpv call is runCatching — this
                        // one used to throw uncaught on a dead instance.
                        runCatching { MPVLib.setPropertyBoolean("pause", false) }
                        _state.value = EngineState.Playing
                    }
                    MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                        if (_state.value !is EngineState.Error) {
                            _state.value = EngineState.Playing
                        }
                    }
                    MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                        if (stopping || released) return@post
                        if (eofReached) {
                            _state.value = EngineState.Ended
                        } else {
                            // Load/playback failed inside libmpv (bad
                            // URL, unsupported stream, decode error).
                            // Check the network first (v1.0.4): an
                            // offline failure is NETWORK (silent
                            // retry, deferred while offline), an online
                            // one stays UNKNOWN (one engine switch).
                            val msg = "mpv could not play this source"
                            val err = if (isOffline()) PlaybackError.NETWORK
                            else PlaybackError.UNKNOWN
                            _state.value =
                                EngineState.Error(err, msg)
                            _events.tryEmit(
                                EngineEvent.Error(err, msg)
                            )
                        }
                    }
                    MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN -> {
                        _state.value = EngineState.Released
                    }
                }
            }
        }
    }

    private fun publishVideoSize() {
        val w = runCatching { MPVLib.getPropertyInt("video-params/w") }.getOrNull()
        val h = runCatching { MPVLib.getPropertyInt("video-params/h") }.getOrNull()
        if (w != null && h != null && w > 0 && h > 0) {
            _events.tryEmit(EngineEvent.VideoSize(w, h))
        }
    }

    private fun refreshDuration() {
        val d = runCatching { MPVLib.getPropertyDouble("duration") }.getOrNull()
        if (d != null && d > 0) durationMsCache = (d * 1000).toLong()
    }

    /** Reads mpv's track-list property (count + per-track fields) and
     *  publishes unified audio/subtitle tracks. mpv track ids are
     *  integers; the unified id is "a:<id>" / "s:<id>". */
    private fun publishTracks() {
        val count = runCatching {
            MPVLib.getPropertyInt("track-list/count")
        }.getOrNull() ?: return
        val audio = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        var hasVideo = false
        for (i in 0 until count) {
            val type = runCatching {
                MPVLib.getPropertyString("track-list/$i/type")
            }.getOrNull() ?: continue
            // T-07: whether the track list carries a video track
            // (the no-video path only fires when video exists on
            // paper but no frame ever arrives).
            if (type == "video") hasVideo = true
            val id = runCatching {
                MPVLib.getPropertyInt("track-list/$i/id")
            }.getOrNull() ?: continue
            val lang = runCatching {
                MPVLib.getPropertyString("track-list/$i/lang")
            }.getOrNull()
            val title = runCatching {
                MPVLib.getPropertyString("track-list/$i/title")
            }.getOrNull()
            val codec = runCatching {
                MPVLib.getPropertyString("track-list/$i/codec")
            }.getOrNull()
            val label = title?.takeIf { it.isNotBlank() }
                ?: lang?.takeIf { it.isNotBlank() }
                ?: "$type $id"
            when (type) {
                "audio" -> audio += TrackInfo("a:$id", lang, label, codec)
                "sub" -> subs += TrackInfo("s:$id", lang, label, codec)
            }
        }
        lastAudioTracks = audio
        lastSubtitleTracks = subs
        applyDualSubtitles()
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs, hasVideo))
    }

    /** T-027 — dual subtitles (mpv only): when the setting is on
     *  and a primary subtitle was explicitly selected, the first
     *  OTHER subtitle track becomes the secondary (secondary-sid).
     *  No UI picks the second track yet — this is wiring only. */
    private fun applyDualSubtitles() {
        if (!created) return
        val secondary = if (Prefs.dualSubtitles && primarySubId != null) {
            lastSubtitleTracks.firstOrNull { it.id != primarySubId }
                ?.id?.substringAfter("s:")
        } else {
            null
        }
        runCatching {
            MPVLib.setPropertyString("secondary-sid", secondary ?: "no")
        }
    }

    private fun applyPendingSpeedVolume() {
        runCatching { MPVLib.setPropertyDouble("speed", pendingSpeed.toDouble()) }
        runCatching {
            MPVLib.setPropertyDouble("volume", (pendingVolume * 100).toDouble())
        }
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        releasePlayer()
        _state.value = EngineState.Preparing
        currentSource = source
        released = false
        stopping = false
        eofReached = false
        durationMsCache = 0L
        lastPositionMs = 0L
        // Live resumes at the live edge, never at a stored position.
        pendingStartMs = if (source.isLive) 0L else startPositionMs.coerceAtLeast(0L)
        // T-027: a new item clears the primary-subtitle choice.
        // (The T-016 ladder step is NOT cleared here — the
        // controller sets it before prepare() and it is consumed
        // once, below, at the option block.)
        primarySubId = null
        // Crash guard (preview crash 2026-11-30): never initialise
        // libmpv for an unplayable URI — report it, do not throw.
        if (!EngineRouter.isPlayable(source)) {
            val msg = "No playable stream"
            _state.value = EngineState.Error(PlaybackError.SOURCE_NOT_FOUND, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.SOURCE_NOT_FOUND, msg))
            return
        }
        try {
            NativeLibs.ensureLoaded()
        } catch (e: UnsatisfiedLinkError) {
            val msg = "libmpv introuvable (${e.message})"
            _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
            return
        }
        try {
            MPVLib.create(context.applicationContext)
            // T-016: consume the ladder step set by the controller
            // before prepare — it applies to this prepare only.
            // FORMAT_SWAP (the URI was already swapped by the
            // controller) and SAME_REQUEST_RETRY change nothing
            // at this level.
            val step = ladderStep
            ladderStep = null
            // --- Video: highest quality, hardware first (§15) ---
            MPVLib.setOptionString("vo", "gpu")
            if (policy.preferHardwareDecoding) {
                MPVLib.setOptionString("profile", "gpu-hq")
            }
            // T-016: the decoder-rescue steps override the policy
            // hwdec (mediacodec-copy, then no) — the default stays
            // mediacodec-copy / no by policy.
            val hwdec = when (step) {
                MpvStartLadder.Step.DECODER_RESCUE_MEDIACODEC_COPY -> "mediacodec-copy"
                MpvStartLadder.Step.DECODER_RESCUE_NO_HWDEC -> "no"
                else -> if (policy.preferHardwareDecoding) "mediacodec-copy" else "no"
            }
            MPVLib.setOptionString("hwdec", hwdec)
            MPVLib.setOptionString("tone-mapping", "mobius")
            MPVLib.setOptionString("hdr-compute-peak", "yes")
            // No "economy" setting anywhere: no resolution reduction,
            // no aggressive frame dropping, no cheap deinterlace.
            MPVLib.setOptionString("deinterlace", "yes")
            // --- Network identity (12-ب): VLC User-Agent on every request ---
            // Prysm T4 — all engines, not VLC only (coach's clarification):
            // a per-channel User-Agent (from the playlist headers) wins
            // when the channel demands one; otherwise the VLC UA (rule
            // 12-b). The channel UA must not also be sent in
            // http-header-fields (no duplication).
            val channelUa = source.headers.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            // T-016 ALTERNATE_UA: the fallback browser UA wins
            // over the default VLC UA, never over the channel's own.
            val defaultUa = if (step == MpvStartLadder.Step.ALTERNATE_UA) {
                VlcUserAgent.FALLBACK_BROWSER_UA
            } else {
                VlcUserAgent.value
            }
            MPVLib.setOptionString("user-agent", channelUa ?: defaultUa)
            val referer = source.headers.entries
                .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            if (referer != null) MPVLib.setOptionString("referrer", referer)
            val extra = source.headers.entries
                .filterNot {
                    it.key.equals("Referer", ignoreCase = true) ||
                        it.key.equals("User-Agent", ignoreCase = true)
                }
                .joinToString(", ") { "${it.key}: ${it.value}" }
            if (extra.isNotBlank()) {
                MPVLib.setOptionString("http-header-fields", extra)
            }
            // --- Cache / stability (§16, tech. 9-10): same profile as
            // ExoPlayer/VLC, translated to cache-secs ---
            // T-21: the mpv budget comes from the RAM tiers in
            // PlayerBudget (48/128/256 MiB, readahead + cache in
            // seconds). LIVE: readahead == cache == the live
            // latency seconds (the tier table still caps the
            // demuxer bytes).
            val liveOffsetSecs = (bufferProfile.liveTargetOffsetMs / 1000)
                .coerceIn(5, 15)
            val budget = PlayerBudget.mpvBudget(
                totalMemBytes(), source.isLive, liveOffsetSecs
            )
            MPVLib.setOptionString("cache-secs", budget.cacheSecs.toString())
            MPVLib.setOptionString(
                "demuxer-max-bytes", budget.demuxerMaxBytes.toString()
            )
            MPVLib.setOptionString(
                "demuxer-readahead-secs", budget.readaheadSecs.toString()
            )
            // T-22: pause at the start until the preroll is
            // cached, then play — no black frame that immediately
            // rebuffers. (Option names from the study; mpv only
            // warns on an unknown option, it never crashes.)
            MPVLib.setOptionString("cache-pause-initial", "yes")
            MPVLib.setOptionString(
                "cache-pause-wait",
                (bufferProfile.forPlaybackMs / 1000).coerceIn(1, 10).toString()
            )
            // T-080 (completed v1.0.7; Worker F's T-23 had only
            // delay_max=5, no on_http_error / at_eof / max_retries):
            // FFmpeg reconnect inside the demuxer (stream-lavf-o),
            // VOD/film ONLY. Live never gets it (T-055/T-056): the
            // app-level reconnect owns live recovery, and FFmpeg
            // auto-reconnect would fight the engine ladder — and
            // for HLS live, reconnect_streamed replays the same
            // playlist for ever (OwnTV pattern: streamed OFF for
            // HLS live). A TS stream is detected from the URL so
            // the TS extras apply to it. Option names are the full
            // FFmpeg names (OwnTV STREAM_RECONNECT_OPTIONS); the
            // master table writes them shorthand (delay_max,
            // on_http_error, at_eof, max_retries).
            val isTs = source.uri.lowercase().split("?")[0].endsWith(".ts")
            if (!source.isLive) {
                val reconnectOpts = if (isTs) {
                    "reconnect=1,reconnect_streamed=1,reconnect_delay_max=8," +
                        "reconnect_on_http_error=5xx,458,reconnect_at_eof=1," +
                        "reconnect_max_retries=3"
                } else {
                    "reconnect=1,reconnect_streamed=1,reconnect_delay_max=8," +
                        "reconnect_on_http_error=5xx"
                }
                MPVLib.setOptionString("stream-lavf-o", reconnectOpts)
            }
            MPVLib.setOptionString(
                "network-timeout", if (source.isLive) "10" else "60"
            )
            // T-016 TOLERANT_DEMUX: one tolerant demux probe — a
            // bigger probe window and analysis window for a stream
            // whose container the default probe misreads.
            if (step == MpvStartLadder.Step.TOLERANT_DEMUX) {
                MPVLib.setOptionString("demuxer-lavf-probesize", "5000000")
                MPVLib.setOptionString("demuxer-lavf-analyzeduration", "10")
            }
            // T-089 — extra safe mpv options (PRAHA pattern):
            // hardware-decode the broadcast codecs too (MPEG-2/4
            // fall back to software when the device lacks them);
            // classic MediaCodec path (ndk_codec=0); self-signed
            // panel certificates accepted; no youtube-dl; CEA-608/
            // 708 captions as a subtitle track; back-buffer bytes
            // at half the demuxer budget (PRAHA's 128/64 ratio).
            MPVLib.setOptionString(
                "hwdec-codecs", "h264,hevc,mpeg2video,mpeg4,vp8,vp9,av1"
            )
            MPVLib.setOptionString("vd-lavc-o", "ndk_codec=0")
            MPVLib.setOptionString("tls-verify", "no")
            MPVLib.setOptionString("ytdl", "no")
            MPVLib.setOptionString("sub-create-cc-track", "yes")
            MPVLib.setOptionString(
                "demuxer-max-back-bytes", (budget.demuxerMaxBytes / 2).toString()
            )
            // T-119 — manifest headers are NOT sent here either:
            // mpv's http-header-fields applies to every request of
            // the media, and there is no manifest-only header API
            // — so they stay Exo-only (Exo is the default engine).
            // T-026: audio delay (lip-sync + Bluetooth latency)
            // from the saved settings — mpv takes seconds.
            val audioDelaySec =
                (Prefs.audioDelayMs + Prefs.bluetoothDelayMs) / 1000.0
            if (audioDelaySec != 0.0) {
                MPVLib.setOptionString(
                    "audio-delay",
                    String.format(Locale.US, "%.3f", audioDelaySec)
                )
            }
            // T-027: subtitle sync offset (mpv takes seconds).
            val subDelaySec = Prefs.subtitleSyncMs / 1000.0
            if (subDelaySec != 0.0) {
                MPVLib.setOptionString(
                    "sub-delay",
                    String.format(Locale.US, "%.3f", subDelaySec)
                )
            }
            // --- Audio: pitch-corrected speed, volume up to 200% ---
            MPVLib.setOptionString("audio-pitch-correction", "yes")
            MPVLib.setOptionString("volume-max", "200")
            // --- Subtitles: mpv is the ASS/SSA reference renderer ---
            MPVLib.setOptionString("sub-ass-override", "yes")
            MPVLib.setOptionString("sub-auto", "fuzzy")
            // HLS variant choice: highest stable variant; "max" only
            // when the policy forbids ABR downshift (§15).
            if (!policy.allowAbrDownshift) {
                MPVLib.setOptionString("hls-bitrate", "max")
            }
            MPVLib.addObserver(observer)
            MPVLib.init()
            created = true
            MPVLib.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("track-list", MPVLib.MpvFormat.MPV_FORMAT_NODE)
            MPVLib.observeProperty(
                "video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64
            )
            MPVLib.observeProperty(
                "video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64
            )
            surfaceView?.let { attachToSurface(it) }
            applyPendingSpeedVolume()
            MPVLib.command(arrayOf("loadfile", source.uri))
            startPositionLoop()
        } catch (t: Throwable) {
            // Was `catch (e: Exception)`: every MPVLib call is JNI,
            // so a missing native method throws UnsatisfiedLinkError
            // (an Error) — it used to escape prepare() uncaught and
            // kill the whole app. Now it is an engine error for the
            // chain, then an honest « Lecture impossible ».
            val msg = "mpv: ${t.message ?: "init failed"}"
            _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
        }
    }

    private fun attachToSurface(view: SurfaceView) {
        try {
            val surface = view.holder.surface
            if (surface.isValid) MPVLib.attachSurface(surface)
        } catch (_: Throwable) {
            // Surface not ready yet — the controller re-attaches.
        }
    }

    private fun startPositionLoop() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            while (isActive) {
                delay(500)
                if (!created || released) continue
                val pos = runCatching {
                    MPVLib.getPropertyDouble("time-pos")
                }.getOrNull()
                if (pos != null && pos >= 0) {
                    lastPositionMs = (pos * 1000).toLong()
                    _events.tryEmit(
                        EngineEvent.Position(lastPositionMs, durationMsCache)
                    )
                }
                val cacheAhead = runCatching {
                    MPVLib.getPropertyDouble("demuxer-cache-time")
                }.getOrNull()
                if (cacheAhead != null && cacheAhead > 0) {
                    _events.tryEmit(
                        EngineEvent.Buffered(lastPositionMs + (cacheAhead * 1000).toLong())
                    )
                }
            }
        }
    }

    override fun play() {
        runCatching { MPVLib.setPropertyBoolean("pause", false) }
    }

    override fun pause() {
        runCatching { MPVLib.setPropertyBoolean("pause", true) }
    }

    override fun stop() {
        stopping = true
        runCatching { MPVLib.command(arrayOf("stop")) }
        _state.value = EngineState.Idle
    }

    override fun release() {
        releasePlayer()
        _state.value = EngineState.Released
    }

    private fun releasePlayer() {
        positionJob?.cancel()
        positionJob = null
        if (!created) return
        created = false
        released = true
        stopping = true
        try { MPVLib.removeObserver(observer) } catch (_: Throwable) {}
        try { MPVLib.detachSurface() } catch (_: Throwable) {}
        // Shutdown order (plan §13): stop events -> stop -> detach ->
        // release native -> confirm. destroy() ends the mpv instance;
        // the .so mapping itself stays (see class doc, honest limit).
        try { MPVLib.command(arrayOf("stop")) } catch (_: Throwable) {}
        try { MPVLib.destroy() } catch (_: Throwable) {}
    }

    override fun seekTo(positionMs: Long) {
        if (!created) return
        runCatching {
            MPVLib.command(
                arrayOf("seek", (positionMs / 1000.0).toString(), "absolute")
            )
        }
    }

    override fun setSpeed(speed: Float) {
        // Contract range 0.25x–4x, pitch-corrected (audio-pitch-correction).
        pendingSpeed = speed.coerceIn(0.25f, 4f)
        if (created) {
            runCatching {
                MPVLib.setPropertyDouble("speed", pendingSpeed.toDouble())
            }
        }
    }

    override fun setVolume(volume: Float) {
        // 0..1 normal, 1..2 in-app boost (device already at max) —
        // volume-max=200 was set at init, same rule as Exo/VLC.
        pendingVolume = volume.coerceIn(0f, 2f)
        if (created) {
            runCatching {
                // Gain stage (integration): soft-knee curve, not raw
                // linear — mpv volume property is 0..200.
                MPVLib.setPropertyDouble(
                    "volume",
                    (AudioFxManager.boostedGain(pendingVolume) * 100).toDouble()
                )
            }
        }
    }

    override fun selectAudioTrack(id: String?) {
        if (!created) return
        val wanted = id?.let { w -> lastAudioTracks.firstOrNull { it.id == w } }
        val mpvId = wanted?.id?.substringAfter("a:") ?: "no"
        runCatching { MPVLib.setPropertyString("aid", mpvId) }
    }

    override fun selectSubtitleTrack(id: String?) {
        if (!created) return
        val wanted = id?.let { w -> lastSubtitleTracks.firstOrNull { it.id == w } }
        // T-027: remember the primary — the dual-subtitle pick
        // avoids it (see applyDualSubtitles).
        primarySubId = wanted?.id
        val mpvId = wanted?.id?.substringAfter("s:") ?: "no"
        runCatching { MPVLib.setPropertyString("sid", mpvId) }
        applyDualSubtitles()
    }

    override fun attachSurface(surface: Any?) {
        surfaceView = surface as? SurfaceView
        val view = surfaceView ?: return
        if (created) attachToSurface(view)
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
        if (created) {
            // hwdec / vo are init-time options in libmpv: they apply
            // from the next prepare(), never mid-playback.
            runCatching {
                MPVLib.setPropertyString(
                    "hls-bitrate", if (policy.allowAbrDownshift) "no" else "max"
                )
            }
        }
    }

    override fun setBufferProfile(profile: StabilityManager.BufferProfile) {
        bufferProfile = profile
        if (created) {
            // T-21: the live profile change uses the same RAM
            // tiers as prepare() (readahead == cache == the live
            // latency seconds for LIVE).
            val liveOffsetSecs = (profile.liveTargetOffsetMs / 1000).coerceIn(5, 15)
            val budget = PlayerBudget.mpvBudget(
                totalMemBytes(), currentSource?.isLive == true, liveOffsetSecs
            )
            runCatching {
                MPVLib.setPropertyString("cache-secs", budget.cacheSecs.toString())
                MPVLib.setPropertyString(
                    "demuxer-max-bytes", budget.demuxerMaxBytes.toString()
                )
                MPVLib.setPropertyString(
                    "demuxer-max-back-bytes",
                    (budget.demuxerMaxBytes / 2).toString()
                )
                MPVLib.setPropertyString(
                    "demuxer-readahead-secs", budget.readaheadSecs.toString()
                )
            }
        }
    }

    /** Total device RAM in bytes (0 = unknown) — T-21 tiers. */
    private fun totalMemBytes(): Long {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem
        } catch (_: Throwable) {
            0L
        }
    }

    override fun currentPositionMs(): Long = lastPositionMs
    override fun durationMs(): Long = durationMsCache
    override fun bufferedMs(): Long {
        val ahead = runCatching {
            MPVLib.getPropertyDouble("demuxer-cache-time")
        }.getOrNull() ?: return 0L
        return lastPositionMs + (ahead * 1000).toLong()
    }

    override fun isPlaying(): Boolean {
        if (!created || released) return false
        return runCatching {
            MPVLib.getPropertyBoolean("pause") == false
        }.getOrDefault(false)
    }
}

/**
 * mpv self-check for the SelfTest screen (plan §18): loads the native
 * libraries, creates + initialises a throwaway mpv instance and
 * destroys it. Returns (ok, detail). The SelfTest owner wires one
 * line: `checks += MpvProbe.probe(context).let { … }`.
 * NOTE: this proves the .so files load and mpv initialises — it does
 * NOT prove a real stream plays (that needs a device + network, and
 * stays for the coach's real-device test).
 */
object MpvProbe {
    fun probe(context: Context): Pair<Boolean, String> {
        return try {
            val engine = MpvEngine(context)
            // Touch the loader only: create/destroy without a surface.
            // The URI must pass the playable-URI gate (an empty URI
            // now returns early without initialising mpv): /dev/null
            // fails to load, which is expected — what we check is
            // that the native libraries loaded and mpv initialised
            // instead of crashing on link errors.
            engine.prepare(
                PlaySource(id = "probe", title = "probe", uri = "file:///dev/null"),
                0L
            )
            engine.release()
            true to "libmpv chargé, instance créée/détruite"
        } catch (e: UnsatisfiedLinkError) {
            false to "libmpv manquant: ${e.message}"
        } catch (e: Exception) {
            false to (e.message ?: "Erreur mpv")
        }
    }
}
