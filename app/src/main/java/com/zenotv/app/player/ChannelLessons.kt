package com.zenotv.app.player

/**
 * T-034 — Per-channel engine lessons (OwnTV pattern, studied only).
 *
 * When a channel plays well on an engine/format, the app remembers
 * it — keyed by the channel's stable id (never the URL: the same
 * channel keeps its id when its link changes). Next tune starts on
 * the winning engine, and rungs already proved dead are skipped by
 * the ladder (T-015). 458 / 429 / 403 are never recorded here
 * (T-052: account problems, not a wrong format).
 *
 * Host lessons: when a `.ts` URL turns out to be a manifest, the
 * host is remembered (`host:<host>` → HLS) so the next channel on
 * that host starts on the manifest path (T-035).
 *
 * In-memory map with snapshot/restore: the data layer persists the
 * snapshot (Room `engine_lessons`, migration 5→6) and restores it
 * at controller start. Cap: 512 lessons, oldest evicted first.
 */
class ChannelLessons {

    data class Lesson(
        val key: String,
        val winningEngine: EngineId?,
        val winningFormat: LiveLadder.Format?,
        val deadRungs: Set<LiveLadder.Rung>,
        val updatedAtMs: Long
    )

    companion object {
        const val MAX_LESSONS = 512
        const val HOST_PREFIX = "host:"
    }

    private val map = LinkedHashMap<String, Lesson>()

    fun lessonFor(key: String): Lesson? = map[key]

    /** The winning engine for a channel, or null when unknown. */
    fun winningEngineFor(channelKey: String): EngineId? = map[channelKey]?.winningEngine

    /** Rungs proved dead for a channel (skipped by the ladder). */
    fun deadRungsFor(channelKey: String): Set<LiveLadder.Rung> =
        map[channelKey]?.deadRungs ?: emptySet()

    /** The format a host proved to serve (from a .ts URL that was a manifest). */
    fun hostFormat(host: String): LiveLadder.Format? =
        map[HOST_PREFIX + host]?.winningFormat

    fun recordWin(key: String, engine: EngineId, format: LiveLadder.Format, nowMs: Long) {
        val prev = map[key]
        put(Lesson(key, engine, format, prev?.deadRungs ?: emptySet(), nowMs))
    }

    fun recordDeadRung(key: String, rung: LiveLadder.Rung, nowMs: Long) {
        val prev = map[key]
        put(
            Lesson(
                key,
                prev?.winningEngine,
                prev?.winningFormat,
                (prev?.deadRungs ?: emptySet()) + rung,
                nowMs
            )
        )
    }

    fun recordHostFormat(host: String, format: LiveLadder.Format, nowMs: Long) {
        put(Lesson(HOST_PREFIX + host, null, format, emptySet(), nowMs))
    }

    fun snapshot(): List<Lesson> = map.values.toList()

    fun restore(lessons: List<Lesson>) {
        map.clear()
        for (lesson in lessons.sortedBy { it.updatedAtMs }) put(lesson)
    }

    private fun put(lesson: Lesson) {
        map.remove(lesson.key)
        map[lesson.key] = lesson
        while (map.size > MAX_LESSONS) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
    }
}
