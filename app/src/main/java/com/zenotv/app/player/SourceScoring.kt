package com.zenotv.app.player

/**
 * T-041 — Source ranking score (iqtvlite pattern, studied only).
 *
 * A source that played well before ranks above one that never did;
 * the score is computed from the facts the app already records:
 *
 *   score = reliability × 10000
 *         − firstFrameMs × 0.2
 *         − (rebufferMs / playedMs) × 2000
 *         + min(playedMs, 60_000) × 0.01
 *
 * reliability starts at 0.65 (an untested source is neither trusted
 * nor punished). The score only orders *automatic* choices (failover
 * ranking, T-129); a user zap always plays what the user picked.
 * Pure function — the caller persists the counters.
 */
object SourceScoring {

    /** Reliability of a source with no history yet. */
    const val DEFAULT_RELIABILITY = 0.65f

    fun score(
        reliability: Float,
        firstFrameMs: Long,
        rebufferMs: Long,
        playedMs: Long
    ): Double {
        val rebufferRatio = if (playedMs > 0) rebufferMs.toDouble() / playedMs else 0.0
        return reliability.toDouble() * 10_000.0 -
            firstFrameMs * 0.2 -
            rebufferRatio * 2_000.0 +
            minOf(playedMs, 60_000L) * 0.01
    }

    /** Reliability after a tune: +0.1 on a clean play, −0.2 on failure. */
    fun reliabilityAfter(was: Float, cleanPlay: Boolean): Float =
        if (cleanPlay) (was + 0.1f).coerceAtMost(1f)
        else (was - 0.2f).coerceAtLeast(0f)
}
