package com.zenotv.app.player

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import com.zenotv.app.Prefs
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.M3uParser
import com.zenotv.app.report.ErrorReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * PlayerController — the single brain of playback (plan §3, §4, §7, §9, §10).
 *
 * Golden rule, enforced by construction: ONE engine active at a time.
 * The other engine is always fully Released. One Surface, one
 * AudioFocus, one WakeLock, one MediaSession, one notification — all
 * owned here, never by an engine. The UI only ever sees the unified
 * state; it never knows which engine is running.
 *
 * Switching (plan §7): snapshot -> stop notification to "switching" ->
 * Stop + full Release of the old engine -> confirmed release -> init
 * the new engine with the same snapshot -> resume (VOD from the same
 * second, live from the live edge). At most two switches per item
 * (EXO -> VLC -> MPV); after that, an honest error message.
 * In single-engine mode (Settings forced one engine) there is NO
 * switch at all: the failure shows «Lecture impossible».
 *
 * Zapping (plan §36): the UI hands the controller the current
 * channel list via [setChannelList]; [zapToNext]/[zapToPrevious]/
 * [playPreviousChannel] and the digit buffer ([pressDigit]) then work
 * without the UI knowing which engine runs.
 * The controller also warms up (preloads) the neighbouring channels
 * so zapping starts fast.
 */
class PlayerController(private val context: Context) {

    sealed class UiEvent {
        data class Toast(val text: String) : UiEvent()
        data class Error(val text: String) : UiEvent()
        object RequestNextEpisode : UiEvent()
        object Ended : UiEvent()
        data class EngineChanged(val engine: EngineId) : UiEvent()
        data class SkipNotice(val text: String) : UiEvent()
        /** T-138: 3 consecutive episodes played — "Still watching?" */
        object StillWatching : UiEvent()
        /** T-129: offer the current source to an external player. */
        data class OpenExternalPlayer(val uri: String) : UiEvent()
        /** Zapping changed the channel (UI updates title/selection). */
        data class ChannelChanged(val source: PlaySource) : UiEvent()
    }

    data class UiState(
        val engineState: EngineState = EngineState.Idle,
        val engine: EngineId = EngineId.EXO,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val bufferedMs: Long = 0L,
        val speed: Float = 1f,
        val volume: Float = 1f,
        val audioTracks: List<TrackInfo> = emptyList(),
        val subtitleTracks: List<TrackInfo> = emptyList(),
        val audioTrackId: String? = null,
        val subtitleTrackId: String? = null,
        val videoWidth: Int = 0,
        val videoHeight: Int = 0,
        val isLive: Boolean = false,
        val title: String = ""
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<UiEvent> = _events

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null

    companion object {
        private const val TAG = "PlayerController"
        /** T6 (Prysm): a finite duration under 10 h is a VOD,
         *  however the source was declared. 0 or more means
         *  live (or unknown). */
        const val MAX_VOD_DURATION_MS = 10L * 60 * 60 * 1000
    }

    /**
     * The audio-focus change listener, shared by the API 26+ request
     * and the legacy API 23-25 request (v1.0.4: the legacy path needs
     * the same listener instance to abandon focus with).
     */
    private val audioFocusChangeListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    engine?.setVolume(snapshot.volume * 0.3f)
                AudioManager.AUDIOFOCUS_GAIN ->
                    engine?.setVolume(snapshot.volume)
            }
        }

    // Last time a clean live EOF was reset to the live edge (plan §7
    // tech 42): an instantly-ending source must not spin the reset
    // forever (v1.0.4).
    private var lastLiveEdgeResetAt = 0L

    val stability = StabilityManager(context)

    /**
     * The SINGLE arbitration owner for every stability action (plan
     * §34): all recovery decisions (retry / switch / give-up / defer)
     * are taken here. The controller only EXECUTES the action the
     * coordinator returns — no stability code path decides on its own.
     */
    private val coordinator = StabilityCoordinator()

    private var engine: IPlayerEngine? = null
    private var currentEngineId: EngineId = EngineId.EXO

    // v1.0.2 engine-error reports (coach's order 2026-11-30): the
    // failure record of the current item — first failure per engine
    // (engine + [PlaybackError] class only, never a title/URL/message)
    // and the hangs already reported for it. Both are reset in
    // [play] for every new item, so one item can send at most one
    // report per engine, one GiveUp and one hang per engine+place.
    private val failedAttempts = mutableListOf<Pair<EngineId, PlaybackError>>()
    private val reportedHangs = mutableSetOf<Pair<EngineId, String>>()

    /** "exo:NETWORK>vlc:UNKNOWN" — the failure chain so far. */
    private fun engineChain(): String =
        failedAttempts.joinToString(">") { "${it.first.name.lowercase()}:${it.second.name}" }

    /** One hang report per engine+place per item (watchdog/prepare
     *  timeout fire repeatedly while the engine stays frozen). */
    private fun reportHangIfNew(engineId: EngineId, where: String) {
        if (reportedHangs.add(engineId to where)) {
            ErrorReporter.reportEngineHang(
                context, engineId.name.lowercase(), where
            )
        }
    }

    private var currentSource: PlaySource? = null
    /** T6: the live-ness after the runtime duration
     *  correction (see the Position handler) — the value the
     *  UI shows and [onPlaybackEnded] acts on. */
    private var effectiveIsLive = false
    private var snapshot = PlaybackSnapshot()
    private var surfaceView: SurfaceView? = null
    private var skip: SkipManager.SkipPoints? = null
    private var introSkipped = false
    private var outroHandled = false
    private var prepareTimeoutJob: kotlinx.coroutines.Job? = null
    private var eventJob: kotlinx.coroutines.Job? = null
    private var stateJob: kotlinx.coroutines.Job? = null
    private var networkJob: kotlinx.coroutines.Job? = null
    /** T-07/T-039: the no-video timer (armed on TracksChanged when
     *  the track list carries video, cancelled on VideoSize) —
     *  5.5 s HTTP / 7.5 s UDP-RTSP-RTP. */
    private var noVideoJob: kotlinx.coroutines.Job? = null
    private var hasVideoTrack = false
    private var videoSizeSeen = false
    /** T-30: true once the first READY/frame reported success —
     *  the coordinator's counters reset exactly once per item. */
    private var successReported = false
    /** T-27: buffered position at the last stall — growth since
     *  then means data is still arriving. */
    private var lastStallBufferedMs = 0L
    /** Real neighbour preload (manifest + first segments) — the
     *  old ranged-GET warm-up is retired (see preloadNeighbours). */
    private val preloader = ChannelPreloader(context)

    /** T-21: TRIM_MEMORY_RUNNING_CRITICAL shrinks the buffer
     *  profile to the 24 MiB floor until the next prepare. */
    private val trimCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                stability.onTrimMemoryCritical()
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration) {}
        override fun onLowMemory() {}
    }

    // ---- v1.0.7 stability additions ----
    /** T-034: per-channel engine lessons (in-memory + Room). */
    private val lessons = ChannelLessons()
    private var lessonsLoaded = false

    /** T-017: first-frame watchdog of this tune. */
    private val firstFrameWatchdog = FirstFrameWatchdog()
    private var firstFrameJob: kotlinx.coroutines.Job? = null

    /** T-053: stall watchdog (1 s samples) + its ticker. */
    private val stallWatchdog = StallWatchdog()
    private var stallTickerJob: kotlinx.coroutines.Job? = null

    /** T-049: black-frame watchdog + its 2 s sampler. */
    private val blackFrameWatchdog = BlackFrameWatchdog()
    private var blackFrameJob: kotlinx.coroutines.Job? = null
    private var lastBlackBitmap: Bitmap? = null

    /** Sustained play of this tune (ms) — fed to the coordinator
     *  as playedMs (T-018 recovery policy). */
    private var sustainedPlayedMs: Long = 0L
    private var lastPositionMs: Long = -1L

    /** T-047: true once this session rebuffered at all (a clean
     *  run for T-045 needs zero rebuffers). */
    private var sessionHadRebuffer = false
    /** T-047: elapsedRealtime of the last manual seek (rebuffers
     *  within 4 s after it are ignored by the stutter detector). */
    private var lastSeekAtMs: Long = 0L

    /** T-042: the 12 s startup-diagnosis job of this tune. */
    private var startupDiagnosisJob: kotlinx.coroutines.Job? = null
    /** T-042: the last startup diagnosis (OFFLINE / NO_PICTURE),
     *  kept for the SelfTest/debug — no UI surface reads it. */
    var lastStartupDiagnosis: String? = null
        private set

    /** T-016: mpv start-failure ladder of this tune. */
    private val mpvLadder = MpvStartLadder.State()
    private var pendingMpvStep: MpvStartLadder.Step? = null

    /** T-124: timeshift recorder for live HLS (null when unsupported). */
    private var timeshiftRecorder: TimeshiftRecorder? = null
    private var timeshiftPaused: Boolean = false

    /** T-126: frame-rate matching (created with the surface). */
    private var frameRateMatcher: FrameRateMatcher? = null

    /** T-025: sleep timer job. */
    private var sleepTimerJob: kotlinx.coroutines.Job? = null

    /** T-138: consecutive episodes played via auto-next. */
    private var consecutiveEpisodes: Int = 0

    /** T-129: alternate-source failover already tried for this item. */
    private var failoverFrom: String? = null

    /** The URI effectively being played (T-015 format swaps change it). */
    private var currentEffectiveUri: String = ""

    /** Zapping state: the channel list the UI is browsing, the index
     *  of the channel playing, and the previous channel (CH PREV). */
    private var channelList: List<PlaySource> = emptyList()
    private var channelIndex: Int = -1
    private var previousChannel: PlaySource? = null
    private var digitBuffer: String = ""
    private var digitJob: kotlinx.coroutines.Job? = null

    // The exact message of a single-engine failure (plan §6, strict
    // rule) lives in strings.xml as R.string.single_engine_failure
    // (UI owner) — never a hardcoded literal here.

    init {
        // Network class changes feed the coordinator: OFFLINE defers
        // retries (rule 5), and the return of the network fires a
        // deferred retry. Ignored while idle (no item playing).
        networkJob = scope.launch {
            stability.networkClass.collect { cls ->
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.NetworkClassChanged(cls)
                )
                executeStabilityAction(action)
            }
        }
        // Start the network listener (v1.0.4): start() had NO caller
        // anywhere — networkClass stayed FAST forever, the OFFLINE
        // deferral never fired and buffer profiles never adapted.
        stability.start()
        // T-034: restore the per-channel engine lessons (Room) into
        // memory once per session; wins / dead rungs are saved
        // through on every tune.
        scope.launch(Dispatchers.IO) {
            try {
                val rows = AppDatabase.get(context).engineLessonDao().all()
                val restored = rows.mapNotNull { row ->
                    try {
                        ChannelLessons.Lesson(
                            key = row.key,
                            winningEngine = row.winningEngine?.let { EngineId.valueOf(it) },
                            winningFormat = row.winningFormat?.let { LiveLadder.Format.valueOf(it) },
                            deadRungs = row.deadRungs.split(',')
                                .filter { it.isNotBlank() }.mapNotNull { name ->
                                    val parts = name.split('_')
                                    if (parts.size != 2) return@mapNotNull null
                                    try {
                                        LiveLadder.Rung(
                                            EngineId.valueOf(parts[0]),
                                            LiveLadder.Format.valueOf(parts[1])
                                        )
                                    } catch (_: Exception) {
                                        null
                                    }
                                }.toSet(),
                            updatedAtMs = row.updatedAt
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
                lessons.restore(restored)
                lessonsLoaded = true
            } catch (_: Exception) {
            }
        }
        // T-21: the system tells us when memory is critical — the
        // buffer profile shrinks to the 24 MiB floor (see
        // StabilityManager.bufferProfile).
        try {
            context.registerComponentCallbacks(trimCallbacks)
        } catch (_: Throwable) {
        }
    }

    var onRequestNextEpisode: (() -> Unit)? = null
    var onEnded: (() -> Unit)? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun attachSurface(view: SurfaceView?) {
        surfaceView = view
        // T-126: frame-rate matching needs the surface.
        frameRateMatcher = if (view != null) FrameRateMatcher(view) else null
        // A broken previous engine must never kill the caller from
        // here: the next play() releases it anyway (startEngine).
        try { engine?.attachSurface(view) } catch (_: Throwable) { }
    }

    /**
     * [preview] (T-28): a Live TV / Favorites preview plays with
     * the minimal buffer profile (2 s / 8 s / 1 s / 2 s) so the
     * first frame arrives fast; a full play keeps the network
     * profile. The preview is a real playback — it only starts
     * lighter.
     */
    fun play(source: PlaySource, startPositionMs: Long = 0L, preview: Boolean = false) {
        // Crash guard (preview crash 2026-11-30): an unplayable URI
        // (blank / scheme-less, e.g. the phantom «dino» row) never
        // reaches any engine — no native code, no audio focus, no
        // wake lock, no watchdog. One honest error, app stays alive.
        // This is the central gate: it also protects PlayerActivity
        // and ContentStore.openPlayer, which call play() directly.
        if (!EngineRouter.isPlayable(source)) {
            stop()
            _uiState.value = _uiState.value.copy(
                title = source.title, isLive = source.isLive,
                engineState = EngineState.Error(
                    PlaybackError.SOURCE_NOT_FOUND, "No playable stream"
                )
            )
            _events.tryEmit(
                UiEvent.Error(context.getString(com.zenotv.app.R.string.error_play))
            )
            return
        }
        // A new play cancels any in-flight neighbour preload
        // (the zap it was warming up for is gone).
        preloader.cancel()
        val mode = when (Prefs.defaultEngine) {
            "vlc" -> EngineRouter.Mode.VLC_ONLY
            "exo" -> EngineRouter.Mode.EXO_ONLY
            "mpv" -> EngineRouter.Mode.MPV_ONLY
            else -> EngineRouter.Mode.AUTO
        }
        // Single-engine mode: the coordinator must never return a
        // switch (plan §6, strict rule). The choice applies from
        // the next playback — never mid-playback.
        coordinator.setSingleEngineMode(mode != EngineRouter.Mode.AUTO)
        // INTEGRATION: the sticky engine is an AUTO-mode memory only
        // (the engine that won a fallback earlier in the session). In
        // a single-engine mode the chosen engine is the ONLY engine
        // (plan §6, strict rule) — a stale sticky EXO/VLC must never
        // override the user's mpv-only (or exo/vlc-only) choice on
        // the next play().
        //
        // The winner sticks PER CHANNEL (plan §16), not for the whole
        // session: a different item starts the engine choice from
        // scratch (v1.0.4 — a VLC win on one channel used to force
        // VLC on every later channel, even one ExoPlayer plays best).
        if (currentSource?.id != source.id) stability.clearStickyEngine()
        // T-045: the previous item's session ends here (a new item
        // starts) — a clean run counts toward shrinking the buffer.
        if (currentSource?.id != source.id) endSession()
        // T-035: the route (declared manifest type, then host
        // lesson, then URL inference). T-034: a per-channel lesson
        // beats the session sticky engine — the lesson is the
        // channel's own history, the sticky is the session's.
        val host = hostOf(source.uri)
        val hostLessonFormat = lessons.hostFormat(host)
        val route = EngineRouter.routeFor(source, mode, EngineId.EXO, hostLessonFormat)
        var first = if (mode == EngineRouter.Mode.AUTO) {
            lessons.winningEngineFor(source.id)
                ?: stability.stickyEngine
                ?: route.engine
        } else {
            EngineRouter.firstEngine(source, mode, EngineId.EXO)
        }
        // T-24: a URL the coordinator excluded (its path failed
        // twice in the last 60 s / its host in the last 5 min)
        // never starts on the excluded engine again — when the
        // choice would have been ExoPlayer, start on VLC.
        if (mode == EngineRouter.Mode.AUTO && first == EngineId.EXO &&
            coordinator.isUrlExcluded(source.uri)
        ) {
            first = EngineId.VLC
        }
        currentSource = source
        currentEffectiveUri = source.uri
        effectiveIsLive = source.isLive
        snapshot = PlaybackSnapshot(
            positionMs = startPositionMs,
            wasPlaying = true,
            speed = Prefs.playbackSpeed,
            volume = currentVolumeFraction(),
            audioLanguage = snapshot.audioLanguage,
            subtitleLanguage = snapshot.subtitleLanguage
        )
        skip = SkipManager.computeSkip(source)
        introSkipped = false
        outroHandled = false
        // T-034: the ladder skips rungs this channel already proved dead.
        coordinator.start(source, first, lessons.deadRungsFor(source.id))
        // T-07: no-video tracking for this tune (reset per item).
        hasVideoTrack = false
        videoSizeSeen = false
        successReported = false
        noVideoJob?.cancel()
        noVideoJob = null
        // v1.0.7 per-tune state.
        sustainedPlayedMs = 0L
        lastPositionMs = -1L
        stallWatchdog.reset()
        blackFrameWatchdog.reset()
        lastBlackBitmap?.recycle()
        lastBlackBitmap = null
        mpvLadder.reset()
        pendingMpvStep = null
        // T-129: a manual play of a new item re-arms the failover;
        // a failover play itself (failedOverFrom == the item being
        // replaced) keeps the chain id so it cannot bounce back.
        if (failoverFrom != null && failoverFrom != currentSource?.id) {
            failoverFrom = null
        }
        frameRateMatcher?.reset()
        // T-017/T-039: arm the first-frame watchdog (one retry) —
        // the timeout is protocol-aware (9.5 s HTTP / 12 s
        // UDP-RTSP-RTP).
        firstFrameJob?.cancel()
        val ffGen = firstFrameWatchdog.arm()
        val ffTimeoutMs = StabilityManager.firstFrameTimeoutMs(source.uri)
        firstFrameJob = scope.launch {
            delay(ffTimeoutMs)
            firstFrameWatchdog.onTimeout(ffGen)?.let {
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.FirstFrameTimeout
                )
                executeStabilityAction(action)
            }
        }
        // T-042: startup diagnosis — 12 s after the tune starts,
        // still no first frame and no terminal error: OFFLINE when
        // the device has no network, NO_PICTURE otherwise. Logged
        // (and kept in lastStartupDiagnosis for the SelfTest/debug)
        // — there is no UI surface for it, so it never shows a dialog.
        startupDiagnosisJob?.cancel()
        lastStartupDiagnosis = null
        startupDiagnosisJob = scope.launch {
            delay(12_000)
            if (firstFrameWatchdog.isArmed() && currentSource?.id == source.id) {
                val diagnosis =
                    if (stability.networkClass.value == StabilityManager.NetworkClass.OFFLINE) {
                        "OFFLINE"
                    } else {
                        "NO_PICTURE"
                    }
                lastStartupDiagnosis = diagnosis
                Log.w(
                    "PlayerController",
                    "Startup diagnosis after 12s without a first frame: " +
                        "$diagnosis (item ${source.id})"
                )
            }
        }
        // T-124: a live HLS source gets a timeshift recorder (idle
        // until the user pauses live).
        timeshiftRecorder?.stop()
        timeshiftRecorder = if (source.isLive && TimeshiftRecorder.isSupported(source)) {
            TimeshiftRecorder(context, source, scope)
        } else {
            null
        }
        timeshiftPaused = false
        // v1.0.2 engine reports: fresh attempt record for this item.
        failedAttempts.clear()
        reportedHangs.clear()
        _uiState.value = _uiState.value.copy(
            title = source.title, isLive = source.isLive, engine = first,
            durationMs = 0L, positionMs = startPositionMs
        )
        // T-28: a preview starts with the minimal buffer profile
        // (2 s / 8 s / 1 s / 2 s) — the first frame arrives fast;
        // a full play keeps the network profile.
        val previewProfile = if (preview) {
            StabilityManager.BufferProfile(
                minBufferMs = 2_000,
                maxBufferMs = 8_000,
                forPlaybackMs = 1_000,
                forPlaybackAfterRebufferMs = 2_000,
                liveTargetOffsetMs = stability.bufferProfile().liveTargetOffsetMs
            )
        } else null
        val started = startEngine(first, source, startPositionMs, previewProfile)
        if (!started) {
            // v1.0.2 coord reports: the first engine never
            // activated — the coordinator is already switching (or
            // gave up). The engine fact is the ENGINE_CRASH report
            // above; this is the coordination fact.
            ErrorReporter.reportCoordEngineNotActivated(
                context, first.name.lowercase(), "start", engineChain()
            )
        }
        // A synchronous start failure already fed the coordinator
        // (onEngineStartFailed): either a fallback engine is now
        // running, or GiveUp stopped everything (engine == null).
        // Never acquire focus / wake lock / watchdog for a dead item.
        if (engine == null) return
        ensureMediaSession()
        requestAudioFocus()
        acquireWakeLock()
        // T-025: sleep timer — stop playback after N minutes.
        armSleepTimer()
        // Warm up the neighbouring channels (fast zapping, tech. 15):
        // DNS + TCP/TLS warm-up for N+1 / N-1, fire-and-forget.
        preloadNeighbours()
        stability.startWatchdog(
            isPlaying = { engine?.isPlaying() == true },
            positionMs = { engine?.currentPositionMs() ?: 0L }
        ) { onFreeze() }
        // T-053: stall watchdog — 1 s samples (buffering 20 s /
        // frozen 10 s) while the item plays.
        startStallTicker()
        // T-049: black-frame sampler — every 2 s from 3 s after
        // the first frame (started on the first VideoSize).
    }

    private fun createEngine(id: EngineId): IPlayerEngine {
        return when (id) {
            EngineId.EXO -> ExoEngine(context)
            EngineId.VLC -> VlcEngine(context)
            EngineId.MPV -> MpvEngine(context)
        }
    }

    /**
     * Returns false when the engine could not even start (native
     * library missing, invalid URI, constructor / prepare throwing).
     * A synchronous failure used to escape as an uncaught
     * UnsatisfiedLinkError / native crash and kill the whole app
     * (preview crash 2026-11-30: EXO errored on the empty URI, the
     * coordinator switched to VLC, and VlcEngine.prepare() threw
     * outside any try/catch). Now it is converted into a coordinator
     * signal (fallback to the next engine, then an honest error) and
     * the caller checks [engine] before touching audio / wake lock.
     *
     * [bufferProfileOverride] (T-28/T-09/T-10): a profile that
     * replaces the network profile for THIS engine start only
     * (preview = minimal; reprepare-without-preroll = minimal
     * for-playback). Null = the current network profile.
     */
    private fun startEngine(
        id: EngineId,
        source: PlaySource,
        positionMs: Long,
        bufferProfileOverride: StabilityManager.BufferProfile? = null
    ): Boolean {
        releaseCurrentEngine()
        currentEngineId = id
        // T-07: a new engine start resets the no-video state —
        // the new engine may deliver video where the old one
        // did not.
        hasVideoTrack = false
        videoSizeSeen = false
        noVideoJob?.cancel()
        noVideoJob = null
        // T-21: a fresh prepare rebuilds the normal profile — the
        // critical-memory shrink lasts until here, not forever.
        stability.clearMemoryPressure()
        val eng = try {
            createEngine(id)
        } catch (t: Throwable) {
            onEngineStartFailed(t)
            return false
        }
        engine = eng
        return try {
            eng.setQualityPolicy(QualityPolicy())
            // Same buffer profile for every engine (§16, tech. 9-10),
            // translated inside each engine.
            eng.setBufferProfile(bufferProfileOverride ?: stability.bufferProfile())
            // T-016: apply the mpv ladder step for this prepare (mpv only).
            pendingMpvStep?.let { eng.setMpvLadderStep(it) }
            eng.attachSurface(surfaceView)
            eng.setSpeed(snapshot.speed)
            eng.setVolume(snapshot.volume)
            _uiState.value = _uiState.value.copy(engine = id)
            _events.tryEmit(UiEvent.EngineChanged(id))
            eng.prepare(source, positionMs)
            // The prepare started: a pending mpv ladder step is
            // consumed (it applies to this prepare only).
            pendingMpvStep = null
            observeEngine(eng)
            armPrepareTimeout(source, id)
            true
        } catch (t: Throwable) {
            // The half-built engine must not linger: release it (best
            // effort) and forget it before the coordinator decides.
            try { eng.release() } catch (_: Throwable) { }
            if (engine === eng) engine = null
            onEngineStartFailed(t)
            false
        }
    }

    /** A synchronous engine-start failure is an ENGINE_CRASH signal
     *  for the coordinator (switch to the next engine, else GiveUp) —
     *  never an exception escaping to the UI thread. */
    private fun onEngineStartFailed(t: Throwable) {
        val msg = t.message ?: "Engine failed to start"
        _uiState.value = _uiState.value.copy(
            engineState = EngineState.Error(PlaybackError.ENGINE_CRASH, msg)
        )
        // T-016: an mpv start failure (before any frame) walks the
        // mpv ladder first — only when its steps run out does the
        // coordinator switch engine. Each re-prepare failure recurses
        // here and advances one more step (bounded: 7 steps).
        if (currentEngineId == EngineId.MPV && firstFrameWatchdog.isArmed()) {
            val step = mpvLadder.next()
            if (step != null && step != MpvStartLadder.Step.ENGINE_SWITCH) {
                pendingMpvStep = step
                val source = currentSource ?: return
                val stepSource = if (step == MpvStartLadder.Step.FORMAT_SWAP) {
                    val to = if (LiveLadder.formatOf(currentEffectiveUri, source.manifestType) ==
                        LiveLadder.Format.HLS
                    ) LiveLadder.Format.TS else LiveLadder.Format.HLS
                    val swapped = LiveLadder.swappedUri(currentEffectiveUri, to)
                    currentEffectiveUri = swapped
                    source.copy(uri = swapped)
                } else {
                    source.copy(uri = currentEffectiveUri)
                }
                introSkipped = false
                outroHandled = false
                // The re-prepare's own failure (if any) is handled
                // recursively — never fall through to onEngineError
                // here, or the crash would be reported twice.
                startEngine(EngineId.MPV, stepSource, snapshot.positionMs)
                return
            }
        }
        onEngineError(PlaybackError.ENGINE_CRASH, msg)
    }

    private fun observeEngine(eng: IPlayerEngine) {
        eventJob?.cancel()
        stateJob?.cancel()
        eventJob = scope.launch {
            eng.events.collect { ev ->
                when (ev) {
                    is EngineEvent.Position -> {
                        // T6 — runtime Live/VOD correction (Prysm
                        // `AdvancedVideoPlayer`): a finite, positive
                        // duration under 10 h means VOD even when
                        // the source was declared live (every M3U
                        // channel is declared live). 0 — or over
                        // 10 h — stays live.
                        val live = if (ev.durationMs > 0 &&
                            ev.durationMs < MAX_VOD_DURATION_MS
                        ) false else currentSource?.isLive == true
                        effectiveIsLive = live
                        _uiState.value = _uiState.value.copy(
                            positionMs = ev.positionMs,
                            durationMs = ev.durationMs,
                            isLive = live
                        )
                        // T-018: sustained play (position advancing
                        // while playing) — the coordinator's playedMs.
                        if (engine?.isPlaying() == true && lastPositionMs >= 0 &&
                            ev.positionMs > lastPositionMs
                        ) {
                            sustainedPlayedMs += ev.positionMs - lastPositionMs
                        }
                        lastPositionMs = ev.positionMs
                        // T-30: 60 s of healthy playback resets the
                        // coordinator's counters (a stream that
                        // played well for a minute is not "flaky").
                        if (_uiState.value.engineState is EngineState.Playing) {
                            coordinator.markHealthy()
                        }
                        checkAutoSkip(ev.positionMs)
                    }
                    is EngineEvent.Buffered -> {
                        _uiState.value = _uiState.value.copy(bufferedMs = ev.bufferedMs)
                    }
                    is EngineEvent.TracksChanged -> {
                        _uiState.value = _uiState.value.copy(
                            audioTracks = ev.audio, subtitleTracks = ev.subtitles
                        )
                        // T-07: the track list carries video but no
                        // frame arrived yet — arm the 8 s timer.
                        hasVideoTrack = ev.hasVideo
                        if (ev.hasVideo && !videoSizeSeen) armNoVideoTimer()
                        restoreTrackSelection()
                    }
                    is EngineEvent.VideoSize -> {
                        _uiState.value = _uiState.value.copy(
                            videoWidth = ev.width, videoHeight = ev.height
                        )
                        // T-07/T-30: a real frame cancels the
                        // no-video timer and reports success (the
                        // first READY/frame resets the counters).
                        videoSizeSeen = true
                        noVideoJob?.cancel()
                        noVideoJob = null
                        reportSuccessOnce()
                        onFirstFrame()
                    }
                    is EngineEvent.Error -> onEngineError(
                        ev.error, ev.message, ev.httpStatus, ev.retryAfterSec
                    )
                    is EngineEvent.Stalled -> {
                        // T-048: the stall duration reaches the
                        // coordinator (long stall / 3-in-45 s rule).
                        // T-27: a stall while data is still arriving
                        // is a slow network, not a dead engine — the
                        // coordinator waits 3 s and re-checks. Data
                        // arrival = the buffered position grew since
                        // the last stall (no engine reports it
                        // directly today — this branch is defensive
                        // until one does).
                        val buffered = _uiState.value.bufferedMs
                        val receiving = buffered > lastStallBufferedMs
                        lastStallBufferedMs = buffered
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.Stalled(
                                stalledMs = ev.stalledMs,
                                receivingData = receiving
                            )
                        )
                        executeStabilityAction(action)
                    }
                    is EngineEvent.SegmentsRefused -> {
                        // T-08: segments refused after a loaded
                        // manifest — switch with a fresh manifest.
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.SegmentsRefused
                        )
                        executeStabilityAction(action)
                    }
                    is EngineEvent.FlapDetected -> {
                        // T-09: rebuffer flapping — re-prepare
                        // without the preroll, once per item.
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.Flap
                        )
                        executeStabilityAction(action)
                    }
                    is EngineEvent.PrerollUnreachable -> {
                        // T-10: the preroll target is unreachable —
                        // same minimal re-prepare as a flap.
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.PrerollUnreachable
                        )
                        executeStabilityAction(action)
                    }
                    is EngineEvent.DeadlineMiss -> {
                        // T-29: one ResponseDeadline miss (T-01) —
                        // two in a row rejoin via the panel.
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.ResponseDeadlineMiss
                        )
                        executeStabilityAction(action)
                    }
                }
            }
        }
        scope.launch {
            var wasPlaying = false
            eng.state.collect { st ->
                _uiState.value = _uiState.value.copy(engineState = st)
                // T-047: a mid-play rebuffer (Playing -> Buffering)
                // feeds the stutter detector; the 3rd in 120 s grows
                // the learned buffer one level (next play).
                if (st is EngineState.Buffering && wasPlaying) {
                    sessionHadRebuffer = true
                    if (coordinator.noteRebuffer(
                            SystemClock.elapsedRealtime(), lastSeekAtMs
                        )
                    ) {
                        stability.recordStutter()
                    }
                }
                wasPlaying = st is EngineState.Playing
                if (st is EngineState.Error) onEngineError(st.error, st.message)
                // T-30: the first READY (Playing) reports success —
                // the coordinator's counters reset once per item.
                if (st is EngineState.Playing) reportSuccessOnce()
                if (st is EngineState.Ended) onPlaybackEnded()
            }
        }.also { stateJob = it }
    }

    /** T-30: report success to the coordinator exactly once per
     *  item (first READY or first frame). */
    private fun reportSuccessOnce() {
        if (successReported) return
        successReported = true
        coordinator.reportSuccess()
    }

    /** T-07/T-039: after the tracks announced video, still no
     *  frame = the coordinator switches engines (or gives up).
     *  The wait is protocol-aware (5.5 s HTTP / 7.5 s UDP-RTSP-RTP). */
    private fun armNoVideoTimer() {
        noVideoJob?.cancel()
        val timeoutMs = StabilityManager.noTrackTimeoutMs(currentSource?.uri ?: "")
        noVideoJob = scope.launch {
            delay(timeoutMs)
            if (hasVideoTrack && !videoSizeSeen && engine != null) {
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.NoVideo
                )
                executeStabilityAction(action)
            }
        }
    }

    private fun armPrepareTimeout(source: PlaySource, id: EngineId) {
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = scope.launch {
            delay(StabilityManager.PREPARE_TIMEOUT_MS)
            // Still preparing after the timeout = frozen engine (§7).
            // The coordinator decides (rule 4) — and coalesces it if a
            // switch is already in flight.
            if (_uiState.value.engineState is EngineState.Preparing) {
                // v1.0.2 coord reports: an action still in flight
                // after the prepare timeout means the coordinator
                // is stuck between two engines (issued but never
                // executed). DeferUntilNetwork is a deliberate
                // wait for the network, not stuck — excluded.
                coordinator.inFlightKind?.let { kind ->
                    if (kind != "DeferUntilNetwork") {
                        ErrorReporter.reportCoordStuck(
                            context, id.name.lowercase(), kind,
                            "prepare-timeout"
                        )
                    }
                }
                // v1.0.2 engine reports: a hung engine (still
                // preparing after the 20 s timeout) is a coordination
                // failure too — report it before the coordinator
                // decides (retry/switch/give-up).
                reportHangIfNew(id, "prepare-timeout")
                val action = coordinator.onSignal(
                    StabilityCoordinator.Signal.PrepareTimeout
                )
                executeStabilityAction(action)
            }
        }
    }

    // ------------------------------------------------------------------
    // Auto intro/outro skip + auto next episode (prototype §8.6)
    // ------------------------------------------------------------------

    private fun checkAutoSkip(positionMs: Long) {
        val s = skip ?: return
        val source = currentSource ?: return
        if (!introSkipped && Prefs.skipIntro && SkipManager.inIntro(positionMs, s)) {
            val end = s.introEndMs ?: return
            introSkipped = true
            engine?.seekTo(end)
            _events.tryEmit(
                UiEvent.SkipNotice(
                    if (s.fromChapters) context.getString(
                        com.zenotv.app.R.string.intro_skipped
                    ) else context.getString(
                        com.zenotv.app.R.string.intro_skipped_source
                    )
                )
            )
        }
        if (!outroHandled && Prefs.skipOutro && SkipManager.inOutro(positionMs, s)) {
            outroHandled = true
            if (source.seriesId != null && Prefs.autoNextEpisode) {
                // T-138: the still-watching gate also applies to
                // the outro auto-advance.
                if (!shouldAutoAdvance()) return
                _events.tryEmit(
                    UiEvent.SkipNotice(
                        context.getString(com.zenotv.app.R.string.outro_next_auto)
                    )
                )
                scope.launch {
                    delay(1500)
                    onRequestNextEpisode?.invoke()
                    _events.tryEmit(UiEvent.RequestNextEpisode)
                }
            } else {
                _events.tryEmit(
                    UiEvent.SkipNotice(
                        if (s.fromChapters) context.getString(
                            com.zenotv.app.R.string.outro_skipped
                        ) else context.getString(
                            com.zenotv.app.R.string.outro_skipped_source
                        )
                    )
                )
                engine?.seekTo(engine?.durationMs() ?: positionMs)
            }
        }
    }

    private fun onPlaybackEnded() {
        val source = currentSource
        if (source?.seriesId != null && Prefs.autoNextEpisode) {
            // T-138: after 3 consecutive episodes the player
            // pauses and asks "Still watching?" instead of
            // advancing on its own.
            if (!shouldAutoAdvance()) return
            _events.tryEmit(
                UiEvent.SkipNotice(
                    context.getString(com.zenotv.app.R.string.episode_done_next)
                )
            )
            scope.launch {
                delay(1200)
                onRequestNextEpisode?.invoke()
                _events.tryEmit(UiEvent.RequestNextEpisode)
            }
        } else if (effectiveIsLive) {
            // A clean EOF on a LIVE stream is not the end — the live
            // edge moved (plan §7 tech 42): re-prepare the current
            // engine at the edge, silently. Guarded so an
            // instantly-ending source cannot spin the reset forever
            // (v1.0.4). A stopped player (engine == null) ends
            // normally instead of reviving.
            val now = System.currentTimeMillis()
            val eng = engine
            if (eng != null && now - lastLiveEdgeResetAt >= 5_000) {
                lastLiveEdgeResetAt = now
                scope.launch {
                    try {
                        // source is a nullable local val here (the
                        // series check above does not prove it non-null);
                        // a null source means there is nothing to
                        // re-prepare — skip silently instead of crashing.
                        source?.let { eng.prepare(it, 0L) }
                    } catch (t: Throwable) {
                        onEngineError(
                            PlaybackError.ENGINE_CRASH,
                            t.message ?: "Engine failed on live reset"
                        )
                    }
                }
            } else {
                onEnded?.invoke()
                _events.tryEmit(UiEvent.Ended)
            }
        } else {
            onEnded?.invoke()
            _events.tryEmit(UiEvent.Ended)
        }
    }

    // ------------------------------------------------------------------
    // Errors, fallback, recovery (plan §7, §16)
    // ------------------------------------------------------------------

    private fun onFreeze() {
        // v1.0.2 engine reports: a watchdog freeze is an engine
        // hang — report it (once per engine per item) before the
        // coordinator decides.
        reportHangIfNew(currentEngineId, "watchdog-freeze")
        // Watchdog freeze -> the coordinator decides (rule 4: a frozen
        // engine is never retried on itself). The old one-shot flag is
        // gone: a freeze that persists after a recovery escalates
        // through the coordinator instead of being ignored.
        val action = coordinator.onSignal(StabilityCoordinator.Signal.Freeze)
        executeStabilityAction(action)
    }

    /**
     * T-02/T-03/T-13: the HTTP status (+ Retry-After) and the
     * bytes/bitrate pulled since prepare travel to the
     * coordinator with the error — the 429 / 458 / slow-connection
     * decisions read them. VLC/mpv cannot expose an HTTP status,
     * so their errors stay plain (null / -1).
     */
    private fun onEngineError(
        error: PlaybackError,
        message: String,
        httpStatus: Int? = null,
        retryAfterSec: Long? = null
    ) {
        // v1.0.2 engine reports: record the FIRST failure of each
        // engine for this item (dedup: the same failure arrives
        // twice — engine event AND engine state — and silent
        // retries re-fail the same engine). Only the error CLASS
        // is reported, never `message`: engine messages can
        // contain the stream URL.
        if (failedAttempts.none { it.first == currentEngineId }) {
            failedAttempts += currentEngineId to error
            ErrorReporter.reportEngineFailure(
                context, currentEngineId.name.lowercase(), error.name,
                failedAttempts.size, engineChain()
            )
        }
        // T-034: a format failure teaches the ladder (never for
        // account problems — 458/429/403 are not a wrong format).
        val kind = PlaybackIssue.classify(error, message, effectiveIsLive)
        if (kind == PlaybackIssue.Kind.FORMAT && !PlaybackIssue.isAccountProblem(kind)) {
            val source = currentSource
            if (source != null) {
                val format = LiveLadder.formatOf(currentEffectiveUri, source.manifestType)
                lessons.recordDeadRung(
                    source.id, LiveLadder.Rung(currentEngineId, format),
                    SystemClock.elapsedRealtime()
                )
                persistLesson(source.id)
            }
        }
        // EVERY stability decision goes through the coordinator (§34).
        // The same failure arrives twice (engine event AND engine
        // state) — the coordinator coalesces the second copy into the
        // in-flight action, so the retry budget is never counted twice.
        val eng = engine
        val action = coordinator.onSignal(
            StabilityCoordinator.Signal.EngineError(
                error = error,
                message = message,
                playedMs = sustainedPlayedMs,
                httpStatus = httpStatus,
                retryAfterSec = retryAfterSec,
                bytesPulled = eng?.bytesPulledSincePrepare() ?: -1L,
                avgBps = eng?.avgBpsSincePrepare() ?: -1L
            )
        )
        executeStabilityAction(action)
    }

    /** First frame of this tune: the watchdog is disarmed, the
     *  tune counts as a success (cooldowns clear), the winning
     *  engine/format is remembered (T-034), the display rate is
     *  matched (T-126) and the black-frame sampler starts (T-049). */
    private fun onFirstFrame() {
        val wasArmed = firstFrameWatchdog.isArmed()
        firstFrameWatchdog.onFirstFrame()
        firstFrameJob?.cancel()
        // T-042: a first frame answers the startup diagnosis.
        startupDiagnosisJob?.cancel()
        if (!wasArmed) return
        val source = currentSource ?: return
        coordinator.reportSuccess(source.id)
        val format = LiveLadder.formatOf(currentEffectiveUri, source.manifestType)
        lessons.recordWin(
            source.id, currentEngineId, format, SystemClock.elapsedRealtime()
        )
        persistLesson(source.id)
        // A `.ts` URL that played as HLS teaches the host (T-035).
        if (engine?.hlsFallbackUsed == true) {
            val host = hostOf(source.uri)
            lessons.recordHostFormat(
                host, LiveLadder.Format.HLS, SystemClock.elapsedRealtime()
            )
            persistLesson(ChannelLessons.HOST_PREFIX + host)
        }
        frameRateMatcher?.match(engine?.videoFrameRate() ?: -1f)
        startBlackFrameSampler()
    }

    /** Persist one lesson row (best-effort, never blocks playback). */
    private fun persistLesson(key: String) {
        val lesson = lessons.lessonFor(key) ?: return
        scope.launch(Dispatchers.IO) {
            try {
                AppDatabase.get(context).engineLessonDao().upsert(
                    com.zenotv.app.data.EngineLessonEntity(
                        key = lesson.key,
                        winningEngine = lesson.winningEngine?.name,
                        winningFormat = lesson.winningFormat?.name,
                        deadRungs = lesson.deadRungs.joinToString(",") {
                            "${it.engine.name}_${it.format.name}"
                        },
                        updatedAt = lesson.updatedAtMs
                    )
                )
            } catch (_: Exception) {
            }
        }
    }

    /**
     * The ONE place that executes stability actions. The coordinator
     * decides; this function only carries the decision out (engine
     * lifecycle, snapshot, UI events). The position is read live at
     * execution time — never frozen into the decision.
     */
    private fun executeStabilityAction(action: StabilityCoordinator.Action) {
        val source = currentSource ?: return
        when (action) {
            is StabilityCoordinator.Action.RetrySameEngine -> {
                // v1.0.2 (coach's order — «تعذر التشغيل» showed
                // instantly): recovery is in progress, so the UI
                // state goes back to Preparing — the screens show
                // « Chargement… », never « Lecture impossible ».
                // That message is final-only: it is emitted by
                // GiveUp, after every real attempt has failed.
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.Preparing
                )
                scope.launch {
                    delay(action.backoffMs)
                    // The user may have acted meanwhile — a dead token
                    // means the retry is dropped (rule 1).
                    if (!coordinator.isCurrent(action.token)) return@launch
                    // A live retry restarts AT THE EDGE (v1.0.4): the
                    // old code retried at the current (stale) position
                    // and hit BEHIND_LIVE_WINDOW again. The coordinator
                    // computes atLiveEdge; the controller honours it.
                    val pos = if (action.atLiveEdge) 0L
                    else engine?.currentPositionMs() ?: snapshot.positionMs
                    // Rule 10: a recovery re-prepare re-arms auto-skip.
                    introSkipped = false
                    outroHandled = false
                    // Resolve BEFORE the re-prepare: a throwing
                    // prepare() used to leave this token in-flight
                    // forever (every later signal coalesced to None)
                    // AND escape the coroutine uncaught (crash).
                    coordinator.resolveAction(action.token)
                    val eng = engine
                    if (eng == null) {
                        // v1.0.2 coord reports: a retry with no
                        // engine at all — nothing is (re)playing,
                        // the item would sit in Preparing until the
                        // prepare timeout. The coordinator must know.
                        ErrorReporter.reportCoordEngineNotActivated(
                            context, currentEngineId.name.lowercase(),
                            "retry", engineChain()
                        )
                    } else try {
                        // T-015: the format-swapped URI becomes the
                        // effective URI for this tune.
                        val src = if (action.uriOverride != null) {
                            currentEffectiveUri = action.uriOverride
                            source.copy(uri = action.uriOverride)
                        } else {
                            source.copy(uri = currentEffectiveUri)
                        }
                        // T-057: decoder fallback on the retry build only.
                        if (action.decoderFallback) {
                            eng.setDecoderFallbackForNextBuild(true)
                        }
                        eng.prepare(src, pos)
                    } catch (t: Throwable) {
                        onEngineError(
                            PlaybackError.ENGINE_CRASH,
                            t.message ?: "Engine failed on retry"
                        )
                    }
                }
            }
            is StabilityCoordinator.Action.ResyncLiveEdge -> {
                // T-018: back to the live edge on the same engine
                // (no switch, no backoff).
                coordinator.resolveAction(action.token)
                val eng = engine ?: return
                introSkipped = false
                outroHandled = false
                try {
                    eng.prepare(source.copy(uri = currentEffectiveUri), 0L)
                } catch (t: Throwable) {
                    onEngineError(
                        PlaybackError.ENGINE_CRASH,
                        t.message ?: "Engine failed on resync"
                    )
                }
            }
            is StabilityCoordinator.Action.SwitchEngine -> {
                // T-29: rejoin via the panel — re-read the channel
                // address from the database BEFORE preparing the
                // new engine (a stale URL in memory is never
                // retried). The database read is suspending, so a
                // rejoin switch runs in a coroutine; a plain switch
                // stays synchronous. Falls back to the in-memory
                // source when the database has no fresh row.
                if (action.rejoinViaPanel) {
                    scope.launch {
                        val fresh = rejoinSource(source) ?: source
                        // The user may have zapped meanwhile — a
                        // dead token means the switch is dropped.
                        if (!coordinator.isCurrent(action.token)) {
                            coordinator.resolveAction(action.token)
                            return@launch
                        }
                        doSwitch(action, fresh)
                    }
                } else {
                    doSwitch(action, source)
                }
            }
            is StabilityCoordinator.Action.RebuildDecoderSurface -> {
                // T-06 rung 2: full release + a new engine of the
                // SAME type, re-attached to the same SurfaceView
                // (the UI owns the SurfaceView — the engine
                // re-bind after a full release is what clears the
                // frozen decoder state on MTK). startEngine does
                // the release + re-attach.
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.Preparing
                )
                val pos = engine?.currentPositionMs() ?: snapshot.positionMs
                coordinator.resolveAction(action.token)
                introSkipped = false
                outroHandled = false
                if (!startEngine(currentEngineId, source, pos)) {
                    ErrorReporter.reportCoordEngineNotActivated(
                        context, currentEngineId.name.lowercase(),
                        "rebuild", engineChain()
                    )
                }
            }
            is StabilityCoordinator.Action.ReprepareWithoutPreroll -> {
                // T-09/T-10: re-prepare the same engine with the
                // preroll dropped (minimal buffer-for-playback),
                // once per item. The position is read live.
                _uiState.value = _uiState.value.copy(
                    engineState = EngineState.Preparing
                )
                scope.launch {
                    delay(action.backoffMs)
                    if (!coordinator.isCurrent(action.token)) return@launch
                    val pos = if (effectiveIsLive) 0L
                    else engine?.currentPositionMs() ?: snapshot.positionMs
                    introSkipped = false
                    outroHandled = false
                    coordinator.resolveAction(action.token)
                    val eng = engine
                    if (eng == null) {
                        ErrorReporter.reportCoordEngineNotActivated(
                            context, currentEngineId.name.lowercase(),
                            "no-preroll", engineChain()
                        )
                    } else {
                        // Minimal profile: the same numbers as the
                        // T-28 preview (2 s / 8 s / 1 s / 2 s).
                        val minimal = StabilityManager.BufferProfile(
                            minBufferMs = 2_000,
                            maxBufferMs = 8_000,
                            forPlaybackMs = 1_000,
                            forPlaybackAfterRebufferMs = 2_000,
                            liveTargetOffsetMs = stability.bufferProfile()
                                .liveTargetOffsetMs
                        )
                        try {
                            eng.setBufferProfile(minimal)
                            eng.prepare(source, pos)
                        } catch (t: Throwable) {
                            onEngineError(
                                PlaybackError.ENGINE_CRASH,
                                t.message ?: "Engine failed on no-preroll reprepare"
                            )
                        }
                    }
                }
            }
            is StabilityCoordinator.Action.Wait -> {
                // T-27: data is arriving — wait, then re-check
                // progress before escalating. The check reads the
                // buffered position live; growth cancels the
                // escalation, a stall escalates through the
                // coordinator.
                scope.launch {
                    val before = _uiState.value.bufferedMs
                    delay(action.waitMs)
                    if (!coordinator.isCurrent(action.token)) return@launch
                    coordinator.resolveAction(action.token)
                    if (_uiState.value.bufferedMs <= before) {
                        val next = coordinator.onSignal(
                            StabilityCoordinator.Signal.Stalled(
                                receivingData = false
                            )
                        )
                        executeStabilityAction(next)
                    }
                }
            }
            is StabilityCoordinator.Action.DeferUntilNetwork -> {
                // Nothing to do — the retry fires when the network
                // returns (NetworkClassChanged signal, rule 5).
            }
            is StabilityCoordinator.Action.GiveUp -> {
                coordinator.resolveAction(action.token)
                // T-129: fail over to an alternate source for the
                // same channel (same title, another list/URI), once
                // per item — before giving up for good. T-127: the
                // alternates are race-probed first; the first host
                // that answers wins, and only when none answers
                // does the give-up below run.
                if (failoverFrom != source.id) {
                    val alts = findAlternateSources(source)
                    if (alts.isNotEmpty()) {
                        scope.launch {
                            val winnerUri = MultiHostProbe.raceFirstAlive(
                                alts.map { it.uri },
                                alts.firstOrNull()?.headers ?: emptyMap()
                            )
                            val winner = winnerUri?.let { uri ->
                                alts.firstOrNull { it.uri == uri }
                            }
                            if (winner != null) {
                                failoverFrom = source.id
                                _events.tryEmit(
                                    UiEvent.Toast(
                                        context.getString(
                                            com.zenotv.app.R.string.failover_source
                                        )
                                    )
                                )
                                play(winner)
                            } else {
                                giveUp(action, source)
                            }
                        }
                        return
                    }
                }
                giveUp(action, source)
            }
            is StabilityCoordinator.Action.None -> {
                // Coalesced duplicate, user won, or nothing to do.
            }
        }
    }

    /** The GiveUp tail: report + stop + the error dialog. Split out
     *  of [executeStabilityAction] so the T-127 probe can reach it
     *  asynchronously (no winner → give up). */
    private fun giveUp(
        action: StabilityCoordinator.Action.GiveUp,
        source: PlaySource
    ) {
        // v1.0.2 engine reports: the full chain — which
        // engine died where (incl. a switch that died on
        // start: its ENGINE_CRASH is already in the chain).
        // Sent once per item, technical only (no title/URL).
        ErrorReporter.reportEngineGiveUp(
            context, engineChain(), failedAttempts.size,
            source.isLive, coordinator.singleEngineMode
        )
        stop()
        // Single-engine mode: the exact message is
        // «Lecture impossible» (plan §6) — no switch was
        // ever attempted. Auto mode: R.string.error_play,
        // which the spec also fixes to «Lecture impossible».
        // T-13/T-26/T-04: a displayKey selects a specific
        // message instead (slow connection / decoders busy /
        // tune timeout -> the generic message).
        val text = when (action.displayKey) {
            "slow_connection" -> context.getString(
                com.zenotv.app.R.string.error_slow_connection
            )
            "decoder_busy" -> context.getString(
                com.zenotv.app.R.string.error_decoder_busy
            )
            else -> if (coordinator.singleEngineMode) {
                context.getString(
                    com.zenotv.app.R.string.single_engine_failure
                )
            } else {
                context.getString(com.zenotv.app.R.string.error_play)
            }
        }
        _events.tryEmit(UiEvent.Error(text))
    }

    /** Executes a [StabilityCoordinator.Action.SwitchEngine] —
     *  shared by the synchronous switch and the T-29 rejoin
     *  switch (which awaited the database first). */
    private fun doSwitch(
        action: StabilityCoordinator.Action.SwitchEngine,
        source: PlaySource
    ) {
        // Same rule as the retry above: a switch is a real
        // new attempt, not a failure — the UI shows
        // « Chargement… » while the next engine prepares.
        _uiState.value = _uiState.value.copy(
            engineState = EngineState.Preparing
        )
        // A live switch restarts AT THE EDGE (v1.0.4 — same
        // rule as the retry above); the snapshot follows so a
        // later retry/switch starts from the edge too.
        val switchPos = if (action.atLiveEdge) 0L
        else engine?.currentPositionMs() ?: snapshot.positionMs
        snapshot = snapshot.copy(
            positionMs = switchPos,
            wasPlaying = true
        )
        // A rejoin switch carries a FRESH source (new URL +
        // headers from the database) — it becomes the current
        // source so later retries use it too.
        currentSource = source
        stability.markEngineWin(action.next)
        introSkipped = false
        outroHandled = false
        // Resolve BEFORE startEngine for the same reason: a
        // synchronous start failure must be able to feed the
        // coordinator (next switch, or GiveUp) instead of
        // being swallowed as a coalesced duplicate.
        coordinator.resolveAction(action.token)
        val fromEngine = currentEngineId
        // T-015: the format-swapped URI becomes the effective URI.
        val effSource = if (action.uriOverride != null) {
            currentEffectiveUri = action.uriOverride
            source.copy(uri = action.uriOverride)
        } else {
            source.copy(uri = currentEffectiveUri)
        }
        if (!startEngine(action.next, effSource, snapshot.positionMs)) {
            // v1.0.2 coord reports: the switch itself
            // failed — the target engine never activated
            // (its ENGINE_CRASH is the engine fact, already
            // reported; this is the coordination fact).
            ErrorReporter.reportCoordSwitchFailed(
                context, fromEngine.name.lowercase(),
                action.next.name.lowercase(), engineChain()
            )
            // onEngineStartFailed already fed the coordinator:
            // either the next engine is running now, or
            // GiveUp stopped everything. Nothing more to do.
        }
    }

    /**
     * T-29 — rejoin via the panel: re-read the item from the
     * database (channel / movie / episode / series, in that
     * order) and rebuild a fresh [PlaySource] from the stored
     * row — URL + per-item headers — so a switch after two
     * deadline misses never retries a stale in-memory URL.
     * Returns null when the item is no longer in the database
     * (caller keeps the in-memory source). Runs on IO; never
     * throws (a database failure is not a playback failure).
     *
     * Honest scope: "via the panel" = re-read from the local
     * database, not re-download the playlist from the server.
     */
    private suspend fun rejoinSource(source: PlaySource): PlaySource? {
        return try {
            val catalog = AppDatabase.get(context).catalogDao()
            val channel = catalog.channelById(source.id)
            if (channel != null) {
                return source.copy(
                    uri = channel.sourceUrl,
                    headers = M3uParser.decodeHeaders(channel.headersJson),
                    title = channel.name,
                    channelNumber = channel.channelNumber
                )
            }
            val movie = catalog.movieById(source.id)
            if (movie != null) {
                return source.copy(
                    uri = movie.sourceUrl,
                    headers = M3uParser.decodeHeaders(movie.headersJson),
                    title = movie.title
                )
            }
            val episode = catalog.episodeById(source.id)
            if (episode != null) {
                return source.copy(
                    uri = episode.sourceUrl,
                    headers = M3uParser.decodeHeaders(episode.headersJson),
                    title = episode.title
                )
            }
            val series = catalog.seriesById(source.id)
            val seriesUrl = series?.sourceUrl
            if (seriesUrl != null) {
                return source.copy(uri = seriesUrl, title = series.title)
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun restoreTrackSelection() {
        // Audio and subtitles restore INDEPENDENTLY (v1.0.4): the
        // old code returned early when no audio language was saved,
        // silently skipping the subtitle restore too.
        val audioLang = snapshot.audioLanguage
        if (audioLang != null) {
            val match = _uiState.value.audioTracks.firstOrNull { it.language == audioLang }
            match?.let { engine?.selectAudioTrack(it.id) }
        }
        val subLang = snapshot.subtitleLanguage
        if (subLang != null) {
            val sub = _uiState.value.subtitleTracks.firstOrNull { it.language == subLang }
            sub?.let { engine?.selectSubtitleTrack(it.id) }
        }
    }

    // ------------------------------------------------------------------
    // Transport (called by the UI and by MediaSession callbacks)
    // ------------------------------------------------------------------

    fun togglePlayPause() {
        // T-138: user interaction = still watching — reset the
        // consecutive-episode counter.
        consecutiveEpisodes = 0
        if (engine?.isPlaying() == true) pause() else playResume()
    }

    fun playResume() {
        // T-124: resuming paused live TV plays the recorded buffer
        // from the pause point (when timeshift is active).
        if (timeshiftPaused) {
            resumeTimeshift()
            return
        }
        engine?.play()
        requestAudioFocus()
        acquireWakeLock()
    }

    fun pause() {
        // Manual pause beats any pending automatic action (rule 1).
        coordinator.onSignal(StabilityCoordinator.Signal.UserPause)
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = false
        )
        // T-124: pausing live starts the timeshift recording so the
        // pause point is kept (the buffer keeps growing while paused).
        val rec = timeshiftRecorder
        if (effectiveIsLive && rec != null && !timeshiftPaused) {
            rec.start()
            rec.markPausePoint()
            timeshiftPaused = true
        }
        try { engine?.pause() } catch (_: Throwable) { }
    }

    fun seekTo(positionMs: Long) {
        // Manual seek beats any pending automatic action (rule 1).
        // T-047: stamp the seek — rebuffers within 4 s after it are
        // ignored by the stutter detector.
        lastSeekAtMs = SystemClock.elapsedRealtime()
        coordinator.onSignal(StabilityCoordinator.Signal.UserSeek)
        engine?.seekTo(positionMs)
        introSkipped = true // manual seek cancels the intro jump
    }

    fun seekBy(deltaMs: Long) {
        val pos = (engine?.currentPositionMs() ?: 0L) + deltaMs
        seekTo(pos.coerceAtLeast(0L))
    }

    fun setSpeed(speed: Float) {
        // Contract range 0.25x–4x, pitch-corrected in every engine.
        val clamped = speed.coerceIn(0.25f, 4f)
        Prefs.playbackSpeed = clamped
        snapshot = snapshot.copy(speed = clamped)
        engine?.setSpeed(clamped)
        _uiState.value = _uiState.value.copy(speed = clamped)
    }

    /**
     * Volume 0..2.0 (0..200%). Same rule as Zeno Play: 0..100% moves the
     * device STREAM_MUSIC volume; 100..200% keeps the device at max and
     * adds the extra gain inside the app (ExoPlayer gain stage / VLC
     * 200% volume). The slider therefore moves the device volume and
     * the device buttons move the slider (two-way sync).
     *
     * T-022: the boost is gated on the Volume Boost setting — off
     * means the device volume only (cap 100%); on means up to the
     * configured ceiling (100–200%).
     */
    fun setVolumeFraction(fraction: Float) {
        val cap = if (Prefs.volumeBoost) {
            (Prefs.volumeBoostMaxPercent / 100f).coerceIn(1f, 2f)
        } else {
            1f
        }
        val f = fraction.coerceIn(0f, cap)
        snapshot = snapshot.copy(volume = f)
        engine?.setVolume(f)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC, (minOf(f, 1f) * max.toFloat()).toInt(), 0
        )
        _uiState.value = _uiState.value.copy(volume = f)
    }

    fun currentVolumeFraction(): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 1f
        return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max.toFloat()
    }

    fun selectAudioTrack(id: String?) {
        engine?.selectAudioTrack(id)
        val lang = _uiState.value.audioTracks.firstOrNull { it.id == id }?.language
        snapshot = snapshot.copy(audioTrackId = id, audioLanguage = lang)
        _uiState.value = _uiState.value.copy(audioTrackId = id)
    }

    fun selectSubtitleTrack(id: String?) {
        engine?.selectSubtitleTrack(id)
        val lang = _uiState.value.subtitleTracks.firstOrNull { it.id == id }?.language
        snapshot = snapshot.copy(subtitleTrackId = id, subtitleLanguage = lang)
        _uiState.value = _uiState.value.copy(subtitleTrackId = id)
    }

    fun switchEngine(id: EngineId) {
        val source = currentSource ?: return
        if (id == currentEngineId) return
        // Manual switch beats any pending automatic action (rule 1)
        // and resets the once-per-item automatic budget.
        coordinator.onSignal(StabilityCoordinator.Signal.UserSwitchEngine)
        coordinator.setCurrentEngine(id)
        snapshot = snapshot.copy(
            positionMs = engine?.currentPositionMs() ?: snapshot.positionMs,
            wasPlaying = engine?.isPlaying() == true
        )
        // startEngine already fed the coordinator on failure
        // (onEngineStartFailed): either a fallback engine is running
        // now, or GiveUp stopped everything. Never toast « engine
        // switched » for an engine that is not running.
        if (!startEngine(id, source, snapshot.positionMs)) return
        _events.tryEmit(
            UiEvent.Toast(
                context.getString(
                    com.zenotv.app.R.string.engine_switched,
                    when (id) {
                        EngineId.EXO -> "ExoPlayer"
                        EngineId.VLC -> "VLC"
                        EngineId.MPV -> "mpv"
                    }
                )
            )
        )
    }

    // ------------------------------------------------------------------
    // Zapping — channel list, previous channel, digits 0-9 (plan §36)
    // ------------------------------------------------------------------

    /**
     * The UI hands over the channel list it is browsing (visible
     * channels only — hidden channels never appear here, so zapping
     * skips them by construction). The index of [source] is
     * remembered so N+1 / N-1 work from the channel playing.
     * Call again whenever the list changes (filter, reload).
     */
    fun setChannelList(channels: List<PlaySource>, current: PlaySource? = null) {
        channelList = channels
        channelIndex = current?.let { c ->
            channels.indexOfFirst { it.id == c.id }
        } ?: -1
    }

    /**
     * Seed the CH PREV history from outside the controller (the Live
     * TV preview plays through [play], not [zapTo], so a fresh player
     * would otherwise start with an empty history). The UI calls this
     * with the session's previous channel when it hands over the
     * channel list. Passing null clears the history.
     */
    fun setPreviousChannel(source: PlaySource?) {
        previousChannel = source
    }

    /** Play [source] as a zap: remembers the previous channel first. */
    private fun zapTo(source: PlaySource) {
        // T-138: a manual zap = still watching.
        consecutiveEpisodes = 0
        val current = currentSource
        if (current != null && current.id != source.id) {
            previousChannel = current
        }
        channelIndex = channelList.indexOfFirst { it.id == source.id }
        play(source)
        _events.tryEmit(UiEvent.ChannelChanged(source))
    }

    /** Next channel in the list (wraps around). */
    fun zapToNext() {
        if (channelList.isEmpty()) return
        val next = channelList[(channelIndex + 1).mod(channelList.size)]
        zapTo(next)
    }

    /** Previous channel in the list (wraps around). */
    fun zapToPrevious() {
        if (channelList.isEmpty()) return
        val prev = channelList[(channelIndex - 1).mod(channelList.size)]
        zapTo(prev)
    }

    /** Back to the channel playing before the current one (CH PREV).
     *  Returns false when there is no previous channel yet, so the
     *  UI can fall back to its session history. */
    fun playPreviousChannel(): Boolean {
        val prev = previousChannel ?: return false
        val current = currentSource
        previousChannel = current
        channelIndex = channelList.indexOfFirst { it.id == prev.id }
        play(prev)
        _events.tryEmit(UiEvent.ChannelChanged(prev))
        return true
    }

    /** Zap to a channel by its number (0-9 digit keys on the remote).
     *  Digits accumulate for 1.5 s ("1" then "2" = channel 12), then
     *  the buffered number is committed. No match = nothing happens
     *  (no error toast — a wrong digit is not a playback failure). */
    fun pressDigit(digit: Int) {
        if (digit !in 0..9) return
        digitBuffer += digit.toString()
        digitJob?.cancel()
        digitJob = scope.launch {
            delay(1500)
            val number = digitBuffer.toIntOrNull()
            digitBuffer = ""
            if (number == null) return@launch
            val target = channelList.firstOrNull { channel ->
                channelNumberOf(channel) == number
            } ?: return@launch
            zapTo(target)
        }
    }

    /** The channel number used by [pressDigit]: the number carried
     *  by the source, else the digits in its id, else list position. */
    private fun channelNumberOf(channel: PlaySource): Int {
        channel.channelNumber?.let { return it }
        val digits = channel.id.filter { it.isDigit() }
        return digits.toIntOrNull() ?: (channelList.indexOf(channel) + 1)
    }

    /**
     * Real neighbour preload (ChannelPreloader — manifest +
     * first 1–3 segments, technique 15): the old ranged-GET
     * warm-up is retired. Gates live inside the preloader
     * (FAST/LTE only, low-RAM shrinks to one segment); the
     * coordinator must not be busy (a recovery in flight wins
     * over a warm-up). Any new zap cancels the in-flight
     * preload (see [play]).
     */
    private fun preloadNeighbours() {
        if (channelList.isEmpty() || channelIndex < 0) return
        val next = channelList.getOrNull((channelIndex + 1).mod(channelList.size))
        val prev = channelList.getOrNull((channelIndex - 1).mod(channelList.size))
        stability.preload(listOfNotNull(next?.uri, prev?.uri))
        // T-044: socket-only preconnect to both neighbours (opt-in).
        next?.uri?.let { zapPreconnect(it) }
        prev?.uri?.let { zapPreconnect(it) }
        if (coordinator.isBusy()) return
        preloader.preloadNeighbors(
            channelList, channelIndex,
            stability.networkClass.value, stability.isLowRam()
        )
    }

    /**
     * Preload the neighbours of the channel the user just
     * selected (Live TV selection change) — the same gates as
     * [preloadNeighbours], keyed on the selected index rather
     * than the playing one.
     */
    fun preloadForSelection(index: Int) {
        if (channelList.isEmpty() || index < 0) return
        if (coordinator.isBusy()) return
        preloader.preloadNeighbors(
            channelList, index,
            stability.networkClass.value, stability.isLowRam()
        )
    }

    fun stop() {
        prepareTimeoutJob?.cancel()
        eventJob?.cancel()
        stateJob?.cancel()
        firstFrameJob?.cancel()
        startupDiagnosisJob?.cancel()
        stallTickerJob?.cancel()
        blackFrameJob?.cancel()
        sleepTimerJob?.cancel()
        lastBlackBitmap?.recycle()
        lastBlackBitmap = null
        timeshiftRecorder?.stop()
        timeshiftRecorder = null
        timeshiftPaused = false
        // T-045: the session ends here — a clean run counts toward
        // shrinking the learned buffer.
        endSession()
        noVideoJob?.cancel()
        noVideoJob = null
        preloader.cancel()
        stability.cancelWatchdog()
        coordinator.stop()
        releaseCurrentEngine()
        abandonAudioFocus()
        releaseWakeLock()
        // The current item is gone (v1.0.4): switchEngine() used to
        // read it after stop() and revive a stopped playback.
        currentSource = null
        effectiveIsLive = false
        _uiState.value = _uiState.value.copy(engineState = EngineState.Idle)
    }

    // ------------------------------------------------------------------
    // v1.0.7 helpers: warm-up, watchdogs, timeshift, failover
    // ------------------------------------------------------------------

    /** T-045: end of one play session — a clean run (>= 120 s of
     *  sustained play with no rebuffer at all) counts toward
     *  shrinking the learned buffer (5 in a row → one level down).
     *  Called when the item changes (play of a new item) and on
     *  stop(); engine switches inside one item do not end it. */
    private fun endSession() {
        val played = sustainedPlayedMs
        val clean = played >= StabilityManager.CLEAN_RUN_MIN_MS && !sessionHadRebuffer
        sustainedPlayedMs = 0L
        sessionHadRebuffer = false
        if (clean) stability.recordCleanRun(played)
    }

    private fun hostOf(uri: String): String = try {
        java.net.URI(uri).host?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** T-044: socket-only preconnect to a neighbour's host (max 2 s,
     *  silent failure). Opt-in ([Prefs.zapPreconnect], off by default). */
    private fun zapPreconnect(uri: String) {
        if (!Prefs.zapPreconnect) return
        scope.launch(Dispatchers.IO) {
            try {
                val u = java.net.URI(uri)
                val host = u.host ?: return@launch
                val port = if (u.port > 0) u.port
                else if (u.scheme == "https") 443 else 80
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(host, port), 2000)
                }
            } catch (_: Exception) {
            }
        }
    }

    /** T-025: sleep timer — stop playback after N minutes. */
    private fun armSleepTimer() {
        sleepTimerJob?.cancel()
        val minutes = Prefs.sleepTimerMinutes
        if (minutes <= 0) return
        sleepTimerJob = scope.launch {
            delay(minutes * 60_000L)
            stop()
            _events.tryEmit(
                UiEvent.Toast(
                    context.getString(com.zenotv.app.R.string.sleep_timer_done)
                )
            )
        }
    }

    /** T-053: stall watchdog — 1 s samples (buffering 20 s / frozen
     *  10 s) while the item plays; a stall feeds the coordinator. */
    private fun startStallTicker() {
        stallTickerJob?.cancel()
        stallTickerJob = scope.launch {
            while (true) {
                delay(1000)
                val eng = engine ?: continue
                if (currentSource == null) continue
                val buffering =
                    _uiState.value.engineState is EngineState.Buffering
                when (stallWatchdog.sample(buffering, eng.currentPositionMs(), eng.isPlaying())) {
                    StallWatchdog.Verdict.OK -> Unit
                    else -> {
                        val action = coordinator.onSignal(
                            StabilityCoordinator.Signal.Stalled(
                                StallWatchdog.BUFFERING_LIMIT_S * 1000L
                            )
                        )
                        executeStabilityAction(action)
                    }
                }
            }
        }
    }

    /** T-049: black-frame sampler — every 2 s from 3 s after the
     *  first frame (PixelCopy, API 26+). */
    private fun startBlackFrameSampler() {
        blackFrameJob?.cancel()
        if (Build.VERSION.SDK_INT < 26) return
        blackFrameJob = scope.launch {
            delay(3000)
            while (true) {
                delay(2000)
                sampleBlackFrame()
            }
        }
    }

    private fun sampleBlackFrame() {
        val view = surfaceView ?: return
        val eng = engine ?: return
        if (!eng.isPlaying()) return
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val bitmap = Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
            PixelCopy.request(view, bitmap, { result ->
                if (result != PixelCopy.SUCCESS) {
                    bitmap.recycle()
                    return@request
                }
                val (luma, motion) = analyzeFrame(bitmap)
                lastBlackBitmap?.recycle()
                lastBlackBitmap = bitmap
                if (blackFrameWatchdog.sample(luma, motion)) {
                    blackFrameJob?.cancel()
                    onEngineError(PlaybackError.UNKNOWN, "Black frame (no picture)")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
    }

    /** Mean luma (0–255) and mean absolute luma delta vs the previous
     *  sample (0–1). No previous sample counts as motion (never a
     *  false black-frame on the first frame). */
    private fun analyzeFrame(bitmap: Bitmap): Pair<Double, Double> {
        var sum = 0L
        var diffSum = 0L
        val prev = lastBlackBitmap
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val prevPixels = if (prev != null && prev.width == bitmap.width &&
            prev.height == bitmap.height
        ) {
            IntArray(prev.width * prev.height).also {
                prev.getPixels(it, 0, prev.width, 0, 0, prev.width, prev.height)
            }
        } else {
            null
        }
        for (i in pixels.indices) {
            val p = pixels[i]
            val luma = (((p shr 16) and 0xFF) * 299 +
                ((p shr 8) and 0xFF) * 587 +
                (p and 0xFF) * 114) / 1000
            sum += luma
            if (prevPixels != null) {
                val q = prevPixels[i]
                val pluma = (((q shr 16) and 0xFF) * 299 +
                    ((q shr 8) and 0xFF) * 587 +
                    (q and 0xFF) * 114) / 1000
                diffSum += kotlin.math.abs(luma - pluma)
            }
        }
        val n = pixels.size.toDouble()
        val motion = if (prevPixels != null) (diffSum / n) / 255.0 else 1.0
        return (sum / n) to motion
    }

    /** T-129: another source for the same channel (same title,
     *  different id/URI) — e.g. the same channel in another list.
     *  The source already failed over FROM is excluded, so the
     *  failover can never bounce back and forth. */
    /** T-127/T-129: every alternate source for the same channel —
     *  the same canonical name (T-128: quality variants of one
     *  channel — `BEIN 1 HD` / `BEIN 1 SD` — count as the same
     *  channel), another list/URI, at most 3 — the probe races them. */
    private fun findAlternateSources(source: PlaySource): List<PlaySource> {
        if (channelList.isEmpty()) return emptyList()
        return channelList.filter {
            it.id != source.id && it.id != failoverFrom &&
                com.zenotv.app.data.ChannelGrouping.sameChannel(it.title, source.title)
        }.take(MultiHostProbe.MAX_HOSTS)
    }

    /** T-129: hand the current source to an external player
     *  (ACTION_VIEW). The UI offers this from its error path. */
    fun openInExternalPlayer() {
        val source = currentSource ?: return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(source.uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            _events.tryEmit(
                UiEvent.Error(
                    context.getString(com.zenotv.app.R.string.error_play)
                )
            )
        }
    }

    /** T-124: resume from the pause point — the recorded buffer
     *  plays as a local HLS index (VOD-like). */
    fun resumeTimeshift() {
        val rec = timeshiftRecorder ?: return
        val pauseUri = rec.pauseIndexUri() ?: return
        val source = currentSource ?: return
        timeshiftPaused = false
        rec.clearPausePoint()
        val local = source.copy(uri = pauseUri, isLive = false)
        currentEffectiveUri = pauseUri
        if (startEngine(currentEngineId, local, 0L)) engine?.play()
    }

    /** T-124: back to the live edge (stops the recorder). */
    fun goLive() {
        val source = currentSource ?: return
        timeshiftRecorder?.stop()
        timeshiftRecorder = if (source.isLive && TimeshiftRecorder.isSupported(source)) {
            TimeshiftRecorder(context, source, scope)
        } else {
            null
        }
        timeshiftPaused = false
        currentEffectiveUri = source.uri
        if (startEngine(currentEngineId, source, 0L)) engine?.play()
    }

    /** T-138: true while auto-next may continue; at 3 consecutive
     *  episodes the player pauses and asks "Still watching?"
     *  instead of advancing. User interaction (zap / toggle) resets
     *  the counter — see [togglePlayPause] and [zapTo]. */
    private fun shouldAutoAdvance(): Boolean {
        consecutiveEpisodes++
        if (consecutiveEpisodes >= 3) {
            consecutiveEpisodes = 0
            pause()
            _events.tryEmit(UiEvent.StillWatching)
            return false
        }
        return true
    }

    fun release() {
        stop()
        networkJob?.cancel()
        mediaSession?.release()
        mediaSession = null
        try {
            context.unregisterComponentCallbacks(trimCallbacks)
        } catch (_: Throwable) {
        }
        stability.stop()
    }

    private fun releaseCurrentEngine() {
        // Throwable, not Exception: a native engine release throws
        // UnsatisfiedLinkError (an Error), which used to escape here
        // and kill the app while switching channels / exiting.
        try { engine?.stop() } catch (_: Throwable) {}
        try { engine?.release() } catch (_: Throwable) {}
        engine = null
    }

    // ------------------------------------------------------------------
    // Audio focus, wake lock, MediaSession (plan §9, §10)
    // ------------------------------------------------------------------

    private fun requestAudioFocus() {
        // API 26+ only: AudioFocusRequest does not exist below API 26
        // (v1.0.4 — the first video play crashed with
        // NoClassDefFoundError on API 23/24/25). The SDK check must
        // come FIRST: even building the request references the class.
        if (Build.VERSION.SDK_INT >= 26) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            audioFocusRequest = req
            val result = audioManager.requestAudioFocus(req)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                // Logged, not fatal: a denied focus must not kill the
                // video — the picture still plays (v1.0.4).
                Log.w(TAG, "Audio focus request denied ($result)")
            }
        } else {
            val result = audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Log.w(TAG, "Audio focus request denied ($result)")
            }
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "ZenoTv:playback"
        ).apply {
            setReferenceCounted(false)
            // No timeout (v1.0.4): the old 10-minute acquire expired
            // mid-viewing and the screen/CPU could sleep on a long
            // film or match. The lock is released in stop()/release().
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        mediaSession = MediaSession(context, "ZenoTv").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = playResume()
                override fun onPause() = pause()
                override fun onSeekTo(pos: Long) = seekTo(pos)
                override fun onSkipToNext() = seekBy(10_000)
                override fun onSkipToPrevious() = seekBy(-10_000)
            })
            isActive = true
        }
        updatePlaybackState()
    }

    fun updatePlaybackState() {
        val ms = mediaSession ?: return
        val state = if (engine?.isPlaying() == true)
            PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        ms.setPlaybackState(
            PlaybackState.Builder()
                .setState(state, engine?.currentPositionMs() ?: 0L, snapshot.speed)
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .build()
        )
        ms.setMetadata(
            android.media.MediaMetadata.Builder()
                .putString(
                    android.media.MediaMetadata.METADATA_KEY_TITLE,
                    _uiState.value.title
                )
                .build()
        )
    }

    fun getMediaSession(): MediaSession? = mediaSession
    fun currentSnapshot(): PlaybackSnapshot = snapshot.copy(
        positionMs = engine?.currentPositionMs() ?: snapshot.positionMs
    )
}
