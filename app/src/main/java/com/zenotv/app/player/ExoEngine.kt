package com.zenotv.app.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.zenotv.app.feature.AudioFxManager
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * ExoPlayer engine (plan §2a, §5, §15, §16).
 * Default engine: standard MP4/WebM, HLS (m3u8) / DASH, Widevine DRM,
 * hardware decoding first, LL-HLS/LL-DASH native.
 *
 * Stability hooks (plan §16 / §22): EWMA bandwidth meter, adaptive track
 * selection with highest-stable-quality policy, per-network LoadControl
 * profiles, live target offset 5-15 s, catch-up speed 1.02-1.04x,
 * disk cache for timeshift (SimpleCache, LRU).
 */
class ExoEngine(private val context: Context) : IPlayerEngine {

    override val id = EngineId.EXO
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
        .setResetOnNetworkTypeChange(true)
        .build()
    private val trackSelector = DefaultTrackSelector(
        context,
        AdaptiveTrackSelection.Factory()
    )
    private var player: ExoPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var policy = QualityPolicy()
    /** Buffer profile from the shared layer (§16, tech. 9-10): the
     *  same profile VLC/mpv translate to caching values. Updated by
     *  the controller at every startEngine(). */
    private var bufferProfile = StabilityManager.PROFILES.getValue(
        StabilityManager.NetworkClass.FAST
    )
    // The position loop's Job (v1.0.4): the old flag was never reset
    // and the loop's scope was never cancelled, so the loop ran
    // forever — even after release().
    private var positionJob: Job? = null
    /** The equalizer/night-mode manager (§29): one instance per
     *  engine, attached to the player's audio session once the
     *  player exists. Defaults are disabled + flat bands, so
     *  attaching changes nothing audible until a UI exists (v1.0.4). */
    private val audioFx = AudioFxManager()
    private var pendingSubtitleUri: String? = null
    /** Values set before prepare() (the controller sets speed/volume
     *  before the player exists) — applied once the player is built. */
    private var pendingSpeed = 1f
    private var pendingVolume = 1f
    /** The source being played (T2: the HLS retry re-prepares it). */
    private var currentSource: PlaySource? = null
    /** T2 (Prysm): true while the forced-HLS retry is in flight —
     *  set on the retry, cleared on STATE_READY, on the next
     *  error, or on a new item (see [prepare]). One retry only. */
    private var pendingHlsFallback = false

    // Disk cache for timeshift / re-watch (technique 16). Capped at
    // 512 MiB with a real LRU evictor (v1.0.4): the old NoOp evictor
    // grew without bound despite the comment claiming LRU. The plan
    // states no size cap; 512 MiB is the documented choice.
    private val cache: SimpleCache by lazy {
        val dir = File(context.cacheDir, "exo_cache")
        SimpleCache(
            dir, LeastRecentlyUsedCacheEvictor(512L * 1024 * 1024),
            androidx.media3.database.StandaloneDatabaseProvider(context)
        )
    }

    private fun loadControl(): LoadControl {
        // Buffer profiles per network (techniques 9-10): the SAME
        // values VLC (--network-caching) and mpv (--cache-secs)
        // translate from the shared StabilityManager profile.
        // No bandwidth cap: full bandwidth, no artificial limit.
        val p = bufferProfile
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs */ p.minBufferMs,
                /* maxBufferMs */ p.maxBufferMs,
                /* bufferForPlaybackMs */ p.forPlaybackMs,
                /* bufferForPlaybackAfterRebufferMs */ p.forPlaybackAfterRebufferMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(C.LENGTH_UNSET)
            .build()
    }

    private fun buildPlayer(headers: Map<String, String>): ExoPlayer {
        // HTTP through OkHttp (plan 12-ج + 12-ب): the selected DNS
        // (DNS-over-HTTPS to Cloudflare/Google — NEVER the network
        // DNS) + the VLC User-Agent on every request. The per-source
        // headers (Referer/Authorization…) ride as default request
        // properties, as before.
        val okHttpClient = OkHttpClient.Builder()
            .dns(DnsConfig.currentDns)
            // T3 / Prysm §4.2: a per-channel User-Agent (from the
            // playlist headers) wins when the channel demands
            // one; otherwise the VLC UA (rule 12-b). `.header()`
            // replaces, never duplicates — the old interceptor
            // stamped the VLC UA unconditionally and would have
            // silently dropped a channel's own UA.
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", headers["User-Agent"] ?: VlcUserAgent.value)
                    .build()
                chain.proceed(req)
            }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(VlcUserAgent.value)
            .setDefaultRequestProperties(headers)
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        val cacheSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(dataSourceFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val mediaSourceFactory = DefaultMediaSourceFactory(cacheSourceFactory)
        // Gain stage (plan §29, P0): volume boost to 200%. ExoPlayer's
        // own volume is clamped to 1.0, so the extra gain is applied by
        // an audio processor in the renderers factory — the same
        // approach as Zeno Play v1.0.14. The factory is built by ONE
        // shared helper so every rebuild path keeps the gain stage.
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink? {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf<AudioProcessor>(gainProcessor))
                    .build()
            }
        }
        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl())
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
                addListener(exoListener)
            }
    }

    /** 16-bit PCM gain processor: multiplies samples, clamps to int16. */
    private class GainAudioProcessor : BaseAudioProcessor() {
        @Volatile
        var gain: Float = 1f

        override fun onConfigure(
            inputAudioFormat: AudioProcessor.AudioFormat
        ): AudioProcessor.AudioFormat {
            return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
                inputAudioFormat
            } else {
                AudioProcessor.AudioFormat.NOT_SET
            }
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val g = gain
            if (g == 1f || inputBuffer.remaining() < 2) {
                val out = replaceOutputBuffer(inputBuffer.remaining())
                out.put(inputBuffer)
                out.flip()
                return
            }
            val out = replaceOutputBuffer(inputBuffer.remaining())
            while (inputBuffer.remaining() >= 2) {
                val sample = inputBuffer.short
                val amplified = (sample * g).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out.putShort(amplified.toShort())
            }
            out.flip()
        }
    }

    private val gainProcessor = GainAudioProcessor()

    private val exoListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val s = when (state) {
                Player.STATE_IDLE -> EngineState.Idle
                Player.STATE_BUFFERING -> EngineState.Buffering
                Player.STATE_READY -> if (player?.isPlaying == true) EngineState.Playing else EngineState.Paused
                Player.STATE_ENDED -> EngineState.Ended
                else -> return
            }
            _state.value = s
            if (state == Player.STATE_READY) {
                // T2: a successful start re-arms the one-shot
                // HLS retry for the next failure (Prysm :942).
                pendingHlsFallback = false
                publishTracks()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = if (isPlaying) EngineState.Playing else {
                if (player?.playbackState == Player.STATE_ENDED) EngineState.Ended
                else EngineState.Paused
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // T2 — HLS retry (Prysm `onPlayerError`, MIT): an
            // IO_UNSPECIFIED failure on an unrecognised IPTV-like
            // URL is Media3 reading HLS as progressive — retry
            // ONCE with the HLS MIME forced, before any error
            // reaches the coordinator (no engine switch, no
            // « Lecture impossible » for a stream that just
            // needs its type declared). A second failure falls
            // through to the normal error path — never a loop.
            val src = currentSource
            if (!pendingHlsFallback && src != null &&
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED &&
                getStreamMimeType(src.uri) == null && looksLikeIptv(src.uri)
            ) {
                Log.w(
                    "ExoEngine",
                    "Unrecognized IPTV stream format — retrying with HLS fallback"
                )
                pendingHlsFallback = true
                _state.value = EngineState.Preparing
                try {
                    releasePlayer()
                    prepareInternal(src, 0L)
                } catch (t: Throwable) {
                    pendingHlsFallback = false
                    releasePlayer()
                    val msg = t.message ?: "ExoPlayer failed to start"
                    _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
                    _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
                }
                return
            }
            pendingHlsFallback = false
            val cls = classify(error)
            _state.value = EngineState.Error(cls, error.message ?: "ExoPlayer error")
            _events.tryEmit(EngineEvent.Error(cls, error.message ?: "ExoPlayer error"))
        }

        override fun onTracksChanged(tracks: Tracks) = publishTracks()

        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
            _events.tryEmit(EngineEvent.VideoSize(size.width, size.height))
        }
    }

    private fun classify(e: PlaybackException): PlaybackError {
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                PlaybackError.NETWORK
            // Behind the live window: the stream moved on while the
            // player was behind (plan §7 tech 41/70) — a NETWORK
            // retry, which the controller restarts AT THE LIVE EDGE
            // (v1.0.4: it used to fall to UNKNOWN and switch engines).
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ->
                PlaybackError.NETWORK
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
                // A 401/403/404 is a dead source, not a network blip
                // (plan §7 tech 36): escalate immediately, no silent
                // retries and no engine switch — both are doomed.
                // Any other status (5xx, …) is a network problem.
                val code = (e.cause as? HttpDataSource.InvalidResponseCodeException)
                    ?.responseCode
                if (code == 401 || code == 403 || code == 404) {
                    PlaybackError.SOURCE_NOT_FOUND
                } else {
                    PlaybackError.NETWORK
                }
            }
            // A missing file is a dead source, not a network blip.
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                PlaybackError.SOURCE_NOT_FOUND
            // A permission failure has no fitting kind: UNKNOWN —
            // the coordinator switches once, then gives an honest
            // message (v1.0.4: it used to say CORRUPT_FILE).
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
                PlaybackError.UNKNOWN
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> PlaybackError.CORRUPT_FILE
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> PlaybackError.UNSUPPORTED_CODEC
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
            PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
            PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR -> PlaybackError.DRM
            else -> if (e.cause is OutOfMemoryError) PlaybackError.ENGINE_CRASH
            else PlaybackError.UNKNOWN
        }
    }

    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()

    private fun publishTracks() {
        val p = player ?: return
        val audio = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        for (group in p.currentTracks.groups) {
            if (!group.isSelected && group.type != C.TRACK_TYPE_AUDIO &&
                group.type != C.TRACK_TYPE_TEXT
            ) continue
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                val info = TrackInfo(
                    id = "${group.type}:$i",
                    language = f.language,
                    label = f.label ?: f.language ?: "Track ${i + 1}",
                    format = f.sampleMimeType
                )
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> audio += info
                    C.TRACK_TYPE_TEXT -> subs += info
                }
            }
        }
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs))
        lastAudioTracks = audio
        lastSubtitleTracks = subs
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        // T2: a new item gets a fresh HLS-fallback budget. The
        // retry re-enters through prepareInternal(), never here,
        // so it cannot re-arm itself.
        if (currentSource?.id != source.id) pendingHlsFallback = false
        currentSource = source
        releasePlayer()
        _state.value = EngineState.Preparing
        // Crash guard (preview crash 2026-11-30): never build a
        // player for an unplayable URI — report it, do not throw.
        if (!EngineRouter.isPlayable(source)) {
            val msg = "No playable stream"
            _state.value = EngineState.Error(PlaybackError.SOURCE_NOT_FOUND, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.SOURCE_NOT_FOUND, msg))
            return
        }
        try {
            prepareInternal(source, startPositionMs)
        } catch (t: Throwable) {
            // A throwing player build (bad URI, broken OkHttp/DNS
            // stack, …) must surface as an engine error for the
            // fallback chain — never as an uncaught crash.
            releasePlayer()
            val msg = t.message ?: "ExoPlayer failed to start"
            _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
        }
    }

    /**
     * T1 — stream MIME detection, copied from Prysm
     * `ExoPlayerController.getStreamMimeType()` (dereferencex,
     * MIT License — Copyright (c) dereferencex). The extension
     * is read from the path BEFORE `?`, then content heuristics
     * (`/live/`, `/stream/`, `/channel/`, `/hls/`, `/dash/`,
     * `m3u8` anywhere) declare HLS. Unknown URLs return null —
     * the type is never forced.
     */
    private fun getStreamMimeType(url: String, forceHls: Boolean = false): String? {
        if (forceHls) return "application/x-mpegURL"
        val lower = url.lowercase().split("?")[0]
        return when {
            lower.endsWith(".m3u8") || lower.endsWith(".m3u") -> "application/x-mpegURL"
            lower.endsWith(".ts") -> "video/mp2t"
            lower.endsWith(".mpd") -> "application/dash+xml"
            lower.endsWith(".ism/") || lower.endsWith(".ismc") ||
                lower.contains(".ism/manifest") -> "application/vnd.ms-sstr+xml"
            lower.endsWith(".mp4") || lower.endsWith(".m4s") -> "video/mp4"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".mkv") || lower.endsWith(".webm") -> "video/x-matroska"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".mpg") || lower.endsWith(".mpeg") || lower.endsWith(".mpe") -> "video/mpeg"
            lower.endsWith(".3gp") -> "video/3gpp"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") || lower.endsWith(".oga") -> "audio/ogg"
            lower.endsWith(".ac3") || lower.endsWith(".ec3") -> "audio/eac3"
            lower.endsWith(".f4v") -> "video/x-flv"
            lower.contains("/stream/") && lower.contains("channel") -> "video/mp2t"
            lower.contains("/play/") && lower.contains("stream") -> "video/mp2t"
            lower.contains("/live/") ||
                lower.contains("/stream/") ||
                lower.contains("/channel/") ||
                lower.contains("/hls/") ||
                lower.contains("/dash/") ||
                lower.contains("m3u8") -> "application/x-mpegURL"
            else -> null
        }
    }

    /** T2 — IPTV-looking URL (Prysm `onPlayerError`): the HLS
     *  retry only fires for these. */
    private fun looksLikeIptv(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("/live/") || lower.contains("/stream/") ||
            lower.contains("/channel/") || lower.contains("/hls/") ||
            lower.contains("m3u8")
    }

    private fun prepareInternal(source: PlaySource, startPositionMs: Long) {
        pendingSubtitleUri = source.subtitleUri
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(source.uri))
            .setMediaId(source.id)
        if (source.isLive) {
            // Stability before latency (technique 21) + catch-up 1.02-1.04x.
            // Target offset comes from the shared buffer profile
            // (5-15 s, plan §5): same value VLC/mpv translate.
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(bufferProfile.liveTargetOffsetMs.toLong())
                    .setMinPlaybackSpeed(1.02f)
                    .setMaxPlaybackSpeed(1.04f)
                    .build()
            )
        }
        // T1 — stream MIME (Prysm `getStreamMimeType`, MIT):
        // extension from the path before `?` + content
        // heuristics (`/live/`, `/stream/`, `/channel/`, `/hls/`,
        // `/dash/`, `m3u8` anywhere). v1.0.3 only checked
        // `contains("m3u8")`, so an extensionless HLS stream such
        // as `get.php?...` with no marker failed as progressive.
        // Unknown URLs get no MIME (never forced) — the T2 retry
        // covers those.
        getStreamMimeType(source.uri, forceHls = pendingHlsFallback)?.let {
            builder.setMimeType(it)
        }
        // External subtitles (SRT/ASS/VTT beside the video or chosen by user).
        source.subtitleUri?.let { subUri ->
            val mime = when {
                subUri.endsWith(".ass", true) || subUri.endsWith(".ssa", true) ->
                    androidx.media3.common.MimeTypes.TEXT_SSA
                subUri.endsWith(".vtt", true) -> androidx.media3.common.MimeTypes.TEXT_VTT
                else -> androidx.media3.common.MimeTypes.APPLICATION_SUBRIP
            }
            val sub = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUri))
                .setMimeType(mime)
                .setLanguage("und")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(sub))
        }
        // Widevine DRM (licensed content only — never Netflix).
        // T7 (Prysm §8): HLS AES-128 (`#EXT-X-KEY:METHOD=AES-128`)
        // is NOT DRM — ExoPlayer decrypts it directly with no
        // DrmConfiguration, and no code here scans `#EXT-X-KEY`
        // at all (verified: no such scan exists in the app).
        // Only SAMPLE-AES / SAMPLE-AES-CTR would be DRM, and
        // only a license URL in the source configures it.
        source.drmLicenseUrl?.let { licenseUrl ->
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(licenseUrl)
                    .build()
            )
        }
        val p = buildPlayer(source.headers)
        player = p
        surfaceView?.let { p.setVideoSurfaceView(it) }
        // Attach the equalizer to this player's audio session (§29).
        // Defaults: disabled + flat bands — no audible change.
        try { audioFx.attach(p.audioSessionId) } catch (_: Throwable) {}
        p.setMediaItem(builder.build(), startPositionMs)
        p.prepare()
        p.playWhenReady = true
        // Apply the pending speed/volume (set before prepare).
        p.setPlaybackSpeed(pendingSpeed)
        p.volume = pendingVolume.coerceIn(0f, 1f)
        // Gain stage (integration): the 100..200% boost uses the
        // soft-knee curve, not the raw linear fraction.
        gainProcessor.gain =
            if (pendingVolume > 1f) AudioFxManager.boostedGain(pendingVolume) else 1f
        applyQualityPolicy()
        startPositionLoop()
    }

    private fun applyQualityPolicy() {
        val maxBr = if (policy.maxBitrate >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE
            else policy.maxBitrate.toInt()
        val params = trackSelector.buildUponParameters()
            .setMaxVideoSize(policy.maxWidth, policy.maxHeight)
            .setMaxVideoBitrate(maxBr)
            .setForceHighestSupportedBitrate(!policy.allowAbrDownshift)
            .build()
        trackSelector.parameters = params
    }

    private fun startPositionLoop() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            var lastPos = -1L
            while (isActive) {
                delay(500)
                val p = player ?: continue
                val pos = p.currentPosition
                if (pos != lastPos) {
                    lastPos = pos
                    _events.tryEmit(
                        EngineEvent.Position(pos, if (p.duration > 0) p.duration else 0L)
                    )
                    _events.tryEmit(EngineEvent.Buffered(p.bufferedPosition))
                }
            }
        }
    }

    override fun play() {
        player?.playWhenReady = true
        player?.play()
    }

    override fun pause() {
        player?.pause()
    }

    override fun stop() {
        player?.stop()
    }

    override fun release() {
        releasePlayer()
        _state.value = EngineState.Released
    }

    private fun releasePlayer() {
        positionJob?.cancel()
        positionJob = null
        try { player?.removeListener(exoListener) } catch (_: Throwable) {}
        try { player?.release() } catch (_: Throwable) {}
        player = null
    }

    override fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs)
    }

    override fun setSpeed(speed: Float) {
        // Media3 preserves pitch by default (Sonic) — speed without chipmunks.
        // Contract range 0.25x–4x.
        pendingSpeed = speed.coerceIn(0.25f, 4f)
        player?.setPlaybackSpeed(pendingSpeed)
    }

    override fun setVolume(volume: Float) {
        // 0..1: normal player volume. 1..2: device is already at max,
        // the extra gain comes from the audio processor (up to +100%).
        pendingVolume = volume
        player?.volume = volume.coerceIn(0f, 1f)
        // Gain stage (integration): the 100..200% boost uses the
        // soft-knee curve, not the raw linear fraction.
        gainProcessor.gain =
            if (volume > 1f) AudioFxManager.boostedGain(volume) else 1f
    }

    fun audioSessionId(): Int = player?.audioSessionId ?: 0

    override fun selectAudioTrack(id: String?) {
        val p = player ?: return
        // Keep the play state (v1.0.4): changing the audio track
        // used to force playWhenReady = true, resuming a paused video.
        val wasPlaying = p.playWhenReady
        val params = trackSelector.buildUponParameters()
        // Match by language (contract §14), looked up from the published list.
        val lang = id?.let { wanted -> lastAudioTracks.firstOrNull { it.id == wanted }?.language }
        params.setPreferredAudioLanguage(lang)
        trackSelector.parameters = params.build()
        p.playWhenReady = wasPlaying
    }

    override fun selectSubtitleTrack(id: String?) {
        val p = player ?: return
        val params = trackSelector.buildUponParameters()
        val lang = id?.let { wanted -> lastSubtitleTracks.firstOrNull { it.id == wanted }?.language }
        if (lang == null) {
            params.setPreferredTextLanguage(null)
            params.setSelectUndeterminedTextLanguage(false)
        } else {
            params.setPreferredTextLanguage(lang)
            params.setSelectUndeterminedTextLanguage(true)
        }
        trackSelector.parameters = params.build()
    }

    override fun attachSurface(surface: Any?) {
        surfaceView = surface as? SurfaceView
        try { player?.setVideoSurfaceView(surfaceView) } catch (_: Throwable) { }
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
        applyQualityPolicy()
    }

    override fun setBufferProfile(profile: StabilityManager.BufferProfile) {
        bufferProfile = profile
        // Applies from the next buildPlayer() (next prepare). A live
        // re-prepare already rebuilds the player, so a network-class
        // change is picked up on the next recovery automatically.
    }

    override fun currentPositionMs(): Long = player?.currentPosition ?: 0L
    override fun durationMs(): Long = player?.duration?.takeIf { it > 0 } ?: 0L
    override fun bufferedMs(): Long = player?.bufferedPosition ?: 0L
    override fun isPlaying(): Boolean = player?.isPlaying == true
}
