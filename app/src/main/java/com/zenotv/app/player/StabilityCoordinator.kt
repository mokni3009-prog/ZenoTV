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
 *     timeout) is NEVER retried on the same engine — it goes
 *     straight to the switch-or-give-up path. Re-preparing a frozen
 *     engine cannot help.
 *     T-06 (Worker E, 2026-11-30) REPLACES this rule for the
 *     watchdog Freeze only, as a three-rung ladder: freeze 1 =
 *     light reconnect (same engine), freeze 2 = new decoder +
 *     new surface (same engine type), freeze 3 = the other
 *     engine. A light reconnect is not a re-prepare of the
 *     frozen decoder, so it does not contradict the rule's
 *     intent; a prepare timeout still switches straight away,
 *     and single-engine mode still gives up straight away.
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
 * The clock is injectable ([clock]) so the tune budget (T-04) and
 * the healthy reset (T-30) are testable without waiting.
 */
class StabilityCoordinator(private val clock: () -> Long = System::currentTimeMillis) {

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

        /** Mode of a source: live flag first, then local schemes. */
        fun modeFor(source: PlaySource): PlaybackMode = when {
            source.isLive -> PlaybackMode.LIVE
            source.uri.startsWith("file:") ||
                source.uri.startsWith("content:") ||
                !source.uri.contains("://") -> PlaybackMode.LOCAL
            else -> PlaybackMode.VOD
        }

        /** T-04: total tune budget per item (internal, no UI). */
        const val TUNE_BUDGET_MS = 30_000L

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

        /** GiveUp display keys (the controller maps them to the
         *  French strings — the coordinator never holds UI text). */
        const val DISPLAY_SLOW_CONNECTION = "slow_connection"
        const val DISPLAY_DECODER_BUSY = "decoder_busy"
        const val DISPLAY_TUNE_TIMEOUT = "tune_timeout"
    }

    sealed class Signal {
        data class EngineError(
            val error: PlaybackError,
            val message: String,
            /** T-02/T-03: HTTP status when ExoPlayer exposed it
             *  (VLC/mpv cannot — their errors stay plain). */
            val httpStatus: Int? = null,
            /** T-02: Retry-After in seconds, when the server sent one. */
            val retryAfterSec: Long? = null,
            /** T-13: bytes pulled since prepare (-1 = unknown). */
            val bytesPulled: Long = -1L,
            /** T-13: average bitrate since prepare, bps (-1 = unknown). */
            val avgBps: Long = -1L
        ) : Signal()

        object Freeze : Signal()
        object PrepareTimeout : Signal()
        /** T-27: [receivingData] = the buffer was still growing at the last poll. */
        data class Stalled(val receivingData: Boolean = false) : Signal()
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
         *  executes the action — never frozen into the decision. */
        data class RetrySameEngine(
            override val token: Long,
            val backoffMs: Long,
            val atLiveEdge: Boolean
        ) : Action()

        /** Layer 3: switch to [next] — up to twice per item
         *  (EXO -> VLC -> MPV). Never in single-engine mode.
         *  [freshManifest] (T-08): the new engine must re-read
         *  the manifest (new segment tokens). [rejoinViaPanel]
         *  (T-29): re-read the channel address from the database
         *  before preparing the new engine. */
        data class SwitchEngine(
            override val token: Long,
            val next: EngineId,
            val atLiveEdge: Boolean,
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
            override val token: Long,
            val backoffMs: Long
        ) : Action()

        /** T-27: wait [waitMs] while data is arriving, then
         *  re-check progress before escalating. */
        data class Wait(override val token: Long, val waitMs: Long) : Action()

        /** Offline: wait for the network; retry fires on return. */
        data class DeferUntilNetwork(override val token: Long) : Action()

        /** Terminal: all three engines failed — one honest error.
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
            is RetrySameEngine -> "retry+${if (atLiveEdge) "live-edge" else "position"}"
            is SwitchEngine -> "switch->${next.name}"
            is RebuildDecoderSurface -> "rebuild-decoder-surface"
            is ReprepareWithoutPreroll -> "reprepare-no-preroll"
            is Wait -> "wait+${waitMs}ms"
            is DeferUntilNetwork -> "defer-network"
            is GiveUp -> "give-up"
            is None -> "none"
        }
    }

    private var mode: PlaybackMode = PlaybackMode.VOD
    private var currentItemId: String? = null
    private var currentUri: String? = null
    private var currentEngine: EngineId = EngineId.EXO
    private var networkClass: StabilityManager.NetworkClass =
        StabilityManager.NetworkClass.FAST

    private var silentRetries = 0
    private var switchedOnce = false
    private var switchedTwice = false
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

    /** T-04: absolute tune deadline for the current item. */
    private var tuneDeadlineMs: Long = 0L
    /** T-30: healthy-playback accumulator (see [markHealthy]). */
    private var healthyMs: Long = 0L
    private var lastHealthyMarkMs: Long = 0L

    /** T-24: provider lessons (60 s path / 5 min host, plan 37/38). */
    val lessons = ProviderLessons(clock)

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

    /** Start of a new item: mode, engine, budgets reset. */
    fun start(source: PlaySource, firstEngine: EngineId) {
        mode = modeFor(source)
        currentItemId = source.id
        currentUri = source.uri
        currentEngine = firstEngine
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
        switchedOnce = false
        switchedTwice = false
        failedPairs.clear()
        inFlight = null
        deferredRetryPending = false
        tuneDeadlineMs = clock() + TUNE_BUDGET_MS
        healthyMs = 0L
        lastHealthyMarkMs = 0L
    }

    /** True while the coordinator has no item (idle / stopped). */
    fun isIdle(): Boolean = currentItemId == null

    /** True while a recovery action is in flight (preload gate). */
    fun isBusy(): Boolean = inFlight != null

    /** Stop: forget the item (the controller also releases the engine). */
    fun stop() {
        currentItemId = null
        currentUri = null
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

    /**
     * T-17/T-30 — the item is playing again: the error counters
     * reset, so a long healthy run followed by one error does not
     * find the retry budget already spent. Called by the
     * controller at the first READY / first frame.
     *
     * v1.0.6 fix (harness catch): the tune budget (T-04) covers
     * start() -> first frame ONLY. Once the first frame arrived
     * the tune is over — the deadline is cleared here, or an
     * error after an hour of healthy playback would wrongly
     * give up with "tune_timeout" instead of retrying.
     */
    fun reportSuccess() {
        silentRetries = 0
        consecutiveErrors = 0
        freezeCount = 0
        contentFailures = 0
        deadlineMisses = 0
        healthyMs = 0L
        lastHealthyMarkMs = 0L
        tuneDeadlineMs = 0L
    }

    /**
     * T-30 — called by the controller on every position tick
     * while Playing without error: 60 s of continuous healthy
     * playback resets the retry counters (same effect as
     * [reportSuccess], but time-based, not event-based).
     */
    fun markHealthy(nowMs: Long = clock()) {
        if (currentItemId == null) return
        if (lastHealthyMarkMs == 0L) {
            lastHealthyMarkMs = nowMs
            return
        }
        healthyMs += (nowMs - lastHealthyMarkMs).coerceAtLeast(0L)
        lastHealthyMarkMs = nowMs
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

    /** T-04: extend the tune deadline (T-02 Retry-After). */
    fun postponeDeadline(extraMs: Long) {
        tuneDeadlineMs += extraMs.coerceAtLeast(0L)
    }

    private fun budgetExpired(): Boolean =
        tuneDeadlineMs > 0L && clock() > tuneDeadlineMs

    fun onSignal(signal: Signal): Action {
        val itemId = currentItemId ?: return Action.None()
        return when (signal) {
            // --- User wins (rule 1): cancel any pending automatic action.
            is Signal.UserSeek, is Signal.UserSwitchEngine, is Signal.UserPause -> {
                inFlight = null
                deferredRetryPending = false
                if (signal is Signal.UserSwitchEngine) {
                    // A manual switch resets the automatic budget
                    // (both switches — the chain starts over).
                    switchedOnce = false
                    switchedTwice = false
                }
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
                    val backoff = StabilityManager.RETRY_BACKOFF_BASE_MS *
                        (1L shl (silentRetries - 1).coerceAtLeast(0))
                    newAction(Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE))
                } else {
                    Action.None()
                }
            }
            // --- One action at a time (rule 3): coalesce duplicates.
            else -> {
                if (inFlight != null) return Action.None()
                // T-04: the total tune budget covers retries +
                // switches from start() to the first frame.
                if (budgetExpired()) {
                    return newAction(
                        Action.GiveUp(
                            0L, "Tune budget expired",
                            DISPLAY_TUNE_TIMEOUT
                        )
                    )
                }
                when (signal) {
                    is Signal.EngineError -> decideEngineError(itemId, signal)
                    is Signal.Stalled -> decideStalled(itemId, signal)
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
            is Action.DeferUntilNetwork -> action.copy(token = nextToken++)
            is Action.GiveUp -> action.copy(token = nextToken++)
            is Action.None -> action
        }
        if (withToken !is Action.None) inFlight = withToken
        return withToken
    }

    private fun decideEngineError(itemId: String, signal: Signal.EngineError): Action {
        val error = signal.error
        val message = signal.message
        // T-26: decoder exhaustion is terminal with an explicit
        // message — no blind retry on a dead decoder pool.
        if (error == PlaybackError.DECODER_EXHAUSTED) {
            return newAction(
                Action.GiveUp(0L, message, DISPLAY_DECODER_BUSY)
            )
        }
        // T-13: enough bytes at a slow rate, no HTTP error — the
        // connection is too slow for this stream; skipping the
        // list would be dishonest, so stop with a clear message.
        if (signal.bytesPulled >= SLOW_CONNECTION_MIN_BYTES &&
            signal.avgBps in 1 until SLOW_CONNECTION_MAX_BPS &&
            signal.httpStatus == null
        ) {
            return newAction(
                Action.GiveUp(0L, message, DISPLAY_SLOW_CONNECTION)
            )
        }
        // Terminal errors (rule 2): never retry, never switch —
        // except DRM (T-17): a DRM error on a non-Exo engine goes
        // to ExoPlayer once (the only engine that can do DRM);
        // on Exo it is terminal, as before.
        if (error == PlaybackError.DRM) {
            if (currentEngine != EngineId.EXO && !singleEngineMode && !drmSwitched) {
                drmSwitched = true
                // The engine that just failed on DRM can never
                // play this item — never switch back to it.
                excludedEngines += currentEngine
                currentEngine = EngineId.EXO
                return newAction(
                    Action.SwitchEngine(0L, EngineId.EXO, mode == PlaybackMode.LIVE)
                )
            }
            return newAction(Action.GiveUp(0L, message))
        }
        if (error == PlaybackError.SOURCE_NOT_FOUND) {
            return newAction(Action.GiveUp(0L, message))
        }
        // T-02: 429 with Retry-After — honour the server's delay
        // and extend the tune budget by the same amount. A 429 is
        // an account refusal, never a format lesson (T-24).
        if (signal.httpStatus == 429) {
            val waitMs = (signal.retryAfterSec ?: 0L) * 1000L
            if (waitMs > 0) postponeDeadline(waitMs)
            if (silentRetries < StabilityManager.MAX_SILENT_RETRIES) {
                silentRetries++
                consecutiveErrors++
                val backoff = if (waitMs > 0) waitMs
                else StabilityManager.RETRY_BACKOFF_BASE_MS *
                    (1L shl (silentRetries - 1).coerceAtLeast(0))
                return newAction(
                    Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE)
                )
            }
            return switchOrGiveUp(itemId, message)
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
            // Second 458: fall through to the normal path below.
        }
        val isNetworkError = error == PlaybackError.NETWORK
        val isContentError = error == PlaybackError.CORRUPT_FILE ||
            error == PlaybackError.UNSUPPORTED_CODEC
        // T-12: explicit content-failure counter. At 2, no more
        // same-engine retry, and the failed engines are never
        // tried again for this item. Two codec failures on two
        // engines = the decoders are exhausted (T-26).
        if (isContentError) {
            contentFailures++
            contentFailedEngines += currentEngine
            if (error == PlaybackError.UNSUPPORTED_CODEC) {
                codecFailedEngines += currentEngine
                if (codecFailedEngines.size >= 2) {
                    return newAction(
                        Action.GiveUp(0L, message, DISPLAY_DECODER_BUSY)
                    )
                }
            }
            if (contentFailures >= MAX_CONTENT_FAILURES) {
                return switchOrGiveUp(itemId, message, isFormatError = true)
            }
        }
        // Layer 1: silent retry — network errors only, network modes only.
        if (isNetworkError && mode != PlaybackMode.LOCAL &&
            isActive(mode, Mechanism.SILENT_RETRY)
        ) {
            // Rule 5: offline defers the retry without burning budget.
            if (networkClass == StabilityManager.NetworkClass.OFFLINE) {
                deferredRetryPending = true
                return newAction(Action.DeferUntilNetwork(0L))
            }
            if (silentRetries < StabilityManager.MAX_SILENT_RETRIES) {
                silentRetries++
                consecutiveErrors++
                val backoff = StabilityManager.RETRY_BACKOFF_BASE_MS *
                    (1L shl (silentRetries - 1).coerceAtLeast(0))
                return newAction(
                    Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE)
                )
            }
            // Budget spent: fall through to the switch.
        }
        // Layer 3: switch once per item (session blacklist).
        return switchOrGiveUp(itemId, message, isFormatError = isContentError)
    }

    /** T-27: a stall with data still arriving waits 3 s first. */
    private fun decideStalled(itemId: String, signal: Signal.Stalled): Action {
        if (signal.receivingData && !waitUsed) {
            waitUsed = true
            return newAction(Action.Wait(0L, STALL_WAIT_MS))
        }
        return decideEngineError(
            itemId,
            Signal.EngineError(PlaybackError.NETWORK, "Stalled")
        )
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

    private fun decideUnresponsive(itemId: String, message: String): Action {
        // Rule 4: a frozen engine is never retried on itself.
        return switchOrGiveUp(itemId, message)
    }

    private fun switchOrGiveUp(
        itemId: String,
        message: String,
        isFormatError: Boolean = false,
        freshManifest: Boolean = false,
        rejoinViaPanel: Boolean = false
    ): Action {
        // T-24: a format failure teaches a lesson (never an
        // account refusal — 403/429/458 never reach here as a
        // format error; they return earlier).
        if (isFormatError) {
            currentUri?.let { uri ->
                lessons.rememberFailedPath(uri)
                lessons.rememberFailedHost(uri)
            }
        }
        // Strict single-engine rule (plan §6): the forced engine is
        // the only one. Any switch here would violate it.
        if (singleEngineMode) {
            return newAction(Action.GiveUp(0L, message))
        }
        val pair = itemId to currentEngine
        if (pair !in failedPairs && (!switchedOnce || !switchedTwice)) {
            failedPairs += pair
            if (!switchedOnce) switchedOnce = true else switchedTwice = true
            // T-12: never switch back to an engine that already
            // failed on content for this item — and never back to
            // an engine excluded by a DRM failure (T-17).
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
        return newAction(Action.GiveUp(0L, message))
    }

    /** The controller updates the engine after a manual switch. */
    fun setCurrentEngine(engine: EngineId) {
        currentEngine = engine
    }
}
