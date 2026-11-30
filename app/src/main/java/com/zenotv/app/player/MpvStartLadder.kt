package com.zenotv.app.player

/**
 * T-016 — mpv start-failure ladder (controller-driven; the engine
 * only applies the options of the step it is given before prepare).
 * Used when mpv fails to start a stream at all (before any frame):
 * each step changes exactly one thing, cheapest first, and the
 * engine is re-prepared on the same source. When the steps run out,
 * the coordinator switches engine.
 *
 * Steps, in order:
 *  1. FORMAT_SWAP — same stream in the other container (.m3u8 ⇄ .ts).
 *  2. SAME_REQUEST_RETRY — one plain retry of the identical request.
 *  3. TOLERANT_DEMUX — one tolerant demux probe
 *     (demuxer-lavf-probesize / analyzeduration raised once).
 *  4. DECODER_RESCUE — hwdec=mediacodec-copy, then hwdec=no.
 *  5. ALTERNATE_UA — the fallback browser UA instead of the VLC UA.
 *  6. ENGINE_SWITCH — give up on mpv for this tune.
 *
 * Pure step machine; MpvEngine applies the step's options.
 */
object MpvStartLadder {

    enum class Step {
        FORMAT_SWAP,
        SAME_REQUEST_RETRY,
        TOLERANT_DEMUX,
        DECODER_RESCUE_MEDIACODEC_COPY,
        DECODER_RESCUE_NO_HWDEC,
        ALTERNATE_UA,
        ENGINE_SWITCH
    }

    /** Steps in order, as they are applied after each start failure. */
    val STEPS: List<Step> = listOf(
        Step.FORMAT_SWAP,
        Step.SAME_REQUEST_RETRY,
        Step.TOLERANT_DEMUX,
        Step.DECODER_RESCUE_MEDIACODEC_COPY,
        Step.DECODER_RESCUE_NO_HWDEC,
        Step.ALTERNATE_UA,
        Step.ENGINE_SWITCH
    )

    class State {
        private var index: Int = -1

        /** The next step to apply, or null when the ladder is exhausted. */
        fun next(): Step? {
            index += 1
            return STEPS.getOrNull(index)
        }

        fun reset() {
            index = -1
        }
    }
}
