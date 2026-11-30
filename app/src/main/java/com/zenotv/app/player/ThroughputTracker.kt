package com.zenotv.app.player

/**
 * ThroughputTracker (T-25, Worker E): periodic throughput
 * measurement with 0.5/0.5 smoothing (new/old).
 *
 * Fed with the cumulative bytes pulled since prepare (the
 * ExoEngine byte counter); sampled every ~500 ms from the
 * engine's existing position loop. The smoothed estimate is
 * saved by the caller about every 5 s (Prefs
 * `saved_bandwidth_bps`) and read back at start as the initial
 * estimate. Measurement only — it never decides a quality step
 * (the coach's "highest quality always" order forbids that).
 *
 * Pure Kotlin, no Context: fully unit-testable with an injected
 * clock. All rates are bits per second.
 */
class ThroughputTracker(private val clock: () -> Long = System::currentTimeMillis) {

    /** Smoothed estimate, bits per second (0 = no sample yet). */
    var smoothedBps: Double = 0.0
        private set

    /** Instant rate of the last sample, bits per second. */
    var lastInstantBps: Double = 0.0
        private set

    private var lastBytes: Long = -1L
    private var lastSampleMs: Long = -1L

    /**
     * Feed the cumulative byte count. Returns the smoothed
     * estimate after this sample. The first sample only arms
     * the tracker (no rate can be computed from one point).
     * The delta is always taken BEFORE the stored baseline
     * moves, so a sample is never silently zero.
     */
    fun sample(totalBytes: Long, nowMs: Long = clock()): Double {
        if (lastBytes < 0L || lastSampleMs < 0L) {
            lastBytes = totalBytes
            lastSampleMs = nowMs
            return smoothedBps
        }
        val dtMs = nowMs - lastSampleMs
        val deltaBytes = (totalBytes - lastBytes).coerceAtLeast(0L)
        lastBytes = totalBytes
        lastSampleMs = nowMs
        if (dtMs <= 0L) return smoothedBps
        val instant = deltaBytes * 8.0 * 1000.0 / dtMs.toDouble()
        lastInstantBps = instant
        smoothedBps = if (smoothedBps <= 0.0) instant
        else 0.5 * instant + 0.5 * smoothedBps
        return smoothedBps
    }

    fun reset() {
        smoothedBps = 0.0
        lastInstantBps = 0.0
        lastBytes = -1L
        lastSampleMs = -1L
    }
}
