package com.zenotv.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.feature.AudioFxManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * VLC engine (plan §2b, §5, §15, §16) — the safety net.
 * Reads almost everything ExoPlayer cannot (rare formats, damaged
 * files, RTSP/MMS, ISO/DVD), via libVLC/FFmpeg. It is always the
 * second engine in the chain, never the first — and it is created
 * lazily, only when the Router actually picks it (plan §11).
 *
 * Stability hooks (plan §16 / §22): network/live/file caching values
 * translated from the same buffer profiles as ExoPlayer, adaptive
 * logic with width/height/bandwidth caps, manual catch-up rate
 * 1.02-1.04x for live (the shared layer watches the lag).
 *
 * DNS (plan 12-ج, HONEST LIMIT): libVLC resolves hostnames through
 * the system DNS — it has no app-level DNS override, so the DNS
 * selected in Settings does NOT change this engine's resolution.
 * ExoPlayer stays the default engine, so the selected DNS covers the
 * normal playback path; VLC is fallback-only for formats ExoPlayer
 * cannot play. (User-Agent, T4: set explicitly per media — the
 * channel's own UA when the playlist demands one (T3), else the
 * VLC UA (rule 12-b) — the same string libVLC sends by default.)
 *
 * T4/T5 are adapted from Prysm `VlcPlayerController.kt`
 * (dereferencex, MIT License — Copyright (c) dereferencex).
 */
class VlcEngine(private val context: Context) : IPlayerEngine {

    override val id = EngineId.VLC
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events

    private val mainHandler = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var policy = QualityPolicy()
    /** Buffer profile from the shared layer (§16, tech. 9-10): the
     *  same profile ExoPlayer (LoadControl) and mpv (--cache-secs)
     *  translate. caching values below are derived from it. */
    private var bufferProfile = StabilityManager.PROFILES.getValue(
        StabilityManager.NetworkClass.FAST
    )
    private var currentSource: PlaySource? = null
    private var durationMsCache: Long = 0L
    private var lastAudioTracks: List<TrackInfo> = emptyList()
    private var lastSubtitleTracks: List<TrackInfo> = emptyList()
    /** Values set before prepare() (the controller sets speed/volume
     *  before the engine exists) — applied once the player is ready. */
    private var pendingSpeed = 1f
    private var pendingVolume = 1f
    /** T5 (Prysm §10): true once release starts — every VLC
     *  callback checks it first, because native events can
     *  arrive after release began. Volatile: VLC events fire
     *  on the native thread. Cleared in [prepareInternal]. */
    @Volatile
    private var released = false
    /** T5 (Prysm §10 fix #3/#4): the surface callback is stored
     *  so it can be removed when the surface changes — never an
     *  anonymous listener that outlives its view. */
    private var surfaceCallback: SurfaceHolder.Callback? = null
    /** T-088: true once the one browser-UA retry has been spent
     *  for this item (startup failures only — see the
     *  EncounteredError branch). Reset in [prepare]. */
    private var uaRetryUsed = false
    /** T-088: true once the media reached Playing — a failure
     *  after that is mid-play, never a manifest refusal. */
    private var everPlayed = false
    /** T-088: the next [prepareInternal] builds its media with
     *  the alternate browser UA; consumed once, there. */
    private var browserUaForNextPrepare = false

    // T-126 — the current video frame rate from libVLC's video
    // track (frameRateNum / frameRateDen), or -1 when unknown.
    override fun videoFrameRate(): Float {
        return try {
            val track = mediaPlayer?.currentVideoTrack
            if (track != null && track.frameRateDen > 0) {
                track.frameRateNum.toFloat() / track.frameRateDen
            } else {
                -1f
            }
        } catch (_: Throwable) {
            -1f
        }
    }

    private fun libVlc(): LibVLC {
        libVlc?.let { return it }
        // Caching translated from the shared buffer profile
        // (tech. 9-10): minBufferMs / 10, clamped — FAST 1500 ms,
        // LTE 2000 ms, SLOW 3000 ms. Same profile as Exo/mpv.
        val caching = (bufferProfile.minBufferMs / 10).coerceIn(300, 5000)
        val options = arrayListOf(
            "--network-caching=$caching",
            "--live-caching=$caching",
            "--file-caching=1000",
            "--http-reconnect",
            // v1.0.2 (coach's order 2026-11-30): always the highest
            // quality — «highest» is libVLC's AlwaysBest adaptive
            // logic (adaptive.cpp: ppsz_logics_values), it always
            // picks the highest representation of the stream. The
            // previous «predictive» logic could step down on a slow
            // network; there is no quality choice any more.
            "--adaptive-logic=highest",
            "--clock-jitter=0",
            "--no-stats",
            "--no-video-title-show"
        )
        return LibVLC(context, options).also { libVlc = it }
    }

    private fun applyQualityPolicyTo(media: Media) {
        // Adaptive caps (technique 6): the shared layer's quality policy
        // translated to libVLC options. Re-applied per media, since
        // libVLC options live on the Media, not on the player.
        if (policy.maxWidth < Int.MAX_VALUE) {
            media.addOption(":adaptive-maxwidth=${policy.maxWidth}")
        }
        if (policy.maxHeight < Int.MAX_VALUE) {
            media.addOption(":adaptive-maxheight=${policy.maxHeight}")
        }
        if (policy.maxBitrate < Long.MAX_VALUE) {
            media.addOption(":adaptive-bw=${policy.maxBitrate / 1000}")
        }
    }

    private val eventListener = MediaPlayer.EventListener { event ->
        mainHandler.post {
            // T5 (Prysm §10 fix #2/#6): a native event that
            // arrives after release started — or a Runnable
            // queued before the view detached — must not touch
            // a player being torn down.
            if (released) return@post
            when (event.type) {
                MediaPlayer.Event.Opening -> _state.value = EngineState.Preparing
                MediaPlayer.Event.Buffering -> {
                    // T-062: the buffering spinner shows only
                    // while NOT playing and below 95% — a mid-play
                    // buffer dip (or a 95-100% tail) must not flash
                    // the spinner over a playing picture.
                    val mp = mediaPlayer
                    if (mp?.isPlaying != true && event.buffering < 95f) {
                        _state.value = EngineState.Buffering
                    }
                }
                MediaPlayer.Event.Playing -> {
                    everPlayed = true
                    _state.value = EngineState.Playing
                    publishTracks()
                }
                MediaPlayer.Event.Paused -> _state.value = EngineState.Paused
                MediaPlayer.Event.Stopped -> _state.value = EngineState.Idle
                MediaPlayer.Event.EndReached -> _state.value = EngineState.Ended
                MediaPlayer.Event.EncounteredError -> {
                    // T-088: libVLC exposes no HTTP status, so a
                    // 401/403 cannot be told apart from any other
                    // startup failure — the one browser-UA retry
                    // fires only on a STARTUP failure (the media
                    // never reached Playing), once per item. A
                    // mid-play failure goes straight to the
                    // coordinator (it owns the retry budget).
                    if (!uaRetryUsed && !everPlayed && !released) {
                        val src = currentSource
                        if (src != null) {
                            uaRetryUsed = true
                            browserUaForNextPrepare = true
                            releasePlayer()
                            _state.value = EngineState.Preparing
                            try {
                                prepareInternal(src, 0L)
                            } catch (t: Throwable) {
                                browserUaForNextPrepare = false
                                releasePlayer()
                                val msg = t.message ?: "VLC failed to start"
                                _state.value = EngineState.Error(
                                    PlaybackError.ENGINE_CRASH, msg
                                )
                                _events.tryEmit(
                                    EngineEvent.Error(
                                        PlaybackError.ENGINE_CRASH, msg
                                    )
                                )
                            }
                            return@post
                        }
                    }
                    // libVLC does not say why — check the network
                    // first (v1.0.4): an offline failure is NETWORK
                    // (silent retry, deferred while offline), an
                    // online one stays UNKNOWN (one engine switch).
                    val err = if (isOffline()) PlaybackError.NETWORK
                    else PlaybackError.UNKNOWN
                    _state.value = EngineState.Error(
                        err, "VLC could not play this source"
                    )
                    _events.tryEmit(
                        EngineEvent.Error(
                            err, "VLC could not play this source"
                        )
                    )
                }
                MediaPlayer.Event.TimeChanged -> {
                    val mp = mediaPlayer ?: return@post
                    _events.tryEmit(
                        EngineEvent.Position(mp.time, durationMsCache)
                    )
                }
                MediaPlayer.Event.LengthChanged -> {
                    durationMsCache = event.lengthChanged
                }
                MediaPlayer.Event.ESSelected -> publishTracks()
            }
        }
    }

    private fun publishTracks() {
        // T5 (Prysm §10 fix #5): never read track lists from a
        // player being released.
        if (released) return
        val mp = mediaPlayer ?: return
        // Guarded (v1.0.4): reading the track lists on the Main
        // Thread used to throw uncaught on some devices.
        val audio = try {
            (mp.audioTracks ?: emptyArray()).map {
                TrackInfo(id = "a:${it.id}", language = null, label = it.name ?: "Audio ${it.id}")
            }
        } catch (_: Throwable) { emptyList() }
        val subs = try {
            (mp.spuTracks ?: emptyArray()).map {
                TrackInfo(id = "s:${it.id}", language = null, label = it.name ?: "Sub ${it.id}")
            }
        } catch (_: Throwable) { emptyList() }
        // T-07: whether the track list carries a video track —
        // the no-video path only fires when video exists on
        // paper but no frame ever arrives (audio-only streams
        // never trigger it).
        val hasVideo = try {
            (mp.videoTracks ?: emptyArray()).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
        lastAudioTracks = audio
        lastSubtitleTracks = subs
        _events.tryEmit(EngineEvent.TracksChanged(audio, subs, hasVideo))
    }

    /**
     * Offline right now? (API 23+.) Used to classify a bare
     * libVLC error as NETWORK (retryable) instead of UNKNOWN.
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

    override fun prepare(source: PlaySource, startPositionMs: Long) {
        // T-088: a new item gets a fresh UA-retry budget.
        uaRetryUsed = false
        everPlayed = false
        browserUaForNextPrepare = false
        releasePlayer()
        _state.value = EngineState.Preparing
        // Crash guard (preview crash 2026-11-30): never construct
        // libVLC / a Media for an unplayable URI — report it, do not
        // throw. An empty URI here used to die inside native code.
        if (!EngineRouter.isPlayable(source)) {
            val msg = "No playable stream"
            _state.value = EngineState.Error(PlaybackError.SOURCE_NOT_FOUND, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.SOURCE_NOT_FOUND, msg))
            return
        }
        try {
            prepareInternal(source, startPositionMs)
        } catch (t: Throwable) {
            // libVLC construction / Media creation / play() throw
            // UnsatisfiedLinkError (an Error, not an Exception) when
            // the native library cannot load — that used to escape
            // prepare() uncaught and kill the whole app. Convert it
            // into an engine error so the chain falls through to mpv
            // and then to an honest « Lecture impossible ».
            releasePlayer()
            val msg = t.message ?: "VLC failed to start"
            _state.value = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
            _events.tryEmit(EngineEvent.Error(PlaybackError.ENGINE_CRASH, msg))
        }
    }

    private fun prepareInternal(source: PlaySource, startPositionMs: Long) {
        currentSource = source
        released = false
        val vlc = libVlc()
        val mp = MediaPlayer(vlc)
        mediaPlayer = mp
        mp.setEventListener(eventListener)
        val media = Media(vlc, Uri.parse(source.uri))
        media.setHWDecoderEnabled(policy.preferHardwareDecoding, false)
        // T4 (Prysm §4.3, rule 12-b): explicit UA + per-channel
        // headers. The channel's own UA (T3) wins when the
        // playlist demands one; otherwise the VLC UA — never
        // Chrome by default. Other headers ride as custom
        // headers; User-Agent is NOT duplicated as one.
        // T-088: the one-shot browser UA (401/403 retry) wins
        // over the default VLC UA, never over the channel's own.
        val useBrowserUa = browserUaForNextPrepare
        browserUaForNextPrepare = false
        val effectiveUa = source.headers["User-Agent"]
            ?: if (useBrowserUa) VlcUserAgent.FALLBACK_BROWSER_UA
            else VlcUserAgent.value
        media.addOption(":http-user-agent=$effectiveUa")
        // T-119 — manifest headers are NOT sent here: libVLC's
        // `:http-custom-header` applies to EVERY request of the
        // media, and there is no per-request (manifest-only)
        // header API — so they stay Exo-only (Exo is the default
        // engine). Sending them on VLC would leak them to every
        // segment CDN.
        source.headers.entries
            .filterNot { it.key.equals("User-Agent", ignoreCase = true) }
            .forEach { (key, value) ->
                media.addOption(":http-custom-header=$key: $value")
            }
        applyQualityPolicyTo(media)
        // Deinterlace (tech. 210): live TV channels are often 1080i;
        // libVLC deinterlaces on the GPU path, off for progressive.
        media.addOption(":deinterlace=1")
        // External subtitles: libVLC takes them as a slave media option.
        // ASS/SSA renders natively in libVLC (most formatting kept;
        // mpv stays the reference for the heaviest ASS files).
        source.subtitleUri?.let { sub ->
            media.addOption(":sub-file=${Uri.parse(sub)}")
        }
        mp.media = media
        media.release()
        surfaceView?.let { attachToSurface(mp, it) }
        // Apply the pending speed/volume (set before prepare).
        mp.setRate(pendingSpeed)
        // Gain stage (integration): the 100..200% boost uses the
        // soft-knee curve (AudioFxManager.boostedGain), not the raw
        // linear fraction — libVLC volume is 0..200.
        mp.setVolume((AudioFxManager.boostedGain(pendingVolume) * 100).toInt().coerceIn(0, 200))
        mp.play()
        // T-026: audio delay (lip-sync + Bluetooth latency) from
        // the saved settings — libVLC takes microseconds.
        // T-027: subtitle sync offset, same unit. Both are 0 by
        // default (no UI yet), so this changes nothing until a
        // setting exists. Dual subtitles are NOT possible here:
        // libVLC renders a single SPU track at a time (mpv only).
        try {
            val audioDelayUs =
                (Prefs.audioDelayMs + Prefs.bluetoothDelayMs).toLong() * 1000L
            if (audioDelayUs != 0L) mp.setAudioDelay(audioDelayUs)
            val spuDelayUs = Prefs.subtitleSyncMs.toLong() * 1000L
            if (spuDelayUs != 0L) mp.setSpuDelay(spuDelayUs)
        } catch (_: Throwable) { }
        // Seek after play: libVLC ignores setTime before playback starts.
        // Guarded: the player may already be released when this fires.
        if (startPositionMs > 0) {
            mainHandler.postDelayed({
                try {
                    // T5 (Prysm §10 fix #6): the player may be
                    // released by the time this fires.
                    if (!released && mediaPlayer === mp) mp.time = startPositionMs
                } catch (_: Throwable) { }
            }, 300)
        }
        if (source.isLive && pendingSpeed == 1f) {
            // Manual catch-up for live (technique 20): the shared layer
            // watches the lag and nudges the rate 1.02-1.04x.
            mp.setRate(1.02f)
        }
    }

    private fun attachToSurface(mp: MediaPlayer, view: SurfaceView) {
        try {
            // T5 (Prysm §10 fix #4): detach the old attachment
            // before adding a new one — re-attaching (channel
            // switch, PiP return) used to stack attachments.
            // detachViews() on a never-attached output is a no-op.
            try { mp.vlcVout.detachViews() } catch (_: Throwable) {}
            mp.vlcVout.setVideoView(view)
            mp.vlcVout.attachViews()
        } catch (_: Throwable) {
            // Surface not ready yet — the controller re-attaches on resume.
        }
    }

    override fun play() {
        mediaPlayer?.play()
    }

    override fun pause() {
        mediaPlayer?.pause()
    }

    override fun stop() {
        mediaPlayer?.stop()
    }

    override fun release() {
        releasePlayer()
        try { libVlc?.release() } catch (_: Throwable) {}
        libVlc = null
        _state.value = EngineState.Released
    }

    /**
     * T5 — release order (Prysm `VlcPlayerController.release`,
     * MIT): released = true FIRST (every callback checks it),
     * then setEventListener(null) BEFORE stop() (stop fires
     * Stopped events on the native thread), then stop(),
     * detachViews() (idempotent — may already have run in
     * surfaceDestroyed), then player.release(). libVLC itself
     * is released in [release], after the player, as before.
     * Everything catches Throwable, not Exception — VLC throws
     * native Errors (e.g. UnsatisfiedLinkError). Idempotent:
     * a second call with no player is a no-op.
     */
    private fun releasePlayer() {
        released = true
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        try { mp.setEventListener(null) } catch (_: Throwable) {}
        try { mp.stop() } catch (_: Throwable) {}
        try { mp.vlcVout.detachViews() } catch (_: Throwable) {}
        try { mp.release() } catch (_: Throwable) {}
    }

    override fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        if (mp.isSeekable) mp.time = positionMs
    }

    override fun setSpeed(speed: Float) {
        // libVLC rate keeps pitch by default (scaletempo).
        // Contract range 0.25x–4x.
        pendingSpeed = speed.coerceIn(0.25f, 4f)
        mediaPlayer?.setRate(pendingSpeed)
    }

    override fun setVolume(volume: Float) {
        pendingVolume = volume
        // libVLC volume is 0..200 — the 100..200 range is the in-app
        // boost (device already at max), same rule as Zeno Play.
        // Gain stage (integration): soft-knee curve, not raw linear.
        mediaPlayer?.setVolume(
            (AudioFxManager.boostedGain(volume) * 100).toInt().coerceIn(0, 200)
        )
    }

    override fun selectAudioTrack(id: String?) {
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastAudioTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("a:")?.toIntOrNull() ?: -1
        mp.audioTrack = trackId
    }

    override fun selectSubtitleTrack(id: String?) {
        val mp = mediaPlayer ?: return
        val wanted = id?.let { w -> lastSubtitleTracks.firstOrNull { it.id == w } }
        val trackId = wanted?.id?.substringAfter("s:")?.toIntOrNull() ?: -1
        mp.spuTrack = trackId
    }

    override fun attachSurface(surface: Any?) {
        // T5 (Prysm §10 fix #3/#4): the old surface callback is
        // removed before a new one is added — never stacked,
        // never anonymous-and-leaked.
        try {
            surfaceCallback?.let { cb -> surfaceView?.holder?.removeCallback(cb) }
        } catch (_: Throwable) {}
        surfaceCallback = null
        surfaceView = surface as? SurfaceView
        val view = surfaceView ?: return
        // T5 (Prysm §10 fix #1): Android destroys the surface
        // BEFORE release() during back navigation — detach the
        // video output the moment the surface dies so VLC never
        // writes to a dead surface (native SIGSEGV).
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(
                holder: SurfaceHolder, format: Int, width: Int, height: Int
            ) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                try { mediaPlayer?.vlcVout?.detachViews() } catch (_: Throwable) {}
            }
        }
        surfaceCallback = cb
        try { view.holder.addCallback(cb) } catch (_: Throwable) {}
        val mp = mediaPlayer ?: return
        attachToSurface(mp, view)
    }

    override fun setQualityPolicy(policy: QualityPolicy) {
        this.policy = policy
    }

    override fun setBufferProfile(profile: StabilityManager.BufferProfile) {
        bufferProfile = profile
        // libVLC options are set at LibVLC creation: a new profile
        // applies from the next prepare() (libVlc() is rebuilt after
        // release). A recovery re-prepare picks it up automatically.
    }

    override fun currentPositionMs(): Long = mediaPlayer?.time ?: 0L
    override fun durationMs(): Long = durationMsCache
    override fun bufferedMs(): Long = 0L // libVLC exposes no buffered position
    override fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true
}

/**
 * libVLC self-check for the SelfTest screen (plan §18) — mirrors
 * [MpvProbe]. Loads the native libraries, creates + initialises a
 * throwaway libVLC instance and destroys it. Returns (ok, detail).
 * NOTE: this proves the .so files load and libVLC initialises — it
 * does NOT prove a real stream plays (that needs a device + network,
 * and stays for the coach's real-device test). The probe URI
 * (file:///dev/null) passes the playable-URI gate and fails to load,
 * which is expected: what fails the probe is an ENGINE_CRASH state
 * (a native link error) — a plain load failure means the libraries
 * are there.
 */
object VlcProbe {
    fun probe(context: Context): Pair<Boolean, String> {
        return try {
            val engine = VlcEngine(context)
            engine.prepare(
                PlaySource(id = "probe", title = "probe", uri = "file:///dev/null"),
                0L
            )
            val crashed = (engine.state.value as? EngineState.Error)
                ?.error == PlaybackError.ENGINE_CRASH
            engine.release()
            if (crashed) false to "libVLC : erreur de chargement natif"
            else true to "libVLC chargé, instance créée/détruite"
        } catch (e: UnsatisfiedLinkError) {
            false to "libVLC manquant: ${e.message}"
        } catch (e: Exception) {
            false to (e.message ?: "Erreur VLC")
        }
    }
}
