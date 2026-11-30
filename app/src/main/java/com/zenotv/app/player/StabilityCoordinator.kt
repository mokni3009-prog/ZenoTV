package com.zenotv.app.player

/**
 * StabilityCoordinator — the SINGLE arbitration owner for all 218
 * stability techniques (plan §34, user decision 2026-11-29).
 *
 * Every stability action — silent retry, re-prepare, engine switch,
 * back-to-live-edge, ABR change, buffer retune, recovery — goes
 * through this coordinator. NO stability feature acts on its own and
 * NO feature silently disables another: the PlayerController routes
 * every stability signal here and executes only the ONE action the
 * coordinator returns. The engines themselves only tune their own
 * knobs (ABR / buffers inside the running engine); they never
 * re-prepare, switch, or give up on their own.
 *
 * SINGLE-ENGINE MODE (plan §6, strict rule): when the user forced one
 * engine in Settings (ExoPlayer / VLC / mpv), there is NO automatic
 * switch at all — not even to the next engine in the chain. The
 * controller sets [singleEngineMode] at play() time; while it is on,
 * any failure that would switch goes straight to GiveUp and the UI
 * shows «Lecture impossible». The switch budget and the session
 * blacklist are untouched in that mode because they never run.
 *
 * PRECEDENCE RULES (explicit — when two mechanisms disagree):
 *  1. A user action (seek / pause / manual engine switch) beats any
 *     automatic action: it cancels a pending automatic action.
 *  2. Give-up beats retry and switch: once all three engines have
 *     failed this item (or the single forced engine has failed),
 *     nothing retries again — one honest error.
 *  3. One recovery action in flight at a time. The same failure
 *     reaches the controller twice (engine event AND engine state);
 *     the second copy is coalesced into the in-flight action, never
 *     executed in parallel and never counted twice against the
 *     retry budget.
 *  4. A frozen / unresponsive engine (watchdog freeze, prepare
 *     timeout) is NEVER re-prepared blindly. The watchdog Freeze
 *     follows the T-06 three-rung ladder (Worker E): freeze 1 =
 *     light reconnect (same engine), freeze 2 = new decoder + new
 *     surface (same engine type), freeze 3 = the other engine. A
 *     light reconnect is not a re-prepare of the frozen decoder,
 *     so it does not contradict the rule's intent. A prepare
 *     timeout still switches straight away (via the T-015 ladder,
 *     which skips same-engine rungs for it), and single-engine
 *     mode still gives up straight away.
 *     (v1.0.7: engine switches follow the engine × format ladder
 *     T-015, EXO_HLS → EXO_TS → VLC_HLS → VLC_TS → MPV_HLS →
 *     MPV_TS — the old fixed 2-switch budget is gone; errors are
 *     classified into per-class retry tables T-051 / T-052, and
 *     the tune has a fixed 60 s budget T-037.)
 *  5. While OFFLINE, network retries are DEFERRED, not spent: the
 *     3-retry budget is not burned while there is no network. When
 *     the network returns, the deferred retry fires.
 *  6. A local file has no network retry: a decode error goes
 *     straight to the engine switch (there is no network to retry).
 *  7. LIVE retries resume at the LIVE EDGE, never at a stored
 *     position; VOD / LOCAL retries resume at the stored position.
 *  8. ABR downshift and buffer retune never trigger a re-prepare or
 *     an engine switch by themselves — they only tune the running
 *     engine. They are not signals to this coordinator at all.
 *  9. A user speed change suspends live catch-up while the custom
 *     speed holds; catch-up (1.02–1.04x) resumes at 1.0x. The user
 *     speed always wins.
 * 10. A recovery re-prepare / switch re-arms auto-skip: the intro /
 *     outro flags are reset so the skip is re-evaluated from the new
 *     position (the controller resets them when it executes the
 *     action).
 *
 * PER-MODE ACTIVATION (which mechanisms may act in each mode):
 *  LIVE : silent retry, re-prepare, engine switch, back-to-live-edge,
 *         catch-up, ABR, buffer retune, watchdog, prepare timeout.
 *         (No resume-from-position, no intro/outro skip, no
 *         auto-next-episode — a live channel has none of those.)
 *  VOD  : silent retry, re-prepare, engine switch, ABR, buffer
 *         retune, watchdog, prepare timeout, auto-skip, auto-next,
 *         resume-from-position. (No catch-up, no back-to-live-edge.)
 *  LOCAL: re-prepare (once, decode retry), engine switch, watchdog,
 *         prepare timeout, auto-skip, auto-next, resume-from-position.
 *         (No silent network retry, no ABR, no buffer retune, no
 *         catch-up — there is no network to adapt to.)
 *
 * CONFLICT MATRIX (what happens when two fire together):
 *  error + error (same failure, event + state) -> coalesce, one action
 *  freeze + retry pending                  -> coalesce into the retry
 *  prepare-timeout + switch in flight      -> ignored (switch wins)
 *  network error + OFFLINE                 -> deferred, budget kept
 *  error + user seek/pause/switch          -> user wins, action dropped
 *  ABR downshift + buffer retune           -> both apply (different knobs)
 *  auto-skip seek + recovery re-prepare    -> recovery wins for the
 *     position; auto-skip re-arms (rule 10)
 *  catch-up + user speed                   -> user speed wins (rule 9)
 *  stall + network error (same outage)     -> one retry, not two
 *
 * ACTION LIFECYCLE: onSignal() returns ONE action and marks it
 * in-flight (with a token). The controller executes it, then calls
 * resolveAction(token) when the execution is issued (re-prepare
 * sent / switch started / error shown). Until then, further signals
 * for the same failure are coalesced. A delayed retry re-checks
 * isCurrent(token) after its backoff — if the user acted meanwhile,
 * the token is dead and the retry is dropped.
 *
 * Pure Kotlin, no Context: the controller feeds it signals (engine
 * errors, watchdog, timeouts, network class, user actions) and the
 * current PlaySource. Fully unit-testable — see SelfTest check 14,
 * which drives combined fault-injection scenarios through it.
 * The clock is injectable ([nowMs]) so the tune budget (T-037) and
 * the healthy reset (T-30) are testable without waiting.
 */
class StabilityCoordinator(
    /** Clock (injected for tests; the app uses elapsedRealtime). */
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
) {

    enum class PlaybackMode { VOD, LIVE, LOCAL }

    enum class Mechanism {
        SILENT_RETRY, REPREPARE, ENGINE_SWITCH, BACK_TO_LIVE_EDGE,
        CATCH_UP, ABR_DOWNSHIFT, BUFFER_RETUNE, WATCHDOG, PREPARE_TIMEOUT,
        AUTO_SKIP, AUTO_NEXT_EPISODE, RESUME_POSITION
    }

    companion object {
        /** Per-mode activation table (plan §34). */
        val ACTIVE_IN_MODE: Map<PlaybackMode, Set<Mechanism>> = mapOf(
            PlaybackMode.LIVE to setOf(
                Mechanism.SILENT_RETRY, Mechanism.REPREPARE,
                Mechanism.ENGINE_SWITCH, Mechanism.BACK_TO_LIVE_EDGE,
                Mechanism.CATCH_UP, Mechanism.ABR_DOWNSHIFT,
                Mechanism.BUFFER_RETUNE, Mechanism.WATCHDOG,
                Mechanism.PREPARE_TIMEOUT
            ),
            PlaybackMode.VOD to setOf(
                Mechanism.SILENT_RETRY, Mechanism.REPREPARE,
                Mechanism.ENGINE_SWITCH, Mechanism.ABR_DOWNSHIFT,
                Mechanism.BUFFER_RETUNE, Mechanism.WATCHDOG,
                Mechanism.PREPARE_TIMEOUT, Mechanism.AUTO_SKIP,
                Mechanism.AUTO_NEXT_EPISODE, Mechanism.RESUME_POSITION
            ),
            PlaybackMode.LOCAL to setOf(
                Mechanism.REPREPARE, Mechanism.ENGINE_SWITCH,
                Mechanism.WATCHDOG, Mechanism.PREPARE_TIMEOUT,
                Mechanism.AUTO_SKIP, Mechanism.AUTO_NEXT_EPISODE,
                Mechanism.RESUME_POSITION
            )
        )

        fun isActive(mode: PlaybackMode, mechanism: Mechanism): Boolean =
            ACTIVE_IN_MODE[mode]?.contains(mechanism) == true

        /** T-037: internal fixed tune budget (60 s). Backoff waits
         *  do not count — the deadline is extended by every backoff
         *  the coordinator itself schedules (see [postponeDeadline]).
         *  Worker F's stability T-04 implements the same mechanism
         *  at 30 s on v1.0.6; merged to ONE value (60 s here: the
         *  6-rung ladder needs the room). */
        const val TUNE_BUDGET_MS = 60_000L

        /** T-03: wait for a 458 session to release before retrying. */
        const val SESSION_RELEASE_WAIT_MS = 2_000L

        /** T-27: wait while data is still arriving during a stall. */
        const val STALL_WAIT_MS = 3_000L

        /** T-30: healthy playback that resets the retry counters. */
        const val HEALTHY_RESET_MS = 60_000L

        /** T-13: slow-connection diagnosis thresholds. */
        const val SLOW_CONNECTION_MIN_BYTES = 80_000L
        const val SLOW_CONNECTION_MAX_BPS = 1_500_000L

        /** T-12: content failures before an engine is blacklisted. */
        const val MAX_CONTENT_FAILURES = 2

        /** T-048: no buffer failover within this long after a tune. */
        const val STALL_GRACE_MS = 12_000L

        /** T-048: a single stall this long is a failover. */
        const val LONG_STALL_MS = 15_000L

        /** T-048: this many stalls in the window is a failover. */
        const val STALLS_IN_WINDOW = 3
        const val STALL_WINDOW_MS = 45_000L

        /** T-050: this many failures in the window cools the source 1 h. */
        const val DEAD_STREAM_FAILURES = 2
        const val DEAD_STREAM_WINDOW_MS = 15 * 60_000L
        const val DEAD_STREAM_COOLDOWN_MS = 60 * 60_000L

        /** GiveUp display keys (the controller maps them to the
         *  French strings — the coordinator never holds UI text). */
        const val DISPLAY_SLOW_CONNECTION = "slow_connection"
        const val DISPLAY_DECODER_BUSY = "decoder_busy"
        const val DISPLAY_TUNE_TIMEOUT = "tune_timeout"

        /** Mode of a source: live flag first, then local schemes. */
        fun modeFor(source: PlaySource): PlaybackMode = when {
            source.isLive -> PlaybackMode.LIVE
            source.uri.startsWith("file:") ||
                source.uri.startsWith("content:") ||
                !source.uri.contains("://") -> PlaybackMode.LOCAL
            else -> PlaybackMode.VOD
        }
    }

    sealed class Signal {
        /** [playedMs] = how long this tune already played (0 = never started).
         *  [httpStatus] / [retryAfterSec] / [bytesPulled] / [avgBps] come
         *  from ExoPlayer when it exposed them (T-02/T-13; VLC/mpv
         *  cannot — their errors stay plain). */
        data class EngineError(
            val error: PlaybackError,
            val message: String,
            val playedMs: Long = 0L,
            val httpStatus: Int? = null,
            val retryAfterSec: Long? = null,
            val bytesPulled: Long = -1L,
            val avgBps: Long = -1L
        ) : Signal()
        object Freeze : Signal()
        object PrepareTimeout : Signal()
        /** T-048: the stream stalled for [stalledMs] (0 = unknown).
         *  T-27: [receivingData] = the buffer was still growing at
         *  the last poll. */
        data class Stalled(
            val stalledMs: Long = 0L, val receivingData: Boolean = false
        ) : Signal()
        /** T-017: the first-frame watchdog fired for this tune. */
        object FirstFrameTimeout : Signal()
        data class NetworkClassChanged(val networkClass: StabilityManager.NetworkClass) : Signal()
        object UserSeek : Signal()
        object UserSwitchEngine : Signal()
        object UserPause : Signal()
        /** T-07: audio plays but no video frame 8 s after READY. */
        object NoVideo : Signal()
        /** T-08: segments refused (401/403) after a loaded manifest. */
        object SegmentsRefused : Signal()
        /** T-09: rebuffer flapping (12 rebuffers in 6 s, < 3 s progress). */
        object Flap : Signal()
        /** T-10: the preroll target is unreachable. */
        object PrerollUnreachable : Signal()
        /** T-29: one ResponseDeadline miss (T-01, headers hop). */
        object ResponseDeadlineMiss : Signal()
    }

    sealed class Action {
        /** Unique token: the controller re-checks it after any delay. */
        abstract val token: Long

        /** Layer 1: re-prepare the same engine after [backoffMs].
         *  [atLiveEdge] = true for LIVE (resume at the live edge).
         *  The position is read live by the controller when it
         *  executes the action — never frozen into the decision.
         *  [uriOverride] = T-015 format swap (the same engine in
         *  the other container); [decoderFallback] = T-057 rebuild
         *  with decoder fallback on the retry build only. */
        data class RetrySameEngine(
            override val token: Long,
            val backoffMs: Long,
            val atLiveEdge: Boolean,
            val uriOverride: String? = null,
            val decoderFallback: Boolean = false
        ) : Action()

        /** Layer 3: switch to [next] — the ladder (T-015) owns the
         *  order now (EXO_HLS → EXO_TS → VLC_HLS → VLC_TS →
         *  MPV_HLS → MPV_TS), not a fixed 2-switch budget. Never in
         *  single-engine mode. [uriOverride] = the format-swapped
         *  URI when the rung changes format. [freshManifest] (T-08):
         *  the new engine must re-read the manifest (new segment
         *  tokens). [rejoinViaPanel] (T-29): re-read the channel
         *  address from the database before preparing the new
         *  engine. */
        data class SwitchEngine(
            override val token: Long,
            val next: EngineId,
            val atLiveEdge: Boolean,
            val uriOverride: String? = null,
            val freshManifest: Boolean = false,
            val rejoinViaPanel: Boolean = false
        ) : Action()

        /** T-06 rung 2: full release + a new engine of the SAME
         *  type + a new surface (fixes the "3 frames then frozen"
         *  decoder class on MTK). */
        data class RebuildDecoderSurface(override val token: Long) : Action()

        /** T-09/T-10: re-prepare the same engine with the preroll
         *  dropped (minimal buffer-for-playback), once per item. */
        data class ReprepareWithoutPreroll(
            override val token: Long, val backoffMs: Long
        ) : Action()

        /** T-27: wait [waitMs] while data is arriving, then
         *  re-check progress before escalating. */
        data class Wait(override val token: Long, val waitMs: Long) : Action()

        /** T-018: resync to the live edge (no re-prepare, no switch). */
        data class ResyncLiveEdge(override val token: Long) : Action()

        /** Offline: wait for the network; retry fires on return. */
        data class DeferUntilNetwork(override val token: Long) : Action()

        /** Terminal: all engines failed — one honest error.
         *  [displayKey] selects a specific French message in the
         *  controller (slow connection / decoders busy / tune
         *  timeout); null = the generic «Lecture impossible». */
        data class GiveUp(
            override val token: Long,
            val message: String,
            val displayKey: String? = null
        ) : Action()

        /** Nothing to do (coalesced, deferred duplicate, user won). */
        data class None(override val token: Long = 0L) : Action()

        fun describe(): String = when (this) {
            is RetrySameEngine -> "retry+${if (atLiveEdge) "live-edge" else "position"}" +
                (if (uriOverride != null) "+format-swap" else "") +
                (if (decoderFallback) "+decoder-fallback" else "")
            is SwitchEngine -> "switch->${next.name}" +
                (if (uriOverride != null) "+format-swap" else "")
            is RebuildDecoderSurface -> "rebuild-decoder-surface"
            is ReprepareWithoutPreroll -> "reprepare-no-preroll"
            is Wait -> "wait+${waitMs}ms"
            is ResyncLiveEdge -> "resync-live-edge"
            is DeferUntilNetwork -> "defer-network"
            is GiveUp -> "give-up"
            is None -> "none"
        }
    }

    private var mode: PlaybackMode = PlaybackMode.VOD
    private var currentItemId: String? = null
    private var currentEngine: EngineId = EngineId.EXO
    private var currentUri: String = ""
    private var currentManifestType: String? = null
    private var networkClass: StabilityManager.NetworkClass =
        StabilityManager.NetworkClass.FAST

    private var silentRetries = 0
    private val failedPairs = mutableSetOf<Pair<String, EngineId>>()

    /** T-17: consecutive errors (reset on success — see [reportSuccess]). */
    private var consecutiveErrors = 0
    /** T-06: freezes of the current item. */
    private var freezeCount = 0
    /** T-12: content failures of the current item. */
    private var contentFailures = 0
    /** T-12: engines that failed on content for this item (never retried). */
    private val contentFailedEngines = mutableSetOf<EngineId>()
    /** T-26: engines that failed on codec for this item. */
    private val codecFailedEngines = mutableSetOf<EngineId>()
    /** T-17: engines that must never be tried again for this
     *  item (a DRM failure means the engine cannot play it). */
    private val excludedEngines = mutableSetOf<EngineId>()
    /** T-29: consecutive ResponseDeadline misses. */
    private var deadlineMisses = 0
    /** T-03: 458 session-release retries of the current item (max 1). */
    private var sessionReleaseRetries = 0
    /** T-17: DRM was already switched to Exo once for this item. */
    private var drmSwitched = false
    /** T-09/T-10: the no-preroll re-prepare was already used. */
    private var reprepareWithoutPrerollUsed = false
    /** T-27: the stall wait was already used. */
    private var waitUsed = false

    /** T-015: the engine × format ladder of this tune. */
    private var ladder: LiveLadder.State? = null

    /** T-037: tune budget — wall time from [tuneStartMs], minus backoffs. */
    private var tuneStartMs: Long = 0L
    private var tuneDeadlineMs: Long = 0L

    /** T-30: healthy-playback accumulator (see [markHealthy]). */
    private var healthyMs: Long = 0L
    private var lastHealthyMarkMs: Long = 0L

    /** T-018: recovery-policy counters of this tune. */
    private var resyncsDone: Int = 0
    private var reconnectsDone: Int = 0

    /** T-057: decoder-fallback rebuild already used this tune. */
    private var decoderFallbackUsed: Boolean = false

    /** T-052: account-busy retries already used this tune. */
    private var accountBusyRetries: Int = 0

    /** T-048: stall timestamps of this tune (for the 3-in-45 s rule). */
    private val stallTimes = ArrayList<Long>()

    /** T-017: first-frame watchdog retries already used this tune. */
    private var firstFrameRetries: Int = 0

    /** T-040 / T-050: cooldowns per item id (survive stop()). */
    private val cooldowns = HashMap<String, Long>()
    private val consecutiveFailures = HashMap<String, Int>()
    private val failureTimes = HashMap<String, MutableList<Long>>()

    /** T-24: provider lessons (60 s path / 5 min host, plan 37/38). */
    val lessons = ProviderLessons(nowMs)

    /** T-047 — stutter detector (IPVIO N-08): 3 rebuffers in 120 s
     *  (never right after a seek — 4 s ignored) means the buffer is
     *  too small for this source; the next play grows one level
     *  (see StabilityManager.recordStutter). Pure, unit-testable. */
    class StutterDetector {
        private val stamps = ArrayDeque<Long>()

        /** Returns true on the 3rd qualifying rebuffer in 120 s. */
        fun note(nowMs: Long, lastSeekMs: Long): Boolean {
            if (nowMs - lastSeekMs < 4_000) return false
            stamps.addLast(nowMs)
            while (stamps.isNotEmpty() && nowMs - stamps.first() > 120_000) {
                stamps.removeFirst()
            }
            return stamps.size >= 3
        }

        fun reset() {
            stamps.clear()
        }
    }

    private val stutterDetector = StutterDetector()

    /** T-047: feed one mid-play rebuffer; true when the 3rd in
     *  120 s landed (grow the learned buffer for the next play). */
    fun noteRebuffer(nowMs: Long, lastSeekMs: Long): Boolean =
        stutterDetector.note(nowMs, lastSeekMs)

    /** True while the user forced a single engine (plan §6): no
     *  automatic switch is ever returned. Set by the controller at
     *  play() time, cleared at stop(). */
    var singleEngineMode: Boolean = false
        private set

    fun setSingleEngineMode(single: Boolean) {
        singleEngineMode = single
    }

    /** The action decided but not yet resolved by the controller. */
    private var inFlight: Action? = null
    private var nextToken = 1L

    /** A retry deferred while OFFLINE, waiting for the network. */
    private var deferredRetryPending = false

    /** Start of a new item: mode, engine, budgets reset.
     *  [deadRungs] = rungs a per-channel lesson (T-034) already
     *  proved dead for this item — the ladder skips them. */
    fun start(
        source: PlaySource, firstEngine: EngineId,
        deadRungs: Set<LiveLadder.Rung> = emptySet()
    ) {
        mode = modeFor(source)
        currentItemId = source.id
        currentEngine = firstEngine
        currentUri = source.uri
        currentManifestType = source.manifestType
        silentRetries = 0
        consecutiveErrors = 0
        freezeCount = 0
        contentFailures = 0
        contentFailedEngines.clear()
        codecFailedEngines.clear()
        excludedEngines.clear()
        deadlineMisses = 0
        sessionReleaseRetries = 0
        drmSwitched = false
        reprepareWithoutPrerollUsed = false
        waitUsed = false
        failedPairs.clear()
        val format = LiveLadder.formatOf(source.uri, source.manifestType)
        ladder = LiveLadder.State(firstEngine, format, deadRungs)
        tuneStartMs = nowMs()
        tuneDeadlineMs = tuneStartMs + TUNE_BUDGET_MS
        healthyMs = 0L
        lastHealthyMarkMs = 0L
        resyncsDone = 0
        reconnectsDone = 0
        decoderFallbackUsed = false
        accountBusyRetries = 0
        stallTimes.clear()
        firstFrameRetries = 0
        stutterDetector.reset()
        inFlight = null
        deferredRetryPending = false
    }

    /** True while the coordinator has no item (idle / stopped). */
    fun isIdle(): Boolean = currentItemId == null

    /** True while a recovery action is in flight (preload gate). */
    fun isBusy(): Boolean = inFlight != null

    /** Stop: forget the item (the controller also releases the engine). */
    fun stop() {
        currentItemId = null
        inFlight = null
        deferredRetryPending = false
    }

    /** The controller executed the action: it may now be superseded. */
    fun resolveAction(token: Long) {
        if (inFlight?.token == token) inFlight = null
    }

    /** Still the current action after a delay? (User action kills it.) */
    fun isCurrent(token: Long): Boolean = inFlight?.token == token

    /**
     * Simple name of the in-flight action, or null. The continuous
     * monitor (v1.0.2) uses it to tell a stuck action from a
     * deliberate wait: DeferUntilNetwork legitimately stays in
     * flight until the network returns; Retry / Switch / GiveUp
     * never should — they are executed synchronously, so one still
     * in flight at the prepare timeout means the coordinator is
     * stuck between two engines.
     */
    val inFlightKind: String? get() = inFlight?.let { it::class.simpleName }

    fun silentRetryCount(): Int = silentRetries
    fun consecutiveErrorCount(): Int = consecutiveErrors
    fun freezeCount(): Int = freezeCount
    fun contentFailureCount(): Int = contentFailures
    fun deadlineMissCount(): Int = deadlineMisses

    /** T-24: is this URL currently excluded by a provider lesson? */
    fun isUrlExcluded(url: String): Boolean = lessons.isExcluded(url)

    fun onSignal(signal: Signal): Action {
        val itemId = currentItemId ?: return Action.None()
        return when (signal) {
            // --- User wins (rule 1): cancel any pending automatic action.
            is Signal.UserSeek, is Signal.UserSwitchEngine, is Signal.UserPause -> {
                inFlight = null
                deferredRetryPending = false
                Action.None()
            }
            is Signal.NetworkClassChanged -> {
                networkClass = signal.networkClass
                if (signal.networkClass == StabilityManager.NetworkClass.OFFLINE) {
                    Action.None()
                } else if (deferredRetryPending) {
                    // Network is back: the deferred retry fires now —
                    // and it consumes retry budget like any retry.
                    deferredRetryPending = false
                    silentRetries++
                    consecutiveErrors++
                    val backoff = jitteredBackoff(
                        StabilityManager.RETRY_BACKOFF_BASE_MS *
                            (1L shl (silentRetries - 1).coerceAtLeast(0))
                    )
                    newAction(Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE))
                } else {
                    Action.None()
                }
            }
            // --- One action at a time (rule 3): coalesce duplicates.
            else -> {
                if (inFlight != null) return Action.None()
                // T-037: the total tune budget covers retries +
                // switches from start() to the first frame.
                if (budgetExhausted()) {
                    return giveUpWithCooldown(
                        itemId, "Tune budget expired", DISPLAY_TUNE_TIMEOUT
                    )
                }
                when (signal) {
                    is Signal.EngineError -> decideEngineError(itemId, signal)
                    is Signal.Stalled -> decideStalled(itemId, signal)
                    is Signal.FirstFrameTimeout -> decideFirstFrameTimeout(itemId)
                    // T-06 ladder for the watchdog freeze; a prepare
                    // timeout still switches straight away (rule 4).
                    is Signal.Freeze -> decideFreeze(itemId)
                    is Signal.PrepareTimeout -> decideUnresponsive(itemId, "Prepare timeout")
                    is Signal.NoVideo -> switchOrGiveUp(itemId, "No video after READY")
                    is Signal.SegmentsRefused -> switchOrGiveUp(
                        itemId, "Segments refused", freshManifest = true
                    )
                    is Signal.Flap -> decideNoPreroll(itemId)
                    is Signal.PrerollUnreachable -> decideNoPreroll(itemId)
                    is Signal.ResponseDeadlineMiss -> decideDeadlineMiss(itemId)
                    else -> Action.None()
                }
            }
        }
    }

    private fun newAction(action: Action): Action {
        val withToken = when (action) {
            is Action.RetrySameEngine -> action.copy(token = nextToken++)
            is Action.SwitchEngine -> action.copy(token = nextToken++)
            is Action.RebuildDecoderSurface -> action.copy(token = nextToken++)
            is Action.ReprepareWithoutPreroll -> action.copy(token = nextToken++)
            is Action.Wait -> action.copy(token = nextToken++)
            is Action.ResyncLiveEdge -> action.copy(token = nextToken++)
            is Action.DeferUntilNetwork -> action.copy(token = nextToken++)
            is Action.GiveUp -> action.copy(token = nextToken++)
            is Action.None -> action
        }
        if (withToken !is Action.None) inFlight = withToken
        // T-037: a backoff the coordinator schedules does not
        // consume the tune budget — the deadline moves by it.
        // Only while the tune is still running (deadline > 0):
        // after reportSuccess() cleared it, a later retry must
        // not resurrect an expired budget.
        if (withToken is Action.RetrySameEngine && tuneDeadlineMs > 0L) {
            tuneDeadlineMs += withToken.backoffMs
        }
        return withToken
    }

    private fun decideEngineError(itemId: String, signal: Signal.EngineError): Action {
        if (budgetExhausted()) {
            return giveUpWithCooldown(itemId, "Délai de lecture dépassé", DISPLAY_TUNE_TIMEOUT)
        }
        val error = signal.error
        val message = signal.message
        // T-26: decoder exhaustion is terminal with an explicit
        // message — no blind retry on a dead decoder pool.
        if (error == PlaybackError.DECODER_EXHAUSTED) {
            return giveUpWithCooldown(itemId, message, DISPLAY_DECODER_BUSY)
        }
        // T-13: enough bytes at a slow rate, no HTTP error — the
        // connection is too slow for this stream; skipping the
        // list would be dishonest, so stop with a clear message.
        if (signal.bytesPulled >= SLOW_CONNECTION_MIN_BYTES &&
            signal.avgBps in 1 until SLOW_CONNECTION_MAX_BPS &&
            signal.httpStatus == null
        ) {
            return giveUpWithCooldown(itemId, message, DISPLAY_SLOW_CONNECTION)
        }
        // Terminal errors: never retry, never switch — except DRM
        // (T-17): a DRM error on a non-Exo engine goes to ExoPlayer
        // once (the only engine that can do DRM); on Exo it is
        // terminal, as before.
        if (error == PlaybackError.DRM) {
            if (currentEngine != EngineId.EXO && !singleEngineMode && !drmSwitched) {
                drmSwitched = true
                // The engine that just failed on DRM can never
                // play this item — never switch back to it.
                excludedEngines += currentEngine
                currentEngine = EngineId.EXO
                ladder = LiveLadder.State(
                    EngineId.EXO,
                    LiveLadder.formatOf(currentUri, currentManifestType)
                )
                return newAction(
                    Action.SwitchEngine(0L, EngineId.EXO, mode == PlaybackMode.LIVE)
                )
            }
            return giveUpWithCooldown(itemId, message)
        }
        if (error == PlaybackError.SOURCE_NOT_FOUND) {
            return giveUpWithCooldown(itemId, message)
        }
        // T-02: 429 with Retry-After — honour the server's delay
        // and extend the tune budget by the same amount. A 429 is
        // an account refusal, never a format lesson (T-24).
        if (signal.httpStatus == 429) {
            val waitMs = (signal.retryAfterSec ?: 0L) * 1000L
            if (waitMs > 0) {
                postponeDeadline(waitMs)
                if (silentRetries < StabilityManager.MAX_SILENT_RETRIES) {
                    silentRetries++
                    consecutiveErrors++
                    return newAction(
                        Action.RetrySameEngine(0L, waitMs, mode == PlaybackMode.LIVE)
                    )
                }
                return switchOrGiveUp(itemId, message)
            }
            // No Retry-After: fall through to the ACCOUNT_BUSY
            // table below (T-052).
        }
        // T-03: 458 — the panel session is still held. Wait 2 s
        // for it to release, then retry ONCE. A 458 is an account
        // refusal, never a format lesson (T-24).
        if (signal.httpStatus == 458) {
            if (sessionReleaseRetries < 1) {
                sessionReleaseRetries++
                return newAction(
                    Action.RetrySameEngine(
                        0L, SESSION_RELEASE_WAIT_MS, mode == PlaybackMode.LIVE
                    )
                )
            }
            // Second 458: fall through to the ACCOUNT_BUSY table.
        }
        // T-12: explicit content-failure counter. At 2, no more
        // same-engine retry, and the failed engines are never
        // tried again for this item. Two codec failures on two
        // engines = the decoders are exhausted (T-26).
        val isContentError = error == PlaybackError.CORRUPT_FILE ||
            error == PlaybackError.UNSUPPORTED_CODEC
        if (isContentError) {
            contentFailures++
            contentFailedEngines += currentEngine
            if (error == PlaybackError.UNSUPPORTED_CODEC) {
                codecFailedEngines += currentEngine
                if (codecFailedEngines.size >= 2) {
                    return giveUpWithCooldown(itemId, message, DISPLAY_DECODER_BUSY)
                }
            }
            if (contentFailures >= MAX_CONTENT_FAILURES) {
                return switchOrGiveUp(itemId, message, isFormatError = true)
            }
        }
        val kind = PlaybackIssue.classify(error, message, mode == PlaybackMode.LIVE)
        // T-052: terminal errors never retry, never switch.
        if (kind == PlaybackIssue.Kind.TERMINAL) {
            return giveUpWithCooldown(itemId, message)
        }
        // T-018: established playback (≥10 s) — or a player that
        // fell behind the live window — is owned by the recovery
        // policy, not by the silent-retry budget.
        val behindWindow = message.contains("behind", ignoreCase = true)
        if (behindWindow || signal.playedMs >= PlaybackRecoveryPolicy.ESTABLISHED_MS) {
            when (PlaybackRecoveryPolicy.next(behindWindow, signal.playedMs, resyncsDone, reconnectsDone)) {
                PlaybackRecoveryPolicy.Next.RESYNC_LIVE_EDGE -> {
                    resyncsDone++
                    return newAction(Action.ResyncLiveEdge(0L))
                }
                PlaybackRecoveryPolicy.Next.RECONNECT -> {
                    reconnectsDone++
                    val delay = PlaybackRecoveryPolicy.reconnectDelayMs(signal.playedMs)
                    return newAction(
                        Action.RetrySameEngine(
                            0L, jitteredBackoff(delay), mode == PlaybackMode.LIVE
                        )
                    )
                }
                PlaybackRecoveryPolicy.Next.FAIL -> {
                    return giveUpWithCooldown(itemId, message)
                }
            }
        }
        when (kind) {
            // T-091: 401/403 after the engine's UA retry are
            // switchable (not retried on the same engine, not
            // terminal) — the ladder tries the next engine.
            PlaybackIssue.Kind.AUTH ->
                return switchOrGiveUp(itemId, message, allowSameEngine = true)
            // A wrong container / manifest: the ladder's next rung
            // IS the format swap (same engine first).
            PlaybackIssue.Kind.FORMAT ->
                return switchOrGiveUp(itemId, message, allowSameEngine = true, isFormatError = true)
            // T-057: one rebuild with decoder fallback, then the ladder.
            PlaybackIssue.Kind.DECODER -> {
                if (!decoderFallbackUsed) {
                    decoderFallbackUsed = true
                    return newAction(
                        Action.RetrySameEngine(
                            0L, 0L, mode == PlaybackMode.LIVE, decoderFallback = true
                        )
                    )
                }
                return switchOrGiveUp(itemId, message, allowSameEngine = true)
            }
            // T-052: account-busy uses the long table (~83 s), then the ladder.
            PlaybackIssue.Kind.ACCOUNT_BUSY -> {
                val delay = PlaybackIssue.delayFor(kind, accountBusyRetries)
                if (delay != null) {
                    accountBusyRetries++
                    return newAction(
                        Action.RetrySameEngine(
                            0L, jitteredBackoff(delay), mode == PlaybackMode.LIVE
                        )
                    )
                }
                return switchOrGiveUp(itemId, message, allowSameEngine = true)
            }
            else -> {
                // T-051: transient / live / VOD tables. A local
                // file has no network retry (rule 6).
                if (mode == PlaybackMode.LOCAL) {
                    return switchOrGiveUp(itemId, message, allowSameEngine = true)
                }
                if (!isActive(mode, Mechanism.SILENT_RETRY)) {
                    return switchOrGiveUp(itemId, message, allowSameEngine = true)
                }
                // Rule 5: offline defers the retry without burning budget.
                if (networkClass == StabilityManager.NetworkClass.OFFLINE) {
                    deferredRetryPending = true
                    return newAction(Action.DeferUntilNetwork(0L))
                }
                val delay = PlaybackIssue.delayFor(kind, silentRetries)
                if (delay != null) {
                    silentRetries++
                    consecutiveErrors++
                    return newAction(
                        Action.RetrySameEngine(
                            0L, jitteredBackoff(delay), mode == PlaybackMode.LIVE
                        )
                    )
                }
                return switchOrGiveUp(itemId, message, allowSameEngine = true)
            }
        }
    }

    /** T-06: the freeze ladder (replaces rule 4 for Freeze only). */
    private fun decideFreeze(itemId: String): Action {
        // Single-engine mode: no retry, no rebuild — straight to
        // GiveUp (plan §6, SelfTest singleModeNoSwitch).
        if (singleEngineMode) {
            return switchOrGiveUp(itemId, "Playback frozen (watchdog)")
        }
        freezeCount++
        return when (freezeCount) {
            // Rung 1: light reconnect on the same engine.
            1 -> newAction(
                Action.RetrySameEngine(
                    0L, StabilityManager.RETRY_BACKOFF_BASE_MS,
                    mode == PlaybackMode.LIVE
                )
            )
            // Rung 2: new decoder + new surface, same engine type.
            2 -> newAction(Action.RebuildDecoderSurface(0L))
            // Rung 3: the other engine.
            else -> switchOrGiveUp(itemId, "Playback frozen (watchdog)")
        }
    }

    private fun decideUnresponsive(itemId: String, message: String): Action {
        if (budgetExhausted()) {
            return giveUpWithCooldown(itemId, "Délai de lecture dépassé", DISPLAY_TUNE_TIMEOUT)
        }
        // Rule 4 (Worker E T-06): a frozen engine is never retried
        // on itself — the ladder skips same-engine rungs.
        return switchOrGiveUp(itemId, message, allowSameEngine = false)
    }

    /** T-048: buffer failover — a long stall (15 s) or 3 stalls in
     *  45 s switches engine (via the ladder); a short stall is a
     *  network retry. No failover within 12 s of a tune.
     *  T-27: a stall with data still arriving waits 3 s first. */
    private fun decideStalled(itemId: String, signal: Signal.Stalled): Action {
        if (budgetExhausted()) {
            return giveUpWithCooldown(itemId, "Délai de lecture dépassé", DISPLAY_TUNE_TIMEOUT)
        }
        if (signal.receivingData && !waitUsed) {
            waitUsed = true
            return newAction(Action.Wait(0L, STALL_WAIT_MS))
        }
        val now = nowMs()
        if (now - tuneStartMs < STALL_GRACE_MS) return Action.None()
        stallTimes += now
        stallTimes.removeAll { now - it > STALL_WINDOW_MS }
        val longStall = signal.stalledMs >= LONG_STALL_MS
        if (longStall || stallTimes.size >= STALLS_IN_WINDOW) {
            return switchOrGiveUp(itemId, "Buffer failover (stall)", allowSameEngine = true)
        }
        return decideEngineError(
            itemId,
            Signal.EngineError(PlaybackError.NETWORK, "Stalled")
        )
    }

    /** T-017: first-frame watchdog — one retry, then the ladder. */
    private fun decideFirstFrameTimeout(itemId: String): Action {
        if (budgetExhausted()) {
            return giveUpWithCooldown(itemId, "Délai de lecture dépassé", DISPLAY_TUNE_TIMEOUT)
        }
        if (firstFrameRetries < 1) {
            firstFrameRetries++
            return newAction(Action.RetrySameEngine(0L, 0L, mode == PlaybackMode.LIVE))
        }
        return switchOrGiveUp(itemId, "First frame timeout", allowSameEngine = true)
    }

    /** T-09/T-10: one no-preroll re-prepare per item, then switch. */
    private fun decideNoPreroll(itemId: String): Action {
        if (!reprepareWithoutPrerollUsed) {
            reprepareWithoutPrerollUsed = true
            return newAction(
                Action.ReprepareWithoutPreroll(
                    0L, StabilityManager.RETRY_BACKOFF_BASE_MS / 2
                )
            )
        }
        return switchOrGiveUp(itemId, "Preroll unreachable / flapping")
    }

    /** T-29: two consecutive deadline misses -> rejoin via the panel. */
    private fun decideDeadlineMiss(itemId: String): Action {
        deadlineMisses++
        if (deadlineMisses >= 2) {
            return switchOrGiveUp(
                itemId, "Response deadline missed twice", rejoinViaPanel = true
            )
        }
        // One miss: nothing yet — the accompanying engine error
        // decides (retry / switch) on its own.
        return Action.None()
    }

    private fun switchOrGiveUp(
        itemId: String,
        message: String,
        allowSameEngine: Boolean = true,
        isFormatError: Boolean = false,
        freshManifest: Boolean = false,
        rejoinViaPanel: Boolean = false
    ): Action {
        // T-24: a format failure teaches a lesson (never an
        // account refusal — 403/429/458 never reach here as a
        // format error; they return earlier).
        if (isFormatError) {
            lessons.rememberFailedPath(currentUri)
            lessons.rememberFailedHost(currentUri)
        }
        // Strict single-engine rule (plan §6): the forced engine is
        // the only one. Any switch here would violate it.
        if (singleEngineMode) {
            return giveUpWithCooldown(itemId, message)
        }
        val state = ladder
        if (state != null) {
            state.markTried()
            var next = state.next(allowSameEngine)
            // T-12/T-17: never switch back to an engine that already
            // failed on content for this item, or was excluded by
            // a DRM failure.
            while (next != null &&
                (next.engine in contentFailedEngines || next.engine in excludedEngines)
            ) {
                next = state.next(allowSameEngine)
            }
            if (next != null) {
                failedPairs += itemId to next.engine
                val currentFormat = LiveLadder.formatOf(currentUri, currentManifestType)
                val uriOverride = if (next.format != currentFormat) {
                    LiveLadder.swappedUri(currentUri, next.format)
                } else {
                    null
                }
                if (uriOverride != null) currentUri = uriOverride
                return if (next.engine == currentEngine) {
                    // Same engine, other format (T-015).
                    newAction(
                        Action.RetrySameEngine(
                            0L, 0L, mode == PlaybackMode.LIVE, uriOverride = uriOverride
                        )
                    )
                } else {
                    currentEngine = next.engine
                    newAction(
                        Action.SwitchEngine(
                            0L, next.engine, mode == PlaybackMode.LIVE,
                            uriOverride = uriOverride,
                            freshManifest = freshManifest,
                            rejoinViaPanel = rejoinViaPanel
                        )
                    )
                }
            }
        } else {
            // No ladder (defensive): the old fixed chain.
            val pair = itemId to currentEngine
            if (pair !in failedPairs) {
                failedPairs += pair
                var next = EngineRouter.nextEngine(currentEngine)
                while (next != null &&
                    (next in contentFailedEngines || next in excludedEngines)
                ) {
                    next = EngineRouter.nextEngine(next)
                }
                if (next != null) {
                    currentEngine = next
                    return newAction(
                        Action.SwitchEngine(
                            0L, next, mode == PlaybackMode.LIVE,
                            freshManifest = freshManifest,
                            rejoinViaPanel = rejoinViaPanel
                        )
                    )
                }
            }
        }
        return giveUpWithCooldown(itemId, message)
    }

    /** The controller updates the engine after a manual switch. */
    fun setCurrentEngine(engine: EngineId) {
        currentEngine = engine
        // A manual switch restarts the automatic chain from the
        // engine the user picked (same format, fresh rungs).
        if (ladder?.current?.engine != engine) {
            ladder = LiveLadder.State(
                engine, LiveLadder.formatOf(currentUri, currentManifestType)
            )
        }
    }

    /** T-037: the tune budget is spent (wall time, minus backoffs).
     *  The deadline is 0 once the tune succeeded ([reportSuccess])
     *  — a cleared deadline never expires (v1.0.6 fix: the budget
     *  used to stay armed for ever, so an error after an hour of
     *  healthy playback wrongly gave up with "tune_timeout"). */
    private fun budgetExhausted(): Boolean =
        tuneDeadlineMs > 0L && nowMs() >= tuneDeadlineMs

    /** T-04/T-02: extend the tune deadline (T-02 Retry-After). */
    fun postponeDeadline(extraMs: Long) {
        tuneDeadlineMs += extraMs.coerceAtLeast(0L)
    }

    /** T-064: ±25% jitter on backoff, deterministic per token (the
     *  self-test drives the coordinator with fixed expectations). */
    private fun jitteredBackoff(baseMs: Long): Long {
        val r = kotlin.random.Random(nextToken * 7919L).nextDouble()
        return (baseMs * (0.75 + r * 0.5)).toLong().coerceAtLeast(0L)
    }

    /** T-040 / T-050: record a terminal failure of an item and set
     *  its cooldown — graded 2/10/30 min by consecutive failures,
     *  or 1 h after 2 failures in 15 min (dead stream). */
    private fun recordFailure(itemId: String) {
        val now = nowMs()
        val count = (consecutiveFailures[itemId] ?: 0) + 1
        consecutiveFailures[itemId] = count
        var coolMs = StreamCooldown.cooldownMs(count)
        val times = failureTimes.getOrPut(itemId) { mutableListOf() }
        times += now
        times.removeAll { now - it > DEAD_STREAM_WINDOW_MS }
        if (times.size >= DEAD_STREAM_FAILURES) {
            coolMs = maxOf(coolMs, DEAD_STREAM_COOLDOWN_MS)
        }
        cooldowns[itemId] = now + coolMs
    }

    private fun giveUpWithCooldown(
        itemId: String, message: String, displayKey: String? = null
    ): Action {
        recordFailure(itemId)
        return newAction(Action.GiveUp(0L, message, displayKey))
    }

    /**
     * T-17/T-30 — the item is playing again: the error counters
     * reset, so a long healthy run followed by one error does not
     * find the retry budget already spent. Called by the
     * controller at the first READY / first frame.
     *
     * v1.0.6 fix (harness catch): the tune budget (T-04/T-037)
     * covers start() -> first frame ONLY. Once the first frame
     * arrived the tune is over — the deadline is cleared here, or
     * an error after an hour of healthy playback would wrongly
     * give up with "tune_timeout" instead of retrying.
     * [itemId] also clears that item's graded cooldown (T-040).
     */
    fun reportSuccess(itemId: String? = null) {
        silentRetries = 0
        consecutiveErrors = 0
        freezeCount = 0
        contentFailures = 0
        deadlineMisses = 0
        healthyMs = 0L
        lastHealthyMarkMs = 0L
        tuneDeadlineMs = 0L
        if (itemId != null) {
            consecutiveFailures.remove(itemId)
            failureTimes.remove(itemId)
            cooldowns.remove(itemId)
        }
    }

    /**
     * T-30 — called by the controller on every position tick
     * while Playing without error: 60 s of continuous healthy
     * playback resets the retry counters (same effect as
     * [reportSuccess], but time-based, not event-based).
     */
    fun markHealthy(now: Long = nowMs()) {
        if (currentItemId == null) return
        if (lastHealthyMarkMs == 0L) {
            lastHealthyMarkMs = now
            return
        }
        healthyMs += (now - lastHealthyMarkMs).coerceAtLeast(0L)
        lastHealthyMarkMs = now
        if (healthyMs >= HEALTHY_RESET_MS) {
            silentRetries = 0
            consecutiveErrors = 0
            freezeCount = 0
            contentFailures = 0
            healthyMs = 0L
            lastHealthyMarkMs = 0L
            // Same tune-budget end as reportSuccess(): 60 s of
            // healthy playback means the tune is long over, even
            // if reportSuccess() was never called for this item.
            tuneDeadlineMs = 0L
        }
    }

    /** Milliseconds an item stays cooled for automatic retries (0 = free). */
    fun cooldownRemainingMs(itemId: String): Long {
        val until = cooldowns[itemId] ?: return 0L
        val left = until - nowMs()
        if (left <= 0L) {
            cooldowns.remove(itemId)
            return 0L
        }
        return left
    }
}
