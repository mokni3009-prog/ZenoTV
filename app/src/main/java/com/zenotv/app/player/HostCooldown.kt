package com.zenotv.app.player

/**
 * T-005 — Host cooldown (IPVIO failover pattern, studied only).
 *
 * In-memory only: a host that just refused us (empty 884 / 429 / 503)
 * is not contacted again until its cooldown expires. The map is
 * cleared on restart (in-memory by design — a stale cooldown must
 * never survive a process death and block a fresh import).
 *
 * Backoff: first refusal 30 s, doubling on each further refusal of
 * the same host, capped at 10 min. A `Retry-After` header (seconds)
 * overrides the computed value. Only the import path consults this
 * map — playback never does (a refused import must not block zapping).
 *
 * Pure Kotlin (clock injected) so the policy is unit-testable without
 * Android. The import path owns the single instance.
 */
class HostCooldown(private val nowMs: () -> Long = { System.currentTimeMillis() }) {

    companion object {
        const val INITIAL_MS = 30_000L
        const val MAX_MS = 10 * 60_000L
    }

    private data class Entry(val untilMs: Long, val level: Int)

    private val map = HashMap<String, Entry>()

    /** Milliseconds remaining for [host], or 0 when the host is free. */
    fun remainingMs(host: String): Long {
        val e = map[host] ?: return 0L
        val left = e.untilMs - nowMs()
        if (left <= 0L) {
            map.remove(host)
            return 0L
        }
        return left
    }

    /** Record a refusal. Returns the cooldown applied in ms. */
    fun recordRefusal(host: String, retryAfterSeconds: Long? = null): Long {
        val prev = map[host]
        val level = (prev?.level ?: 0) + 1
        val computed = if (level <= 1) INITIAL_MS else (INITIAL_MS shl (level - 1)).coerceAtMost(MAX_MS)
        val delay = when {
            retryAfterSeconds != null && retryAfterSeconds > 0 ->
                (retryAfterSeconds * 1000L).coerceAtMost(MAX_MS)
            else -> computed
        }
        map[host] = Entry(nowMs() + delay, level)
        return delay
    }

    /** A successful import from the host clears its cooldown. */
    fun clear(host: String) {
        map.remove(host)
    }
}
