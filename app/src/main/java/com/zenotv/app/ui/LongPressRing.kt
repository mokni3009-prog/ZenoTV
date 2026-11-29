package com.zenotv.app.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import com.zenotv.app.R
import java.util.WeakHashMap

/**
 * Long-press progress ring (control plan §6.1 + rule 13 / §7.1.6):
 * while the user holds a list item, a gold ring fills around it
 * over exactly 500 ms, so the press is visibly "detected" before
 * the management dialog / context menu opens. Moving more than
 * 10 dp cancels it; releasing cancels it; the ring never changes
 * what the press does — the framework's own long-click still fires
 * at 500 ms, this only draws the progress.
 *
 * Touch and remote agree: a long Enter on a focused row fires the
 * view's OnLongClickListener, which goes through the same [attach]
 * call. The touch ring starts on ACTION_DOWN (below); the remote
 * ring starts in FullScreenActivity.dispatchKeyEvent on the first
 * Enter / DPAD_CENTER key-down, on the focused row only when that
 * row is ring-attached — so the 2 s unlock hold in the player
 * (its own long-click, not attach()) never shows a 500 ms ring.
 */
object LongPressRing {

    /** Long-press duration, control plan §6.1: exactly 500 ms. */
    const val DURATION_MS = 500L

    /** Movement that cancels the press (control plan §6.1: > 10 px,
     *  read as 10 dp — the prototype's CSS px). */
    private const val MOVE_CANCEL_DP = 10f

    private val animators = WeakHashMap<View, ValueAnimator>()
    private val downPoints = WeakHashMap<View, Pair<Float, Float>>()

    /**
     * Attach the ring to a row view. [onLongPress] is the view's
     * long-click handler (its Boolean return is preserved: true
     * consumes the press, so no click follows it).
     */
    fun attach(view: View, onLongPress: () -> Boolean) {
        view.setTag(R.id.long_press_ring_attached, true)
        view.setOnLongClickListener { onLongPress() }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downPoints[v] = event.x to event.y
                    start(v)
                    false // do not consume: click / long-click still work
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = MOVE_CANCEL_DP * v.resources.displayMetrics.density
                    val down = downPoints[v]
                    if (down != null &&
                        (kotlin.math.abs(event.x - down.first) > slop ||
                            kotlin.math.abs(event.y - down.second) > slop)
                    ) {
                        cancel(v)
                    }
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancel(v)
                    false
                }
                else -> false
            }
        }
    }

    /**
     * Start the ring on a view (remote path: FullScreenActivity
     * calls this on the first Enter / DPAD_CENTER key-down; the
     * framework fires the view's long-click at 500 ms).
     */
    fun start(view: View) {
        cancel(view)
        val density = view.resources.displayMetrics.density
        val ring = RingDrawable(density)
        view.foreground = ring
        val animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                ring.sweep = it.animatedValue as Float
                ring.invalidateSelf()
            }
        }
        animators[view] = animator
        animator.start()
    }

    /** Hide the ring and stop its animation (release / move / rebind). */
    fun cancel(view: View) {
        animators.remove(view)?.cancel()
        downPoints.remove(view)
        if (view.foreground is RingDrawable) view.foreground = null
    }

    /** Gold arc that fills clockwise around the view bounds. */
    private class RingDrawable(density: Float) : Drawable() {
        var sweep: Float = 0f

        private val stroke = 3f * density
        private val inset = stroke / 2f + 2f * density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = UiTheme.goldInt
            alpha = 60
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = UiTheme.goldInt
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }

        override fun draw(canvas: Canvas) {
            val rect = RectF(bounds).apply { inset(inset, inset) }
            canvas.drawOval(rect, trackPaint)
            if (sweep > 0f) canvas.drawArc(rect, -90f, sweep, false, arcPaint)
        }

        override fun setAlpha(alpha: Int) {
            arcPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            arcPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
