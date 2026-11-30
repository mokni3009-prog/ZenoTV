package com.zenotv.app.player

/**
 * T-053 — Stall watchdog (pure, testable). Separate from the existing
 * 8 s freeze watchdog in StabilityManager: this one watches two
 * distinct failure modes on 1 s samples fed by the caller:
 *  - Buffering (spinner, no frame) for [BUFFERING_LIMIT_S] seconds.
 *  - Frozen picture (frame shown, position not advancing) for
 *    [FROZEN_LIMIT_S] seconds.
 * Either one means the stream is stalled and the coordinator should
 * act (buffer failover / engine switch), instead of waiting for the
 * player to report an error that may never come.
 *
 * The caller samples once per second with the current facts; the
 * watchdog keeps the counters. Reset on every tune / seek.
 */
class StallWatchdog {

    companion object {
        /** Buffering with no frame for this long = stalled. */
        const val BUFFERING_LIMIT_S = 20

        /** Picture frozen (position not advancing) this long = stalled. */
        const val FROZEN_LIMIT_S = 10
    }

    enum class Verdict { OK, STALLED_BUFFERING, STALLED_FROZEN }

    private var bufferingSeconds: Int = 0
    private var frozenSeconds: Int = 0
    private var lastPositionMs: Long = -1L

    fun reset() {
        bufferingSeconds = 0
        frozenSeconds = 0
        lastPositionMs = -1L
    }

    /**
     * @param buffering true while the player reports buffering / rebuffering.
     * @param positionMs current playback position (advances while playing).
     * @param playing true while the player state is Playing (not paused).
     */
    fun sample(buffering: Boolean, positionMs: Long, playing: Boolean): Verdict {
        if (!playing) {
            bufferingSeconds = 0
            frozenSeconds = 0
            lastPositionMs = positionMs
            return Verdict.OK
        }
        if (buffering) {
            bufferingSeconds += 1
            frozenSeconds = 0
            lastPositionMs = positionMs
            return if (bufferingSeconds >= BUFFERING_LIMIT_S) Verdict.STALLED_BUFFERING else Verdict.OK
        }
        bufferingSeconds = 0
        if (lastPositionMs >= 0 && positionMs <= lastPositionMs) {
            frozenSeconds += 1
            if (frozenSeconds >= FROZEN_LIMIT_S) return Verdict.STALLED_FROZEN
        } else {
            frozenSeconds = 0
        }
        lastPositionMs = positionMs
        return Verdict.OK
    }
}
