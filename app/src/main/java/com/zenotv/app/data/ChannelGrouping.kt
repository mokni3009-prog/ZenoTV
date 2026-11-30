package com.zenotv.app.data

/**
 * T-128 — channel grouping, a pure layer above the parser and below
 * the display (easy-xtream-football `ChannelGrouping.kt` PATTERN
 * only — GPL, never copied — + prism-tv, MIT).
 *
 * Two groupings, both computed from names only — no database change,
 * no parser change:
 *
 * 1. **Quality variants**: one channel often appears several times
 *    in a list with a quality suffix (`BEIN SPORTS 1 HD`,
 *    `BEIN SPORTS 1 SD`, `BEIN SPORTS 1 FHD`). [baseTitle] strips
 *    the quality token, so the variants share one canonical name;
 *    [qualityOf] ranks them (4K > FHD > HD > SD). The failover
 *    (T-129) and the multi-host probe (T-127) use the canonical
 *    name, so a dead HD variant fails over to the SD variant of
 *    the SAME channel instead of giving up.
 * 2. **Family folders**: group-titles that share a prefix before
 *    `|` / `-` / `/` (`FRANCE | SPORT`, `FRANCE | NEWS`) belong to
 *    the family `FRANCE`. [familyOf] computes it; the package list
 *    could collapse families into folders — that changes the
 *    package rows, so the display half waits for a coach decision
 *    (no UI change in v1.0.7).
 */
object ChannelGrouping {

    /** Quality ranks, best first. */
    enum class Quality(val rank: Int) {
        UHD4K(4), FHD(3), HD(2), SD(1), UNKNOWN(0)
    }

    private val QUALITY_TOKEN = Regex(
        "(?i)(?:^|[\\s_\\-\\[\\]()]+)(4K|UHD|2160P|FHD|1080P|HD|720P|SD|480P)(?:[\\s_\\-\\[\\]()]+|\$)"
    )

    /** The quality named in [title], or [Quality.UNKNOWN]. */
    fun qualityOf(title: String): Quality {
        val m = QUALITY_TOKEN.find(title) ?: return Quality.UNKNOWN
        return when (m.groupValues[1].uppercase()) {
            "4K", "UHD", "2160P" -> Quality.UHD4K
            "FHD", "1080P" -> Quality.FHD
            "HD", "720P" -> Quality.HD
            "SD", "480P" -> Quality.SD
            else -> Quality.UNKNOWN
        }
    }

    /** [title] with its quality token (and the separator around it)
     *  removed — the canonical name shared by all variants of one
     *  channel. Titles without a quality token come back unchanged
     *  (trimmed). */
    fun baseTitle(title: String): String {
        val m = QUALITY_TOKEN.find(title) ?: return title.trim()
        val before = title.substring(0, m.range.first).trimEnd(' ', '_', '-', '[', '(', '|')
        val after = title.substring(m.range.last + 1).trimStart(' ', '_', '-', ']', ')', '|')
        val joined = listOf(before, after).filter { it.isNotEmpty() }.joinToString(" ")
        return joined.ifEmpty { title.trim() }
    }

    /** True when [a] and [b] are quality variants of the same channel. */
    fun sameChannel(a: String, b: String): Boolean =
        baseTitle(a).equals(baseTitle(b), ignoreCase = true)

    /**
     * One group of variants, best quality first. [displayTitle] is
     * the canonical name; [variants] are the original titles in
     * quality order (ties keep list order).
     */
    data class ChannelGroup(val displayTitle: String, val variants: List<String>)

    /** Group [titles] by canonical name (singletons stay singletons). */
    fun groupByQuality(titles: List<String>): List<ChannelGroup> {
        val byBase = LinkedHashMap<String, MutableList<String>>()
        for (t in titles) {
            byBase.getOrPut(baseTitle(t).lowercase()) { mutableListOf() } += t
        }
        return byBase.values.map { variants ->
            val display = baseTitle(variants.first())
            ChannelGroup(
                display,
                variants.sortedWith(
                    compareByDescending<String> { qualityOf(it).rank }
                        .thenBy { variants.indexOf(it) }
                )
            )
        }
    }

    /**
     * The family of a group-title: the text before the first
     * `|` / `-` / `/` separator, when both sides are non-empty
     * (`FRANCE | SPORT` → `FRANCE`). Otherwise the title itself.
     */
    fun familyOf(groupTitle: String): String {
        for (sep in listOf("|", "-", "/")) {
            val idx = groupTitle.indexOf(sep)
            if (idx > 0 && idx < groupTitle.length - 1) {
                val head = groupTitle.substring(0, idx).trim()
                val tail = groupTitle.substring(idx + 1).trim()
                if (head.isNotEmpty() && tail.isNotEmpty()) return head
            }
        }
        return groupTitle.trim()
    }

    /** Group [groupTitles] into families (insertion order kept). */
    fun groupFamilies(groupTitles: List<String>): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        for (t in groupTitles) {
            out.getOrPut(familyOf(t)) { mutableListOf() } += t
        }
        return out
    }
}
