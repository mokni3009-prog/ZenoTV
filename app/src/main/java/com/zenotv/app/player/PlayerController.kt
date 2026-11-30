package com.zenotv.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.SurfaceView
import com.zenotv.app.Prefs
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
    }

    var onRequestNextEpisode: (() -> Unit)? = null
    var onEnded: (() -> Unit)? = null

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun attachSurface(view: SurfaceView?) {
        surfaceView = view
        // A broken previous engine must never kill the caller from
        // here: the next play() releases it anyway (startEngine).
        try { engine?.attachSurface(view) } catch (_: Throwable) { }
    }

    fun play(source: PlaySource, startPositionMs: Long = 0L) {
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
        val first = if (mode == EngineRouter.Mode.AUTO) {
            stability.stickyEngine
                ?: EngineRouter.firstEngine(source, mode, EngineId.EXO)
        } else {
            EngineRouter.firstEngine(source, mode, EngineId.EXO)
        }
        currentSource = source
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
        coordinator.start(source, first)
        // v1.0.2 engine reports: fresh attempt record for this item.
        failedAttempts.clear()
        reportedHangs.clear()
        _uiState.value = _uiState.value.copy(
            title = source.title, isLive = source.isLive, engine = first,
            durationMs = 0L, positionMs = startPositionMs
        )
        val started = startEngine(first, source, startPositionMs)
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
        // Warm up the neighbouring channels (fast zapping, tech. 15):
        // DNS + TCP/TLS warm-up for N+1 / N-1, fire-and-forget.
        preloadNeighbours()
        stability.startWatchdog(
            isPlaying = { engine?.isPlaying() == true },
            positionMs = { engine?.currentPositionMs() ?: 0L }
        ) { onFreeze() }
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
     */
    private fun startEngine(id: EngineId, source: PlaySource, positionMs: Long): Boolean {
        releaseCurrentEngine()
        currentEngineId = id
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
            eng.setBufferProfile(stability.bufferProfile())
            eng.attachSurface(surfaceView)
            eng.setSpeed(snapshot.speed)
            eng.setVolume(snapshot.volume)
            _uiState.value = _uiState.value.copy(engine = id)
            _events.tryEmit(UiEvent.EngineChanged(id))
            eng.prepare(source, positionMs)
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
                        checkAutoSkip(ev.positionMs)
                    }
                    is EngineEvent.Buffered -> {
                        _uiState.value = _uiState.value.copy(bufferedMs = ev.bufferedMs)
                    }
                    is EngineEvent.TracksChanged -> {
                        _uiState.value = _uiState.value.copy(
                            audioTracks = ev.audio, subtitleTracks = ev.subtitles
                        )
                        restoreTrackSelection()
                    }
                    is EngineEvent.VideoSize -> {
                        _uiState.value = _uiState.value.copy(
                            videoWidth = ev.width, videoHeight = ev.height
                        )
                    }
                    is EngineEvent.Error -> onEngineError(ev.error, ev.message)
                    is EngineEvent.Stalled -> onEngineError(PlaybackError.NETWORK, "Stalled")
                }
            }
        }
        scope.launch {
            eng.state.collect { st ->
                _uiState.value = _uiState.value.copy(engineState = st)
                if (st is EngineState.Error) onEngineError(st.error, st.message)
                if (st is EngineState.Ended) onPlaybackEnded()
            }
        }.also { stateJob = it }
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
                        eng.prepare(source, 0L)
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

    private fun onEngineError(error: PlaybackError, message: String) {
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
        // EVERY stability decision goes through the coordinator (§34).
        // The same failure arrives twice (engine event AND engine
        // state) — the coordinator coalesces the second copy into the
        // in-flight action, so the retry budget is never counted twice.
        val action = coordinator.onSignal(
            StabilityCoordinator.Signal.EngineError(error, message)
        )
        executeStabilityAction(action)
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
                        eng.prepare(source, pos)
                    } catch (t: Throwable) {
                        onEngineError(
                            PlaybackError.ENGINE_CRASH,
                            t.message ?: "Engine failed on retry"
                        )
                    }
                }
            }
            is StabilityCoordinator.Action.SwitchEngine -> {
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
                stability.markEngineWin(action.next)
                introSkipped = false
                outroHandled = false
                // Resolve BEFORE startEngine for the same reason: a
                // synchronous start failure must be able to feed the
                // coordinator (next switch, or GiveUp) instead of
                // being swallowed as a coalesced duplicate.
                coordinator.resolveAction(action.token)
                val fromEngine = currentEngineId
                if (!startEngine(action.next, source, snapshot.positionMs)) {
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
            is StabilityCoordinator.Action.DeferUntilNetwork -> {
                // Nothing to do — the retry fires when the network
                // returns (NetworkClassChanged signal, rule 5).
            }
            is StabilityCoordinator.Action.GiveUp -> {
                coordinator.resolveAction(action.token)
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
                val text = if (coordinator.singleEngineMode) {
                    context.getString(
                        com.zenotv.app.R.string.single_engine_failure
                    )
                } else {
                    context.getString(com.zenotv.app.R.string.error_play)
                }
                _events.tryEmit(UiEvent.Error(text))
            }
            is StabilityCoordinator.Action.None -> {
                // Coalesced duplicate, user won, or nothing to do.
            }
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
        if (engine?.isPlaying() == true) pause() else playResume()
    }

    fun playResume() {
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
        try { engine?.pause() } catch (_: Throwable) { }
    }

    fun seekTo(positionMs: Long) {
        // Manual seek beats any pending automatic action (rule 1).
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
     */
    fun setVolumeFraction(fraction: Float) {
        val f = fraction.coerceIn(0f, 2f)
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

    /** Warm-up for fast zapping: preloads the next/previous channel
     *  (DNS + TCP/TLS warm-up + throughput sample, tech. 15). */
    private fun preloadNeighbours() {
        if (channelList.isEmpty() || channelIndex < 0) return
        val next = channelList.getOrNull((channelIndex + 1).mod(channelList.size))
        val prev = channelList.getOrNull((channelIndex - 1).mod(channelList.size))
        stability.preload(listOfNotNull(next?.uri, prev?.uri))
    }

    fun stop() {
        prepareTimeoutJob?.cancel()
        eventJob?.cancel()
        stateJob?.cancel()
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

    fun release() {
        stop()
        networkJob?.cancel()
        mediaSession?.release()
        mediaSession = null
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
