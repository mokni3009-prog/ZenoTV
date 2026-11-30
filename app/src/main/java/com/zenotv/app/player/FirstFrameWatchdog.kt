package com.zenotv.app.player

/**
 * T-017 — First-frame watchdog (iqtvlite pattern: first frame is the
 * user's first proof of life; p50 reference 1.2 s).
 *
 * Arms on every tune (prepare). If no first frame arrives within
 * [TIMEOUT_MS], the tune is declared failed and the coordinator is
 * asked for ONE retry; a second timeout on the same tune gives up.
 * The [generation] stamp (one per tune, incremented by the caller)
 * makes stale timeouts harmless: a timeout from an abandoned tune
 * can never kill the tune that replaced it.
 *
 * Pure state machine — the caller drives the clock (its own Handler
 * posts [check] after the timeout) and feeds [onFirstFrame].
 */
class FirstFrameWatchdog(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        /** Flat fallback (8 s without a first frame = failed tune).
         *  T-039 supersedes it: the controller now waits
         *  [com.zenotv.app.player.StabilityManager.firstFrameTimeoutMs]
         *  (9.5 s HTTP / 12 s UDP-RTSP-RTP) per protocol. */
        const val TIMEOUT_MS = 8_000L
    }

    private var generation: Long = 0L
    private var armedAtMs: Long = 0L
    private var firstFrameSeen: Boolean = false
    private var retryUsed: Boolean = false

    /** Arm for a new tune. Returns the generation stamp for this tune. */
    fun arm(): Long {
        generation += 1
        armedAtMs = nowMs()
        firstFrameSeen = false
        retryUsed = false
        return generation
    }

    fun onFirstFrame() {
        firstFrameSeen = true
    }

    fun isArmed(): Boolean = !firstFrameSeen

    /**
     * Called when the timeout fires. Returns the generation it applies
     * to, or null when it is stale (wrong generation) or a frame already
     * arrived. [retryAllowed] is true only while the one retry is free.
     */
    fun onTimeout(generation: Long): TimeoutResult? {
        if (generation != this.generation) return null
        if (firstFrameSeen) return null
        if (retryUsed) return TimeoutResult(generation, retryAllowed = false)
        retryUsed = true
        return TimeoutResult(generation, retryAllowed = true)
    }

    data class TimeoutResult(val generation: Long, val retryAllowed: Boolean)
}
