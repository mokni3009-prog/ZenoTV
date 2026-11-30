package com.zenotv.app.player

/**
 * T-051 + T-052 — Error classification into per-class retry tables.
 *
 * Every playback failure is classified once, and the class decides
 * the retry table — not a single global "retry 3 times" for
 * everything. Seven classes have a retry table; the eighth
 * (TERMINAL) never retries.
 *
 *   TRANSIENT   network cut / slow server — 2.5 s, 6 s
 *   LIVE        live stall / behind live window — 5 s, 15 s, 30 s
 *   VOD         VOD/file error — 2 s, 5 s, 10 s
 *   ACCOUNT_BUSY 458 / 429 / 509 (account busy) — long table ~83 s
 *   AUTH        401 / 403 — no retry (credentials, not a glitch)
 *   FORMAT      wrong container / manifest — one .ts ⇄ .m3u8 swap
 *   DECODER     decoder failure — one rebuild with decoder fallback
 *   TERMINAL    404 / DRM / source gone — no retry, honest message
 *
 * 458 / 429 / 403 are never recorded as format lessons (T-034):
 * they are account problems, not a wrong format.
 *
 * Pure: the caller feeds (error, message, isLive); the HTTP status
 * is read from the message when the engine embedded it (e.g.
 * "HTTP 458"), otherwise the PlaybackError decides.
 */
object PlaybackIssue {

    enum class Kind {
        TRANSIENT, LIVE, VOD, ACCOUNT_BUSY, AUTH, FORMAT, DECODER, TERMINAL
    }

    /** Retry delays for a class, in order. Empty = never retry. */
    fun retryTable(kind: Kind): LongArray = when (kind) {
        Kind.TRANSIENT -> longArrayOf(2_500L, 6_000L)
        Kind.LIVE -> longArrayOf(5_000L, 15_000L, 30_000L)
        Kind.VOD -> longArrayOf(2_000L, 5_000L, 10_000L)
        Kind.ACCOUNT_BUSY -> longArrayOf(8_000L, 25_000L, 50_000L) // ~83 s total
        Kind.AUTH -> longArrayOf()
        Kind.FORMAT -> longArrayOf(0L) // one format swap, no delay
        Kind.DECODER -> longArrayOf(0L) // one rebuild, no delay
        Kind.TERMINAL -> longArrayOf()
    }

    /** Delay for the n-th retry (0-based) of a class, or null when done. */
    fun delayFor(kind: Kind, attempt: Int): Long? {
        val table = retryTable(kind)
        return if (attempt < table.size) table[attempt] else null
    }

    /**
     * Classify a failure. [httpStatus] is read from the message when
     * present ("HTTP 458", "458", …); engines that know the status
     * pass it explicitly through the message.
     */
    fun classify(error: PlaybackError, message: String, isLive: Boolean): Kind {
        val status = httpStatusOf(message)
        if (status != null) {
            when (status) {
                401, 403 -> return Kind.AUTH
                404 -> return Kind.TERMINAL
                458, 429, 509 -> return Kind.ACCOUNT_BUSY
            }
        }
        return when (error) {
            PlaybackError.SOURCE_NOT_FOUND -> Kind.TERMINAL
            PlaybackError.DRM -> Kind.TERMINAL
            PlaybackError.UNSUPPORTED_CODEC -> Kind.FORMAT
            PlaybackError.CORRUPT_FILE -> Kind.FORMAT
            PlaybackError.ENGINE_CRASH -> Kind.DECODER
            PlaybackError.DECODER_EXHAUSTED -> Kind.DECODER
            PlaybackError.NETWORK -> if (isLive) Kind.LIVE else Kind.TRANSIENT
            PlaybackError.UNKNOWN -> if (isLive) Kind.LIVE else Kind.VOD
        }
    }

    /** True when this failure must never be recorded as a format lesson. */
    fun isAccountProblem(kind: Kind): Boolean =
        kind == Kind.ACCOUNT_BUSY || kind == Kind.AUTH

    private val STATUS_REGEX = Regex("""\b(40[134]|429|458|509)\b""")

    fun httpStatusOf(message: String): Int? =
        STATUS_REGEX.find(message)?.groupValues?.get(1)?.toIntOrNull()
}
