package com.zenotv.app.player

import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceView

/**
 * T-126 — Automatic frame-rate matching (AFR).
 *
 * When the content frame rate is known, the display is asked to
 * run at it (24 fps film → 24 Hz, 25 fps TV → 25/50 Hz, 30 fps →
 * 30/60 Hz) via `Surface.setFrameRate` (API 30+), so motion stays
 * smooth instead of juddering on a 60 Hz panel. Requests are
 * debounced 1200 ms: a rate change that arrives within 1200 ms of
 * the previous applied rate is ignored (channel zaps and format
 * probes must not flicker the display). Below API 30, or when the
 * rate is unknown (≤0), nothing happens — never a crash, never a
 * forced mode.
 */
class FrameRateMatcher(
    private val surfaceView: SurfaceView?,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    companion object {
        /** Debounce between two applied rate changes. */
        const val DEBOUNCE_MS = 1_200L
    }

    private var lastAppliedFps: Float = -1f
    private var lastApplyMs: Long = 0L

    /** The content frame rate, as the engine reports it. Pure. */
    fun normalizedFps(rawFps: Float): Float = when {
        rawFps <= 0f -> -1f
        rawFps in 23.9f..24.1f -> 24f
        rawFps in 24.9f..25.1f -> 25f
        rawFps in 29.9f..30.1f -> 30f
        rawFps in 49.9f..50.1f -> 50f
        rawFps in 59.9f..60.1f -> 60f
        else -> rawFps
    }

    /** Apply the rate (debounced). Returns true when applied. */
    fun match(rawFps: Float): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val fps = normalizedFps(rawFps)
        if (fps <= 0f) return false
        val now = nowMs()
        if (fps == lastAppliedFps && now - lastApplyMs < DEBOUNCE_MS) return false
        val surface = surfaceView?.holder?.surface ?: return false
        return try {
            surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            lastAppliedFps = fps
            lastApplyMs = now
            true
        } catch (_: Exception) {
            false
        }
    }

    fun reset() {
        lastAppliedFps = -1f
        lastApplyMs = 0L
    }
}
