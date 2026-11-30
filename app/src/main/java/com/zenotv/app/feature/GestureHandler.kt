package com.zenotv.app.feature

import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/**
 * MX-style gestures (plan §27, P0): full customizable gesture set.
 *  - Left half vertical drag  -> brightness
 *  - Right half vertical drag -> volume
 *  - Horizontal drag          -> seek, with preview
 *  - Double-tap left/right    -> -10 s / +10 s
 *  - Double-tap center        -> play / pause
 *  - Pinch                    -> zoom (aspect-ratio cycle)
 */
class GestureHandler(
    private val view: View,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onBrightnessChange(delta: Float)
        fun onVolumeChange(delta: Float)
        fun onSeekPreview(positionMs: Long)
        fun onSeekCommit(positionMs: Long)
        fun onSeekBy(deltaMs: Long)
        fun onTogglePlayPause()
        fun onZoomCycle()
        fun currentPositionMs(): Long
        fun durationMs(): Long
        fun currentBrightness(): Float
        fun currentVolume(): Float
        fun isLocked(): Boolean
    }

    private var dragMode: Int = 0 // 0 none, 1 brightness, 2 volume, 3 seek
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var seekStart = 0L
    private var seekPreview = 0L

    /** Drag-start threshold in px (10 dp, BUILD_SPEC rule 26). */
    private val thresholdPx: Float
        get() = DRAG_THRESHOLD_DP * view.resources.displayMetrics.density

    private val detector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (callbacks.isLocked()) return true
            val third = view.width / 3f
            when {
                e.x < third -> callbacks.onSeekBy(-10_000)
                e.x > third * 2 -> callbacks.onSeekBy(10_000)
                else -> callbacks.onTogglePlayPause()
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            return true // consumed by the activity (toggle HUD)
        }
    })

    private val scaleDetector = android.view.ScaleGestureDetector(
        view.context,
        object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleEnd(detector: android.view.ScaleGestureDetector) {
                if (!callbacks.isLocked()) callbacks.onZoomCycle()
            }
        }
    )

    init {
        view.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastY = event.y
                    downX = event.x
                    downY = event.y
                    dragMode = 0
                    seekStart = callbacks.currentPositionMs()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (callbacks.isLocked()) return@setOnTouchListener true
                    val dy = event.y - lastY
                    if (dragMode == 0) {
                        // Rule 26: no mode is chosen until the finger
                        // moved 10 dp — small jitters do nothing.
                        val totalDx = event.x - downX
                        val totalDy = event.y - downY
                        if (maxOf(abs(totalDx), abs(totalDy)) < thresholdPx) {
                            return@setOnTouchListener true
                        }
                        dragMode = if (abs(totalDx) > abs(totalDy)) 3
                        else if (event.x < view.width / 2f) 1 else 2
                    }
                    when (dragMode) {
                        1 -> {
                            callbacks.onBrightnessChange(-dy / view.height.toFloat())
                            lastY = event.y
                        }
                        2 -> {
                            callbacks.onVolumeChange(-dy / view.height.toFloat())
                            lastY = event.y
                        }
                        3 -> {
                            val duration = callbacks.durationMs()
                            if (duration > 0) {
                                // Horizontal drag: ±10 s per 10 dp of
                                // travel from the gesture start.
                                val deltaMs = horizontalSeekMs(
                                    event.x - downX,
                                    view.resources.displayMetrics.density
                                )
                                seekPreview = (seekStart + deltaMs).coerceIn(0, duration)
                                callbacks.onSeekPreview(seekPreview)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // Only commit a seek when the content HAS a
                    // duration (v1.0.4): on a live stream duration is
                    // 0, seekPreview stayed 0, and ACTION_UP committed
                    // a seek to 0 — jumping to the start of the live
                    // buffer for no reason.
                    if (dragMode == 3 && callbacks.durationMs() > 0) {
                        callbacks.onSeekCommit(seekPreview)
                    }
                    dragMode = 0
                }
            }
            true
        }
    }

    companion object {
        /** Drag-start threshold (BUILD_SPEC rule 26): 10 dp. */
        const val DRAG_THRESHOLD_DP = 10f

        /**
         * Horizontal-drag seek (rule 26): every full 10 dp of travel
         * is ±10 s (truncated toward zero — under one step is no
         * seek). Pure function, unit-tested by the self-test.
         */
        fun horizontalSeekMs(dxPx: Float, density: Float): Long {
            if (density <= 0f) return 0L
            val steps = (dxPx / (DRAG_THRESHOLD_DP * density)).toLong()
            return steps * 10_000L
        }

        /** Apply a brightness delta to the window (0.01..1). */
        fun applyBrightness(
            window: android.view.Window, current: Float, delta: Float
        ): Float {
            val next = (current + delta).coerceIn(0.01f, 1f)
            val lp = window.attributes
            lp.screenBrightness = next
            window.attributes = lp
            return next
        }
    }
}
