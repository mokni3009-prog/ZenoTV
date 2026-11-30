package com.zenotv.app.player

import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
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
import androidx.media3.exoplayer.rtsp.RtspMediaSource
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
import kotlinx.coroutines.withContext
import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.data.ContentSniffer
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
    /** T-05: decoder rebuild attempts of the current item (0.5 /
     *  1.5 / 3 s, max 3) — reset on READY and on a new item. */
    private var decoderRebuildAttempts = 0
    /** T-08: true once the manifest loaded (first READY) — a
     *  401/403 after that is a refused segment, not a dead list. */
    private var manifestLoaded = false
    /** T-09: rebuffer stamps of the current 6 s window + the
     *  position where the window started. */
    private val rebufferStamps = ArrayDeque<Long>()
    private var flapWindowStartPos = 0L
    private var flapReported = false
    private var firstReadySeen = false
    /** T-10/T-11: the preroll / HLS-align guard job. */
    private var prerollJob: Job? = null
    private var prerollReported = false
    /** T-13/T-25: bytes pulled since prepare + the throughput
     *  tracker fed from the 500 ms position loop. */
    private var bytesPulledTotal = 0L
    private var prepareStartedAtMs = 0L
    private val throughputTracker = ThroughputTracker()
    private var lastThroughputSaveMs = 0L
    /** T-057: set by the coordinator (via [setDecoderFallbackForNextBuild])
     *  — the NEXT player build enables the decoder fallback; consumed
     *  once in [buildPlayer]. Never the default build. */
    private var decoderFallbackForNextBuild = false
    /** T-088: the alternate (browser) UA is used for the next build
     *  only, after a 401/403 on the manifest — one retry, same engine. */
    private var browserUaForNextBuild = false
    /** T-088: true once the one UA retry has been spent for this item. */
    private var uaRetryUsed = false
    /** T-034: true when the T2 HLS retry fired for this item (a
     *  lesson the controller records against the channel). */
    private var hlsFallbackUsedFlag = false
    /** T-036/T-061: MIME discovered by the content sniff (null when
     *  the link was clear or the sniff was inconclusive). */
    private var sniffedMime: String? = null
    /** T-036: generation guard for the async sniff — a zap that
     *  starts a new prepare() invalidates an in-flight sniff. */
    private var prepareGen = 0
    /** T-092: decoder-cap probe, cached for the engine's lifetime. */
    private var decoderCapsCache: Pair<Int, Int>? = null
    /** T-036/T-061: the content sniffer (2.5 s connect / 6 s total). */
    private val sniffer = ContentSniffer()
    /** T-093/T-060: the data-source factory of the last [buildPlayer]
     *  — the HLS/RTSP factories in [prepareInternal] build on it. */
    private var lastDataSourceFactory: DataSource.Factory? = null

    // T-057 — the coordinator's decoder-fallback retry: the next
    // build (and only the next) enables Media3's decoder fallback.
    override fun setDecoderFallbackForNextBuild(enabled: Boolean) {
        decoderFallbackForNextBuild = enabled
    }

    // T-034 — the T2 HLS retry fired for this item.
    override val hlsFallbackUsed: Boolean
        get() = hlsFallbackUsedFlag

    // T-126 — the current video frame rate, or -1 when unknown.
    override fun videoFrameRate(): Float =
        player?.videoFormat?.frameRate ?: -1f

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
        // T-21: the target buffer is capped at heap/4 (a 120 s
        // buffer must never reserve a quarter of the heap and
        // more), and a film (non-live) resumes 3 s after an
        // underrun instead of the profile's value.
        val p = bufferProfile
        // T-046: byte cap = min(max(planned, 12% heap), 64 MB) —
        // the planned bytes come from the T-21 tier (heap/4,
        // 16..256 MiB); the 12% floor keeps tiny heaps playable and
        // the 64 MB ceiling fixes the 4K/40 Mbps trap (a huge buffer
        // at a high bitrate used to eat the heap). Both values are 0
        // (unknown heap) only when the ActivityManager lookup failed
        // — then the cap stays unset.
        val memoryClassMb = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            am.memoryClass
        } catch (_: Throwable) {
            0
        }
        val heapBytes = memoryClassMb.toLong() * 1024L * 1024L
        val targetBytes = if (memoryClassMb > 0) {
            PlayerBudget.exoTargetBufferBytes(memoryClassMb)
        } else {
            0L
        }
        val cappedTargetBytes = if (targetBytes > 0 && heapBytes > 0) {
            minOf(
                maxOf(targetBytes, heapBytes * 12 / 100),
                64L * 1024L * 1024L
            )
        } else {
            targetBytes
        }
        val afterRebuffer = if (currentSource?.isLive == false) {
            PlayerBudget.FILM_RESUME_AFTER_REBUFFER_MS
        } else {
            p.forPlaybackAfterRebufferMs
        }
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs */ p.minBufferMs,
                /* maxBufferMs */ p.maxBufferMs,
                /* bufferForPlaybackMs */ p.forPlaybackMs,
                /* bufferForPlaybackAfterRebufferMs */ afterRebuffer
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(
                if (cappedTargetBytes > 0) cappedTargetBytes.toInt() else C.LENGTH_UNSET
            )
            // T-059: 60 s back-buffer — the timeshift window (seek
            // back within the last minute without re-fetching).
            .setBackBuffer(60_000, false)
            .build()
    }

    private fun buildPlayer(
        headers: Map<String, String>,
        isLive: Boolean = false,
        manifestHeaders: Map<String, String> = emptyMap()
    ): ExoPlayer {
        // HTTP through OkHttp (plan 12-ج + 12-ب): the selected DNS
        // (DNS-over-HTTPS to Cloudflare/Google — NEVER the network
        // DNS) + the VLC User-Agent on every request. The per-source
        // headers (Referer/Authorization…) ride as default request
        // properties, as before.
        // T-088: the effective UA — a per-channel UA wins, then
        // the one-shot browser UA (401/403 retry), then the
        // default VLC UA (rule 12-b). Consumed once, here.
        val effectiveUa = headers["User-Agent"]
            ?: if (browserUaForNextBuild) VlcUserAgent.FALLBACK_BROWSER_UA
            else VlcUserAgent.value
        browserUaForNextBuild = false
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
                    .header("User-Agent", effectiveUa)
                    .build()
                chain.proceed(req)
            }
            .connectTimeout(if (isLive) 5 else 8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(effectiveUa)
            .setDefaultRequestProperties(headers)
        // T-01: a 4 s deadline on every headers hop (manifest,
        // segment) — the body reads after open() keep the long
        // read timeout (T-20), so a slow TS body that stalls and
        // resumes is not cut.
        val deadlineFactory = ResponseDeadlineDataSource.Factory(httpFactory)
        // T-13/T-25: count the bytes pulled since prepare (the
        // slow-connection diagnosis + the throughput tracker).
        // T-119: manifest headers wrap the counting source — they
        // only attach to manifest requests (.m3u8/.mpd); segments
        // pass through with the per-item headers only.
        val countingFactory = DataSource.Factory {
            var ds: DataSource = deadlineFactory.createDataSource()
            if (manifestHeaders.isNotEmpty()) {
                ds = ManifestHeadersDataSource(ds, manifestHeaders)
            }
            // TransferListener has four abstract methods in
            // Media3 1.11 (no defaults) — only the byte counter
            // does anything; the other three are empty.
            ds.addTransferListener(object : TransferListener {
                override fun onTransferInitializing(
                    source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
                ) {
                }

                override fun onTransferStart(
                    source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
                ) {
                }

                override fun onBytesTransferred(
                    source: DataSource, dataSpec: DataSpec,
                    isNetwork: Boolean, bytesTransferred: Int
                ) {
                    if (isNetwork) bytesPulledTotal += bytesTransferred
                }

                override fun onTransferEnd(
                    source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
                ) {
                }
            })
            ds
        }
        val dataSourceFactory = DefaultDataSource.Factory(context, countingFactory)
        val cacheSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(dataSourceFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // T-093/T-060: the HLS/RTSP factories in prepareInternal
        // build their media sources on this same cached factory.
        lastDataSourceFactory = cacheSourceFactory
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
        // T-057: the coordinator's decoder-fallback retry — the
        // next build (and only the next) enables Media3's decoder
        // fallback (software decode when the hardware decoder
        // refuses). Consumed here, never the default build.
        if (decoderFallbackForNextBuild) {
            renderersFactory.setEnableDecoderFallback(true)
            decoderFallbackForNextBuild = false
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

    /**
     * T-119 — manifest headers apply to manifest requests ONLY
     * (.m3u8/.mpd). Segment requests pass through with the
     * per-item headers only. Everything else (including the
     * TransferListener) delegates to the upstream source.
     */
    private class ManifestHeadersDataSource(
        private val upstream: DataSource,
        private val manifestHeaders: Map<String, String>
    ) : DataSource by upstream {
        override fun open(dataSpec: DataSpec): Long {
            val path = dataSpec.uri.toString().lowercase().substringBefore('?')
            val isManifest = path.endsWith(".m3u8") || path.endsWith(".mpd")
            val spec = if (isManifest) {
                dataSpec.withRequestHeaders(manifestHeaders)
            } else {
                dataSpec
            }
            return upstream.open(spec)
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
                // T-05/T-08/T-09: a READY resets the decoder
                // ladder, arms the manifest flag and cancels the
                // preroll guard (the preroll arrived).
                decoderRebuildAttempts = 0
                manifestLoaded = true
                firstReadySeen = true
                prerollJob?.cancel()
                prerollJob = null
                publishTracks()
            }
            // T-09: rebuffer flapping — count BUFFERING entries
            // after the first READY; 12 in 6 s with < 3 s of
            // position progress = a flap, reported once per item.
            if (state == Player.STATE_BUFFERING && firstReadySeen && !flapReported) {
                val now = SystemClock.elapsedRealtime()
                val pos = player?.currentPosition ?: 0L
                if (rebufferStamps.isEmpty()) flapWindowStartPos = pos
                rebufferStamps.addLast(now)
                while (rebufferStamps.isNotEmpty() &&
                    now - rebufferStamps.first() > 6_000
                ) rebufferStamps.removeFirst()
                if (rebufferStamps.size >= 12 &&
                    pos - flapWindowStartPos < 3_000
                ) {
                    flapReported = true
                    _events.tryEmit(EngineEvent.FlapDetected)
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = if (isPlaying) EngineState.Playing else {
                if (player?.playbackState == Player.STATE_ENDED) EngineState.Ended
                else EngineState.Paused
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // T-01/T-29: a deadline miss is reported to the
            // coordinator FIRST (two in a row -> rejoin via the
            // panel); the error below still decides on its own.
            if (ResponseDeadlineDataSource.isDeadlineMiss(error.cause)) {
                _events.tryEmit(EngineEvent.DeadlineMiss)
            }
            val src = currentSource
            // T-05 — decoder rebuild ladder (below the
            // coordinator: a decoder that fails to initialise is
            // rebuilt in place, 0.5 s / 1.5 s / 3 s, 3 times,
            // before the error ever reaches the coordinator).
            // It never consumes the coordinator's retry budget
            // and never shows anything to the user.
            if (src != null && decoderRebuildAttempts < 3 &&
                (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED)
            ) {
                val delayMs = longArrayOf(500L, 1_500L, 3_000L)[decoderRebuildAttempts]
                decoderRebuildAttempts++
                _state.value = EngineState.Preparing
                val pos = player?.currentPosition ?: 0L
                scope.launch {
                    delay(delayMs)
                    try {
                        releasePlayer()
                        prepareInternal(src, pos)
                    } catch (t: Throwable) {
                        releasePlayer()
                        val msg = t.message ?: "ExoPlayer failed to start"
                        _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
                        _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
                    }
                }
                return
            }
            // T2 — HLS retry (Prysm `onPlayerError`, MIT): an
            // IO_UNSPECIFIED failure on an unrecognised IPTV-like
            // URL is Media3 reading HLS as progressive — retry
            // ONCE with the HLS MIME forced, before any error
            // reaches the coordinator (no engine switch, no
            // « Lecture impossible » for a stream that just
            // needs its type declared). A second failure falls
            // through to the normal error path — never a loop.
            if (!pendingHlsFallback && src != null &&
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED &&
                getStreamMimeType(src.uri) == null && looksLikeIptv(src.uri)
            ) {
                Log.w(
                    "ExoEngine",
                    "Unrecognized IPTV stream format — retrying with HLS fallback"
                )
                pendingHlsFallback = true
                hlsFallbackUsedFlag = true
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
            // T-02/T-03: carry the HTTP status (+ Retry-After) to
            // the coordinator — 429 honours Retry-After, 458 waits
            // for the session to release.
            val (httpCode, retryAfterSec) = httpInfo(error)
            // T-088 — one retry with the alternate browser UA on
            // a 401/403 of the MANIFEST (same engine, same item).
            // After the manifest loaded, a 401/403 is a refused
            // segment (T-08) and goes to the coordinator instead.
            if (!uaRetryUsed && !manifestLoaded && src != null &&
                (httpCode == 401 || httpCode == 403)
            ) {
                Log.w("ExoEngine", "401/403 on manifest — retrying once with browser UA")
                uaRetryUsed = true
                browserUaForNextBuild = true
                _state.value = EngineState.Preparing
                try {
                    releasePlayer()
                    prepareInternal(src, 0L)
                } catch (t: Throwable) {
                    browserUaForNextBuild = false
                    releasePlayer()
                    val msg = t.message ?: "ExoPlayer failed to start"
                    _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
                    _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
                }
                return
            }
            // T-08: a 401/403 AFTER the manifest loaded is a
            // refused segment (expired token), not a dead list —
            // the coordinator switches engines with a fresh
            // manifest read.
            if ((httpCode == 401 || httpCode == 403) && manifestLoaded) {
                _events.tryEmit(EngineEvent.SegmentsRefused)
            }
            val cls = classify(error)
            val msg = error.message ?: "ExoPlayer error"
            _state.value = EngineState.Error(cls, msg)
            _events.tryEmit(EngineEvent.Error(cls, msg, httpCode, retryAfterSec))
        }

        override fun onTracksChanged(tracks: Tracks) = publishTracks()

        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
            _events.tryEmit(EngineEvent.VideoSize(size.width, size.height))
        }
    }

    /**
     * T-02: (HTTP status, Retry-After seconds) from a
     * BAD_HTTP_STATUS error. Retry-After is seconds, or an HTTP
     * date — both are reduced to "seconds from now". VLC/mpv
     * cannot expose either, so this is an Exo-only path.
     */
    private fun httpInfo(e: PlaybackException): Pair<Int?, Long?> {
        val ex = e.cause as? HttpDataSource.InvalidResponseCodeException
            ?: return null to null
        // The headers map is `headerFields` in Media3 1.11 (not
        // `responseHeaders`). Header names keep the server's
        // casing — match case-insensitively (OkHttp usually
        // sends "Retry-After").
        val retryAfter = ex.headerFields.entries
            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?.let { parseRetryAfter(it) }
        return ex.responseCode to retryAfter
    }

    private fun parseRetryAfter(value: String): Long? {
        value.trim().toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        return try {
            val fmt = java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US
            )
            val date = fmt.parse(value.trim()) ?: return null
            ((date.time - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        } catch (_: Exception) {
            null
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
                // T-091: after the one UA retry (T-088) is spent,
                // a 401/403 is a NETWORK problem (the coordinator
                // may switch engines); only 404 is a dead source.
                // 5xx and the rest stay NETWORK.
                val code = (e.cause as? HttpDataSource.InvalidResponseCodeException)
                    ?.responseCode
                if (code == 404) {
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
            // T-26: a decoder that fails to initialise because the
            // pool is exhausted ("resource/busy/exhausted/
            // allocate/out of") is DECODER_EXHAUSTED, not a
            // merely unsupported codec — the coordinator ends
            // with an explicit message instead of a blind switch.
            // The match is heuristic by nature (the platform
            // gives no "exhausted" code) — documented as such.
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> {
                val msg = (e.cause?.message ?: e.message ?: "").lowercase()
                if (msg.contains("resource") || msg.contains("busy") ||
                    msg.contains("exhausted") || msg.contains("allocate") ||
                    msg.contains("out of")
                ) PlaybackError.DECODER_EXHAUSTED
                else PlaybackError.UNSUPPORTED_CODEC
            }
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
        // T-07: whether the track list carries a video track —
        // the no-video path only fires when video exists on
        // paper but no frame ever arrives (audio-only streams
        // never trigger it).
        var hasVideo = false
        for (group in p.currentTracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO) hasVideo = true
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
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs, hasVideo))
        lastAudioTracks = audio
        lastSubtitleTracks = subs
    }

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        // T2: a new item gets a fresh HLS-fallback budget. The
        // retry re-enters through prepareInternal(), never here,
        // so it cannot re-arm itself.
        if (currentSource?.id != source.id) pendingHlsFallback = false
        currentSource = source
        decoderRebuildAttempts = 0
        manifestLoaded = false
        firstReadySeen = false
        rebufferStamps.clear()
        flapReported = false
        bytesPulledTotal = 0L
        prepareStartedAtMs = SystemClock.elapsedRealtime()
        throughputTracker.reset()
        lastThroughputSaveMs = 0L
        // T-088/T-034/T-036: a new item gets a fresh UA-retry
        // budget, a cleared HLS-lesson flag and a cleared sniff.
        uaRetryUsed = false
        browserUaForNextBuild = false
        hlsFallbackUsedFlag = false
        sniffedMime = null
        prepareGen++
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
        // T-036/T-061: ambiguous links only — a ranged 16 KB
        // probe (2.5 s connect / 6 s total) off the main thread.
        // Clear links skip the probe entirely. A zap invalidates
        // an in-flight sniff (generation guard). Caveat: the
        // first-frame watchdog runs from play(), so a slow probe
        // (up to 6 s) eats into its 8 s budget on ambiguous links.
        if (ContentSniffer.needsSniff(source.uri, source.manifestType)) {
            val gen = prepareGen
            scope.launch(Dispatchers.IO) {
                val sniffed = try {
                    sniffer.sniff(source.uri, source.headers)
                } catch (_: Exception) {
                    ContentSniffer.Sniffed.UNKNOWN
                }
                withContext(Dispatchers.Main) {
                    if (gen != prepareGen || currentSource?.id != source.id) {
                        return@withContext
                    }
                    sniffedMime = when (sniffed) {
                        ContentSniffer.Sniffed.HLS -> "application/x-mpegURL"
                        ContentSniffer.Sniffed.TS -> "video/mp2t"
                        ContentSniffer.Sniffed.UNKNOWN -> null
                    }
                    try {
                        prepareInternal(source, startPositionMs)
                    } catch (t: Throwable) {
                        releasePlayer()
                        val msg = t.message ?: "ExoPlayer failed to start"
                        _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
                        _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
                    }
                }
            }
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
        // covers those. T-036: the sniffed MIME wins over the
        // extension guess for ambiguous links.
        val mime = getStreamMimeType(source.uri, forceHls = pendingHlsFallback)
            ?: sniffedMime
        mime?.let { builder.setMimeType(it) }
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
        val p = buildPlayer(source.headers, source.isLive, source.manifestHeaders)
        player = p
        surfaceView?.let { p.setVideoSurfaceView(it) }
        // Attach the equalizer to this player's audio session (§29).
        // Defaults: disabled + flat bands — no audible change.
        try { audioFx.attach(p.audioSessionId) } catch (_: Throwable) {}
        val mediaItem = builder.build()
        when {
            // T-093: HLS gets an explicit factory (chunkless
            // preparation allowed) on the same cached data source.
            mime == "application/x-mpegURL" -> {
                val hlsFactory = HlsMediaSource.Factory(
                    lastDataSourceFactory ?: DefaultDataSource.Factory(context)
                ).setAllowChunklessPreparation(true)
                p.setMediaSource(hlsFactory.createMediaSource(mediaItem), startPositionMs)
            }
            // T-060: RTSP gets an explicit 8 s timeout (the
            // default RtspMediaSource timeout is unbounded for a
            // dead server). Needs media3-exoplayer-rtsp.
            source.uri.startsWith("rtsp://", ignoreCase = true) -> {
                val rtspFactory = RtspMediaSource.Factory().setTimeoutMs(8_000)
                p.setMediaSource(rtspFactory.createMediaSource(mediaItem), startPositionMs)
            }
            else -> p.setMediaItem(mediaItem, startPositionMs)
        }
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
        // T-10/T-11: the preroll guard watches the buffer grow
        // and reports when it stalls before the first frame.
        startPrerollGuard(source)
    }

    private fun applyQualityPolicy() {
        val maxBr = if (policy.maxBitrate >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE
            else policy.maxBitrate.toInt()
        // T-092: clamp the requested size to what this device's
        // decoders can actually decode (a 4K request on a 1080p
        // decoder is a guaranteed failure, not a quality choice).
        val (capW, capH) = decoderCaps()
        val maxW = if (capW > 0) minOf(policy.maxWidth, capW) else policy.maxWidth
        val maxH = if (capH > 0) minOf(policy.maxHeight, capH) else policy.maxHeight
        val params = trackSelector.buildUponParameters()
            .setMaxVideoSize(maxW, maxH)
            .setMaxVideoBitrate(maxBr)
            .setForceHighestSupportedBitrate(!policy.allowAbrDownshift)
            .build()
        trackSelector.parameters = params
    }

    /** T-092 — the max decodable width/height across the device's
     *  video decoders (0, 0 when the probe fails — no clamp). */
    private fun decoderCaps(): Pair<Int, Int> {
        decoderCapsCache?.let { return it }
        val caps = try {
            val list = MediaCodecList(MediaCodecList.ALL_CODECS)
            var maxW = 0
            var maxH = 0
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val types = try { info.supportedTypes } catch (_: Exception) {
                    emptyArray<String>()
                }
                val videoType = types.firstOrNull { it.startsWith("video/") }
                    ?: continue
                val videoCaps = try {
                    info.getCapabilitiesForType(videoType)?.videoCapabilities
                } catch (_: Exception) {
                    null
                } ?: continue
                maxW = maxOf(maxW, videoCaps.supportedWidths.upper)
                maxH = maxOf(maxH, videoCaps.supportedHeights.upper)
            }
            maxW to maxH
        } catch (_: Exception) {
            0 to 0
        }
        decoderCapsCache = caps
        return caps
    }

    /**
     * T-10/T-11: the preroll guard. While the player has not
     * reached READY it samples the buffered position once a
     * second:
     * - T-10: 3 samples with < 400 ms of growth, or the elapsed
     *   time past `forPlaybackMs + 5 s`, means the preroll
     *   target is unreachable — [EngineEvent.PrerollUnreachable].
     * - T-11: an HLS stream with zero buffered growth for 8 s
     *   before the first frame is reported as a NETWORK error
     *   ("HLS align timeout"). Honest scope: Media3 exposes no
     *   "aligning" state, so this is a start guard — a stall
     *   with no progress before the first frame — not an
     *   internal alignment diagnosis.
     * The guard stops itself on READY (see the listener) or on
     * release; it never fires after playback started.
     */
    private fun startPrerollGuard(source: PlaySource) {
        prerollJob?.cancel()
        prerollReported = false
        val isHls = getStreamMimeType(source.uri, forceHls = pendingHlsFallback) ==
            "application/x-mpegURL" || source.uri.lowercase().contains("m3u8")
        val targetMs = bufferProfile.forPlaybackMs.toLong()
        prerollJob = scope.launch {
            var lastBuffered = -1L
            var stagnantSamples = 0
            val startedAt = SystemClock.elapsedRealtime()
            var hlsAlignReported = false
            while (isActive) {
                delay(1000)
                val p = player ?: return@launch
                if (p.playbackState == Player.STATE_READY) return@launch
                val buffered = p.bufferedPosition
                if (lastBuffered >= 0 && buffered - lastBuffered < 400) {
                    stagnantSamples++
                } else {
                    stagnantSamples = 0
                }
                lastBuffered = buffered
                if (!prerollReported &&
                    (stagnantSamples >= 3 ||
                        SystemClock.elapsedRealtime() - startedAt > targetMs + 5_000)
                ) {
                    prerollReported = true
                    _events.tryEmit(EngineEvent.PrerollUnreachable)
                    return@launch
                }
                if (isHls && !hlsAlignReported &&
                    SystemClock.elapsedRealtime() - startedAt > 8_000 && buffered <= 0
                ) {
                    hlsAlignReported = true
                    val msg = "HLS align timeout"
                    _state.value = EngineState.Error(PlaybackError.NETWORK, msg)
                    _events.tryEmit(EngineEvent.Error(PlaybackError.NETWORK, msg))
                    return@launch
                }
            }
        }
    }

    private fun startPositionLoop() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            var lastPos = -1L
            while (isActive) {
                delay(500)
                val p = player ?: continue
                // T-25: sample the throughput every 500 ms and
                // persist the smoothed estimate about every 5 s
                // (measurement only — it never drives a quality
                // decision: the highest quality is kept always).
                throughputTracker.sample(bytesPulledTotal)
                val now = SystemClock.elapsedRealtime()
                if (now - lastThroughputSaveMs >= 5_000 &&
                    throughputTracker.smoothedBps > 0
                ) {
                    lastThroughputSaveMs = now
                    try {
                        Prefs.savedBandwidthBps = throughputTracker.smoothedBps.toLong()
                    } catch (_: Throwable) {
                    }
                }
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
        prerollJob?.cancel()
        prerollJob = null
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

    /** T-13: bytes pulled since prepare, counted by the
     *  TransferListener wrapper in [buildPlayer]. */
    override fun bytesPulledSincePrepare(): Long = bytesPulledTotal

    /** T-13: average bitrate since prepare, from the counted
     *  bytes and the wall time since prepare (-1 = unknown). */
    override fun avgBpsSincePrepare(): Long {
        val elapsed = SystemClock.elapsedRealtime() - prepareStartedAtMs
        if (elapsed <= 0 || bytesPulledTotal <= 0) return -1L
        return bytesPulledTotal * 8 * 1000 / elapsed
    }
    override fun bufferedMs(): Long = player?.bufferedPosition ?: 0L
    override fun isPlaying(): Boolean = player?.isPlaying == true
}
