package com.zenotv.app.player

/**
 * T-049 — Black-frame watchdog (pure decision logic).
 *
 * A stream that plays "successfully" while showing only black is a
 * dead stream the player will never report. The caller samples the
 * picture every 2 s (starting 3 s after the first frame) and feeds
 * the mean luma (0..255) plus a motion ratio (fraction of pixels
 * changed since the previous sample, 0..1). A frame is "black and
 * still" when luma < 10 and motion < 1% (delta 24 on the mean
 * absolute pixel difference scale the sampler uses); three such
 * samples in a row mean the picture is dead and the coordinator
 * should switch source/engine.
 *
 * The sampler itself lives in the player layer (PixelCopy on the
 * player SurfaceView); this class only decides. When the sampler is
 * unavailable the watchdog never fires — documented, never fatal.
 */
class BlackFrameWatchdog {

    companion object {
        /** Mean luma below this = black. */
        const val LUMA_THRESHOLD = 10.0

        /** Motion below this fraction = still. */
        const val MOTION_THRESHOLD = 0.01

        /** Consecutive black-and-still samples before declaring dead. */
        const val CONSECUTIVE_LIMIT = 3
    }

    private var consecutive: Int = 0

    fun reset() {
        consecutive = 0
    }

    /**
     * @param meanLuma mean luminance of the sampled frame (0..255).
     * @param motionRatio fraction of pixels changed since last sample (0..1).
     * @return true when the picture is declared dead.
     */
    fun sample(meanLuma: Double, motionRatio: Double): Boolean {
        if (meanLuma < LUMA_THRESHOLD && motionRatio < MOTION_THRESHOLD) {
            consecutive += 1
            return consecutive >= CONSECUTIVE_LIMIT
        }
        consecutive = 0
        return false
    }
}
