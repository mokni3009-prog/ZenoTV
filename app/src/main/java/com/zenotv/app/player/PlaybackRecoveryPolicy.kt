package com.zenotv.app.player

/**
 * T-018 — Staged playback-recovery policy (SwiftTV, Apache 2.0 —
 * pattern quoted with attribution; constants are SwiftTV's).
 *
 * Live playback recovery, in order:
 *  1. Resync to the live edge (up to 2 times) when the player falls
 *     behind the live window.
 *  2. One reconnect after 800 ms, only when the stream already played
 *     for at least 10 s (a stream that never started is not "recovered",
 *     it is a failed tune — the ladder owns that).
 *  3. Fail and cool down (T-040 graded cooldown) — no more automatic
 *     attempts for this source until the cooldown expires.
 *
 * Startup reconnect: one reconnect after 350 ms when playback fails
 * during startup (before 10 s of play).
 *
 * Pure decisions only: the coordinator feeds the facts in, the policy
 * returns what to do next. No Android, no I/O.
 */
object PlaybackRecoveryPolicy {

    /** Reconnect delay once playback was already established. */
    const val RECONNECT_DELAY_MS = 800L

    /** Reconnect delay for a failure during startup. */
    const val STARTUP_RECONNECT_DELAY_MS = 350L

    /** A stream counts as "established" after this much play. */
    const val ESTABLISHED_MS = 10_000L

    /** Max live-edge resyncs before moving to reconnect/fail. */
    const val MAX_RESYNCS = 2

    /** Max reconnects per tune. */
    const val MAX_RECONNECTS = 1

    enum class Next { RESYNC_LIVE_EDGE, RECONNECT, FAIL }

    /**
     * @param behindLiveWindow true when the error is BEHIND_LIVE_WINDOW.
     * @param playedMs how long this tune already played (0 = never started).
     * @param resyncsDone live-edge resyncs already used this tune.
     * @param reconnectsDone reconnects already used this tune.
     *
     * Established playback (≥10 s) resyncs to the live edge first,
     * then reconnects once; a failure during startup reconnects
     * once after 350 ms. When both are spent, the tune fails and
     * cools down (T-040) — the ladder owns any further attempt.
     */
    fun next(
        behindLiveWindow: Boolean,
        playedMs: Long,
        resyncsDone: Int,
        reconnectsDone: Int
    ): Next {
        if (behindLiveWindow && resyncsDone < MAX_RESYNCS) return Next.RESYNC_LIVE_EDGE
        if (reconnectsDone < MAX_RECONNECTS) return Next.RECONNECT
        return Next.FAIL
    }

    /** Delay for a reconnect: 800 ms established, 350 ms at startup. */
    fun reconnectDelayMs(playedMs: Long): Long =
        if (playedMs >= ESTABLISHED_MS) RECONNECT_DELAY_MS else STARTUP_RECONNECT_DELAY_MS
}

/**
 * T-040 — Graded cooldown for a dead stream (SwiftTV pattern):
 * the more consecutive failures of the same source, the longer it
 * rests before automatic retries touch it again. A user zap is never
 * blocked by this — the cooldown only gates *automatic* retries and
 * source ranking (T-041).
 */
object StreamCooldown {
    /** Cooldown by consecutive-failure count: 2 min, 10 min, 30 min. */
    fun cooldownMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 1 -> 2 * 60_000L
        consecutiveFailures == 2 -> 10 * 60_000L
        else -> 30 * 60_000L
    }
}
