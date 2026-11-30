package com.zenotv.app.player

/**
 * PlayerBudget (T-21, Worker E): buffer slices by device RAM.
 *
 * mpv tiers (demuxer-max-bytes / readahead / cache-secs):
 *  <3 GB  -> 48 MiB / 10 s / 30 s
 *  <6 GB  -> 128 MiB / 30 s / 60 s
 *  >=6 GB -> 256 MiB / 60 s / 120 s
 *
 * For LIVE, `MpvLiveBuffer` (study) rules instead: readahead ==
 * cache == the live-latency seconds (from the live target
 * offset) — the tier table governs VOD/films and the ceilings.
 *
 * ExoPlayer: the target buffer bytes are capped at heap/4
 * (ActivityManager.memoryClass). A film resumes 3 s after an
 * underrun ([FILM_RESUME_AFTER_REBUFFER_MS]).
 *
 * Pure Kotlin, no Context: fully unit-testable.
 */
object PlayerBudget {

    data class MpvBudget(
        val demuxerMaxBytes: Long,
        val readaheadSecs: Int,
        val cacheSecs: Int
    )

    private const val GB = 1024L * 1024 * 1024
    private const val MIB = 1024L * 1024

    /** Critical-memory floor (T-21): shrink to 24 MiB on
     *  TRIM_MEMORY_RUNNING_CRITICAL until the next prepare. */
    const val CRITICAL_MEMORY_MAX_BYTES: Long = 24L * MIB

    /** Resume a film 3 s after an underrun (T-21). */
    const val FILM_RESUME_AFTER_REBUFFER_MS: Int = 3_000

    fun mpvBudget(totalMemBytes: Long, isLive: Boolean, liveOffsetSecs: Int): MpvBudget {
        val base = when {
            totalMemBytes > 0 && totalMemBytes < 3 * GB ->
                MpvBudget(48 * MIB, 10, 30)
            totalMemBytes > 0 && totalMemBytes < 6 * GB ->
                MpvBudget(128 * MIB, 30, 60)
            else -> MpvBudget(256 * MIB, 60, 120)
        }
        // LIVE: readahead == cache == latency seconds (the tier
        // table still caps the demuxer bytes).
        return if (isLive) base.copy(
            readaheadSecs = liveOffsetSecs.coerceIn(5, 15),
            cacheSecs = liveOffsetSecs.coerceIn(5, 15)
        ) else base
    }

    /**
     * ExoPlayer target buffer bytes: heap/4, floored at 16 MiB
     * (a tiny heap must still play) and capped at 256 MiB (a
     * huge heap must not reserve a whole film). 0 / negative
     * memoryClass = unknown -> 0 (caller keeps LENGTH_UNSET).
     */
    fun exoTargetBufferBytes(memoryClassMb: Int): Long {
        if (memoryClassMb <= 0) return 0L
        val heapQuarter = memoryClassMb.toLong() * MIB / 4
        return heapQuarter.coerceIn(16 * MIB, 256 * MIB)
    }
}
