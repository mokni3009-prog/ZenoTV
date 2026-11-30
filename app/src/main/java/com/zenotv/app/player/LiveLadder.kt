package com.zenotv.app.player

/**
 * T-015 — Engine × format ladder (OwnTV pattern: the engine that
 * starts a tune finishes both of its formats before the next engine
 * is tried; each rung is tried exactly once per tune).
 *
 * Rungs, in order:
 *   EXO_HLS → EXO_TS → VLC_HLS → VLC_TS → MPV_HLS → MPV_TS
 *
 * The starting rung follows the source: an .m3u8 / HLS source starts
 * at the _HLS rung of the first engine, a .ts / transport-stream
 * source at the _TS rung. A rung that a per-channel lesson (T-034)
 * already proved dead is skipped.
 *
 * Pure decisions: the coordinator owns the [State] and asks [next]
 * after each failure; the controller applies the returned rung
 * (same engine + format swap, or a switch to the next engine).
 */
object LiveLadder {

    enum class Format { HLS, TS }

    data class Rung(val engine: EngineId, val format: Format) {
        override fun toString(): String = "${engine.name}_$format"
    }

    /** The six rungs, in order. */
    val RUNGS: List<Rung> = listOf(
        Rung(EngineId.EXO, Format.HLS),
        Rung(EngineId.EXO, Format.TS),
        Rung(EngineId.VLC, Format.HLS),
        Rung(EngineId.VLC, Format.TS),
        Rung(EngineId.MPV, Format.HLS),
        Rung(EngineId.MPV, Format.TS)
    )

    /** Format of a stream URI (T-035): .m3u8 (or a manifest type) = HLS, else TS. */
    fun formatOf(uri: String, manifestType: String? = null): Format {
        if (manifestType != null) {
            return when (manifestType.lowercase()) {
                "hls" -> Format.HLS
                "mpd", "dash" -> Format.TS // no DASH rung: fall back to the TS path
                else -> Format.HLS
            }
        }
        val lower = uri.lowercase()
        val beforeQuery = lower.substringBefore('?')
        return if (beforeQuery.endsWith(".m3u8")) Format.HLS else Format.TS
    }

    /** The .ts form of a URI and the .m3u8 form, for format swaps. */
    fun swappedUri(uri: String, to: Format): String {
        val base = uri.substringBefore('?')
        val query = uri.substringAfter('?', "")
        val swapped = when (to) {
            Format.HLS -> if (base.endsWith(".ts")) base.dropLast(3) + ".m3u8" else base
            Format.TS -> if (base.endsWith(".m3u8")) base.dropLast(5) + ".ts" else base
        }
        return if (query.isEmpty()) swapped else "$swapped?$query"
    }

    class State(
        startEngine: EngineId,
        startFormat: Format,
        /** Rungs already proven dead for this channel (T-034 lessons). */
        private val deadRungs: Set<Rung> = emptySet()
    ) {
        private var index: Int = run {
            val start = RUNGS.indexOfFirst { it.engine == startEngine && it.format == startFormat }
            if (start < 0) 0 else start
        }
        private val tried = HashSet<Rung>()

        /** The rung currently being played. */
        val current: Rung get() = RUNGS[index]

        fun markTried() {
            tried.add(current)
        }

        /**
         * The next rung after the current one failed, or null when the
         * ladder is exhausted. Skips rungs already tried this tune and
         * rungs a lesson proved dead. Never returns the current rung.
         * When [allowSameEngine] is false (frozen engine — rule 4,
         * Worker E T-06), rungs on the current engine are skipped
         * too: a frozen engine is never re-prepared in another
         * format, it is abandoned for the next engine.
         */
        fun next(allowSameEngine: Boolean = true): Rung? {
            var i = index + 1
            while (i < RUNGS.size) {
                val rung = RUNGS[i]
                if (rung !in tried && rung !in deadRungs &&
                    (allowSameEngine || rung.engine != RUNGS[index].engine)
                ) {
                    index = i
                    return rung
                }
                i += 1
            }
            return null
        }

        /** True when no rung is left after the current one. */
        fun isExhausted(): Boolean {
            var i = index + 1
            while (i < RUNGS.size) {
                if (RUNGS[i] !in tried && RUNGS[i] !in deadRungs) return false
                i += 1
            }
            return true
        }
    }
}
