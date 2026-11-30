package com.zenotv.app.player

/**
 * ProviderLessons (T-24, Worker E — OwnTV pattern, logic only, no
 * copied code): session-scoped lessons about dead provider paths /
 * hosts, per the implementation plan (techniques 37/38).
 *
 * A path that failed on format (not on account: 403/429/458 are
 * never recorded here) is excluded for 60 s; a host that failed
 * on format is excluded for 5 min. Lessons expire by time — the
 * question "whole session with no expiry?" is still open with the
 * coach, so the plan's 60 s / 5 min is what ships; switching to
 * session scope is one constant change ([PATH_EXCLUSION_MS] /
 * [HOST_EXCLUSION_MS] to Long.MAX_VALUE).
 *
 * Pure Kotlin, no Context: fully unit-testable with an injected
 * clock. Capped at 512 entries (oldest evicted first).
 */
class ProviderLessons(private val clock: () -> Long = System::currentTimeMillis) {

    companion object {
        /** Path exclusion (plan technique 37). */
        const val PATH_EXCLUSION_MS = 60_000L
        /** Host exclusion (plan technique 38). */
        const val HOST_EXCLUSION_MS = 5 * 60_000L
        const val MAX_ENTRIES = 512
    }

    private val pathLessons = LinkedHashMap<String, Long>()
    private val hostLessons = LinkedHashMap<String, Long>()

    /** Remember a failed path (host + path — a bare path would
     *  collide across providers). */
    fun rememberFailedPath(url: String, nowMs: Long = clock()) {
        val key = lessonPathKey(url) ?: return
        prune(nowMs)
        if (pathLessons.size >= MAX_ENTRIES) pathLessons.remove(pathLessons.keys.first())
        pathLessons[key] = nowMs + PATH_EXCLUSION_MS
    }

    /** Remember a failed host. */
    fun rememberFailedHost(url: String, nowMs: Long = clock()) {
        val host = hostOf(url) ?: return
        prune(nowMs)
        if (hostLessons.size >= MAX_ENTRIES) hostLessons.remove(hostLessons.keys.first())
        hostLessons[host] = nowMs + HOST_EXCLUSION_MS
    }

    /** True when the URL's path or host is currently excluded. */
    fun isExcluded(url: String, nowMs: Long = clock()): Boolean {
        prune(nowMs)
        val host = hostOf(url)
        if (host != null && (hostLessons[host] ?: 0L) > nowMs) return true
        val key = lessonPathKey(url)
        return key != null && (pathLessons[key] ?: 0L) > nowMs
    }

    fun isPathExcluded(url: String, nowMs: Long = clock()): Boolean {
        prune(nowMs)
        val key = lessonPathKey(url) ?: return false
        return (pathLessons[key] ?: 0L) > nowMs
    }

    fun isHostExcluded(url: String, nowMs: Long = clock()): Boolean {
        prune(nowMs)
        val host = hostOf(url) ?: return false
        return (hostLessons[host] ?: 0L) > nowMs
    }

    fun clear() {
        pathLessons.clear()
        hostLessons.clear()
    }

    fun pathLessonCount(): Int = pathLessons.size
    fun hostLessonCount(): Int = hostLessons.size

    private fun prune(nowMs: Long) {
        pathLessons.entries.removeIf { it.value <= nowMs }
        hostLessons.entries.removeIf { it.value <= nowMs }
    }

    internal fun hostOf(url: String): String? {
        return try {
            java.net.URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        }
    }

    /** Path key = host + path (never a bare path). */
    internal fun lessonPathKey(url: String): String? {
        return try {
            val uri = java.net.URI(url)
            val host = uri.host?.lowercase() ?: return null
            "$host${uri.path ?: ""}"
        } catch (_: Exception) {
            null
        }
    }
}
