package com.zenotv.app.ui

import android.content.Context
import android.content.Intent
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.CatalogDao
import com.zenotv.app.data.ChannelEntity
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.EpisodeEntity
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.data.M3uParser
import com.zenotv.app.data.MovieEntity
import com.zenotv.app.data.PackageEntity
import com.zenotv.app.data.PackageKind
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.data.SeriesEntity
import com.zenotv.app.player.PlaySource
import kotlin.math.abs

/**
 * Read model for the UI layer (v1.0.5 — paged).
 *
 * The v1.0.4 model loaded the WHOLE library into memory
 * (`dao.all()` → 150 000 [LibraryItemEntity], then filter in
 * memory) on every screen — the OutOfMemoryError that killed the
 * app on a low-memory phone (Infinix X650C, API 28) right after
 * import, and left empty screens behind it. Nothing here loads a
 * full list anymore:
 *
 *  - packages come from [PackageEntity] via
 *    `CatalogDao.mergedPackages(kind)` (enabled profiles only),
 *    never from content rows;
 *  - one package is read through a [PagedWindow] of [PAGE_SIZE]
 *    rows, loaded with LIMIT/OFFSET DAO queries
 *    (`channelsByPackagePaged` / `moviesByPackagePaged` /
 *    `seriesByPackagePaged`, `…ByProfilesPaged` for «Toutes»);
 *    at most 3 pages (≈600 rows) are kept in memory, far pages
 *    are evicted;
 *  - counts come from COUNT queries, never from `count {}` on a
 *    list; zapping / digit-zap walk indexed pages (LIMIT 1
 *    OFFSET n-1 semantics via [channelByNumber]), never a list;
 *  - series are read as [SeriesEntity] rows directly, episodes
 *    via `episodesBySeriesPaged`.
 *
 * §41 overrides still live in [ManageStore] (hidden / moved /
 * reordered, user packages) and are applied at display time on
 * the loaded window — see [PagedWindow] / [itemWindow].
 *
 * CONTRACT — the paged queries live in [CatalogDao]
 * (AppDatabase.kt, added by the import worker in v1.0.5):
 * `channelsByPackagePaged(packageId, limit, offset)` +
 * `countChannelsByPackage(packageId)`,
 * `moviesByPackagePaged` + `countMoviesByPackage`,
 * `seriesByPackagePaged` + `countSeriesByPackage`,
 * `episodesBySeriesPaged(seriesId, limit, offset)` +
 * `countEpisodesBySeries(seriesId)`,
 * `searchChannelsPaged(q, limit, offset)` (max 200 results),
 * `channelsByProfilesPaged(profileIds, limit, offset)` /
 * `moviesByProfilesPaged` / `seriesByProfilesPaged`.
 * All are verified present with these exact signatures. Their
 * ORDER BY is `sortOrder ASC` (episodes: season/episode) —
 * NOT `hidden ASC, sortOrder ASC` like the old non-paged
 * `…ByPackage` queries — so this file sorts ManageStore-hidden
 * rows to the bottom of each loaded page itself, and the
 * «Toutes» stream is interleaved by sortOrder across packages
 * (no per-package grouping key in the query). Paging itself is
 * order-agnostic: any stable order works.
 *
 * Rows show the name only — no quality badges, no counters, no
 * "EN LECTURE", no "Masqué" tag (hidden = dimmed, at the bottom).
 */
object ContentStore {

    /** One page of rows loaded from Room. */
    const val PAGE_SIZE = 200

    /** Defensive cap for favorites (user stars only — tiny). */
    const val FAVORITE_CAP = 500

    /** Cap for the legacy full-list shims ([films], [series]) still
     *  used by DetailActivity's "similar" pool — bounded, never the
     *  whole library. */
    const val COMPAT_CAP = 1000

    /** Cap for one series' episodes ([episodesOf]) — a series never
     *  has this many episodes; the cap only bounds a corrupt row. */
    private const val EPISODE_CAP = 2000

    /** Slow-path scan budget (pages) when a package has user order /
     *  moves: the filtered stream is scanned from its start. Deep
     *  positions in such a package may return a short page instead
     *  of the exact rows — documented degradation, see [itemWindow]. */
    private const val SLOW_SCAN_PAGES = 20

    suspend fun sources(context: Context): List<PlaylistSourceEntity> =
        AppDatabase.get(context).libraryDao().sources()

    suspend fun enabledSources(context: Context): List<PlaylistSourceEntity> =
        sources(context).filter { it.enabled }

    suspend fun hasAnySource(context: Context): Boolean = sources(context).isNotEmpty()

    suspend fun hasEnabledSource(context: Context): Boolean =
        enabledSources(context).isNotEmpty()

    private suspend fun enabledProfileIds(context: Context): List<String> =
        enabledSources(context).map { it.id }

    // ------------------------------------------------------------------
    // Entity -> legacy projection (same field mapping as
    // LegacyLibraryDao.toLegacy in AppDatabase.kt — the UI still
    // renders LibraryItemEntity).
    // ------------------------------------------------------------------

    private fun channelToLegacy(
        c: ChannelEntity, pkgName: String?, fav: Boolean
    ) = LibraryItemEntity(
        id = c.id, title = c.name, kind = ContentKind.CHANNEL.name, uri = c.sourceUrl,
        category = pkgName, posterUrl = c.logoUrl, posterPath = null, durationMs = 0L,
        year = null, synopsis = null, sourceId = c.profileId, seriesId = null,
        season = null, episode = null, resumePositionMs = 0L, watched = false,
        favorite = fav, updatedAt = c.updatedAt,
        headers = M3uParser.decodeHeaders(c.headersJson),
        manifestHeaders = M3uParser.decodeHeaders(c.manifestHeadersJson),
        manifestType = c.manifestType
    )

    private fun movieToLegacy(
        m: MovieEntity, pkgName: String?, fav: Boolean
    ) = LibraryItemEntity(
        id = m.id, title = m.title, kind = ContentKind.FILM.name, uri = m.sourceUrl,
        category = pkgName, posterUrl = m.posterUrl, posterPath = null,
        durationMs = (m.durationSec ?: 0L) * 1000L, year = m.year,
        synopsis = m.synopsis, sourceId = m.profileId, seriesId = null,
        season = null, episode = null,
        resumePositionMs = m.resumePositionSec * 1000L, watched = m.markedSeen,
        favorite = fav, updatedAt = m.updatedAt,
        headers = M3uParser.decodeHeaders(m.headersJson),
        manifestHeaders = M3uParser.decodeHeaders(m.manifestHeadersJson),
        manifestType = m.manifestType
    )

    private fun seriesToLegacy(
        s: SeriesEntity, pkgName: String?, fav: Boolean
    ) = LibraryItemEntity(
        id = s.id, title = s.title, kind = ContentKind.SERIES.name,
        uri = s.sourceUrl ?: "", category = pkgName, posterUrl = s.posterUrl,
        posterPath = null, durationMs = (s.durationSec ?: 0L) * 1000L,
        year = s.year, synopsis = s.synopsis, sourceId = s.profileId,
        // Legacy UI groups episodes by series title.
        seriesId = s.title, season = null, episode = null,
        resumePositionMs = s.resumePositionSec * 1000L, watched = s.markedSeen,
        favorite = fav, updatedAt = s.updatedAt
    )

    private fun episodeToLegacy(
        e: EpisodeEntity, pkgName: String?, seriesTitle: String?, profileId: String?
    ) = LibraryItemEntity(
        id = e.id, title = e.title, kind = ContentKind.EPISODE.name, uri = e.sourceUrl,
        category = pkgName, posterUrl = e.thumbUrl, posterPath = null,
        durationMs = (e.durationSec ?: 0L) * 1000L, year = null, synopsis = null,
        sourceId = profileId, seriesId = seriesTitle,
        season = e.seasonNumber, episode = e.episodeNumber,
        resumePositionMs = e.resumePositionSec * 1000L, watched = e.markedSeen,
        favorite = false, updatedAt = e.updatedAt,
        headers = M3uParser.decodeHeaders(e.headersJson),
        manifestHeaders = M3uParser.decodeHeaders(e.manifestHeadersJson),
        manifestType = e.manifestType
    )

    // ------------------------------------------------------------------
    // Packages — from PackageEntity, never from content rows.
    // ------------------------------------------------------------------

    /** One UI package row: one name, possibly several Room packages
     *  (same group name in several enabled profiles merges into one
     *  row, as in v1.0.4). «Toutes» ([isAll]) pages over all enabled
     *  profiles via `…ByProfilesPaged`. A user package ([isUser])
     *  has no Room rows — its items come only from moves. */
    data class UiPackage(
        val name: String,
        val kind: PackageKind,
        val packageIds: List<String>,
        val profileIds: List<String> = emptyList(),
        val isAll: Boolean = false,
        val isUser: Boolean = false
    )

    /** Packages of one kind, «Toutes» first, user order applied,
     *  hidden packages at the bottom (dimmed), user packages
     *  included — same visible order as the old name-based list,
     *  but built from [PackageEntity], not from 150 000 rows. */
    suspend fun uiPackages(context: Context, kind: PackageKind): List<UiPackage> {
        val catalog = AppDatabase.get(context).catalogDao()
        val enabledIds = enabledProfileIds(context)
        val merged = catalog.mergedPackages(kind.name)
        val grouped = linkedMapOf<String, MutableList<PackageEntity>>()
        for (pkg in merged) grouped.getOrPut(pkg.name) { mutableListOf() } += pkg
        var names = grouped.keys.toMutableList()
        names += ManageStore.userPackages(context).filter { it !in names }
        val order = ManageStore.packageOrder(context)
        names = names.sortedWith(
            compareBy { order.indexOf(it).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
        ).toMutableList()
        val hidden = ManageStore.hiddenPackages(context)
        names = names.sortedBy { it in hidden }.toMutableList()
        val out = mutableListOf<UiPackage>()
        if (enabledIds.isNotEmpty()) {
            out += UiPackage(
                name = context.getString(R.string.cat_all), kind = kind,
                packageIds = merged.map { it.id }, profileIds = enabledIds,
                isAll = true
            )
        }
        for (name in names) {
            val rows = grouped[name]
            out += if (rows != null) UiPackage(name, kind, rows.map { it.id })
            else UiPackage(name, kind, emptyList(), isUser = true)
        }
        return out
    }

    /** COUNT of one package's items (COUNT queries only). For
     *  «Toutes» this is the sum over its packages; moves adjust
     *  it by at most the (small) moved set. */
    suspend fun countPackageItems(context: Context, pkg: UiPackage): Int {
        val catalog = AppDatabase.get(context).catalogDao()
        val daoTotal = daoTotal(context, catalog, pkg)
        if (pkg.isAll) return daoTotal
        val overlay = resolveMoves(context, catalog, pkg)
        return (daoTotal - overlay.movedOutIds.size + overlay.movedIn.size)
            .coerceAtLeast(0)
    }

    /** COUNT of all items of one kind over the enabled profiles
     *  (global-empty detection + «Toutes» totals). */
    suspend fun countAll(context: Context, kind: PackageKind): Int {
        val catalog = AppDatabase.get(context).catalogDao()
        val ids = enabledProfileIds(context)
        if (ids.isEmpty()) return 0
        return when (kind) {
            PackageKind.CHANNEL -> ids.sumOf { catalog.countChannelsByProfile(it) }
            PackageKind.MOVIE -> ids.sumOf { catalog.countMoviesByProfile(it) }
            PackageKind.SERIES -> ids.sumOf { catalog.countSeriesByProfile(it) }
        }
    }

    private suspend fun daoTotal(
        context: Context, catalog: CatalogDao, pkg: UiPackage
    ): Int {
        return if (pkg.isAll) {
            when (pkg.kind) {
                PackageKind.CHANNEL ->
                    pkg.profileIds.sumOf { catalog.countChannelsByProfile(it) }
                PackageKind.MOVIE ->
                    pkg.profileIds.sumOf { catalog.countMoviesByProfile(it) }
                PackageKind.SERIES ->
                    pkg.profileIds.sumOf { catalog.countSeriesByProfile(it) }
            }
        } else {
            when (pkg.kind) {
                PackageKind.CHANNEL ->
                    pkg.packageIds.sumOf { catalog.countChannelsByPackage(it) }
                PackageKind.MOVIE ->
                    pkg.packageIds.sumOf { catalog.countMoviesByPackage(it) }
                PackageKind.SERIES ->
                    pkg.packageIds.sumOf { catalog.countSeriesByPackage(it) }
            }
        }
    }

    // ------------------------------------------------------------------
    // §41 moves overlay (ManageStore) — resolved per package, once.
    // The moved set is user-made, so small: one byId per moved id.
    // ------------------------------------------------------------------

    private data class MoveOverlay(
        val movedIn: List<LibraryItemEntity>,
        val movedOutIds: Set<String>
    )

    /** Legacy kind a window of [pkg] may hold (moves are stored by
     *  id only — a channel moved to a name that also exists as a
     *  movie package must NOT surface in the Movies window). */
    private fun legacyKindOf(kind: PackageKind): String = when (kind) {
        PackageKind.CHANNEL -> ContentKind.CHANNEL.name
        PackageKind.MOVIE -> ContentKind.FILM.name
        PackageKind.SERIES -> ContentKind.SERIES.name
    }

    private suspend fun resolveMoves(
        context: Context, catalog: CatalogDao, pkg: UiPackage
    ): MoveOverlay {
        val moves = ManageStore.channelMoves(context)
        if (moves.isEmpty()) return MoveOverlay(emptyList(), emptySet())
        val wantKind = legacyKindOf(pkg.kind)
        val legacy = AppDatabase.get(context).libraryDao()
        val movedIn = mutableListOf<LibraryItemEntity>()
        val movedOutIds = mutableSetOf<String>()
        for ((id, target) in moves) {
            if (target == pkg.name) {
                // Moved INTO this package: load the row itself and
                // show it under the target name — but only when it
                // is the kind this window shows.
                val item = legacy.byId(id) ?: continue
                if (item.kind != wantKind) continue
                movedIn += item.copy(category = pkg.name)
            } else {
                // Moved OUT of this package: only when the row's
                // Room package is one of this row's packages.
                val item = legacy.byId(id) ?: continue
                if (item.kind != wantKind) continue
                val originName = item.category
                if (originName != null) {
                    val originIds = pkg.packageIds.toSet()
                    val originPkgId = pkgNameToId(catalog, originName, pkg.kind)
                    if (originPkgId != null && originPkgId in originIds) {
                        movedOutIds += id
                    }
                }
            }
        }
        return MoveOverlay(movedIn, movedOutIds)
    }

    /** Room package id for a (name, kind) pair, from the merged
     *  packages — one small query set, no content read. */
    private suspend fun pkgNameToId(
        catalog: CatalogDao, name: String, kind: PackageKind
    ): String? =
        catalog.mergedPackages(kind.name).firstOrNull { it.name == name }?.id

    // ------------------------------------------------------------------
    // Paged window over one package (or «Toutes»).
    //
    // Sequence = [user-ordered ids] + [moved-in rows] + [DAO rows
    // minus ordered/moved-out ids]. The common case (no user order,
    // no moves) maps an absolute position to ONE DAO LIMIT/OFFSET
    // query. With order/moves the DAO stream is scanned from its
    // start within a page budget (see SLOW_SCAN_PAGES).
    // Hidden rows are NOT filtered out of the sequence — v1.0.4
    // shows them dimmed at the bottom — they are sorted to the
    // bottom of each loaded page instead; zapping / digit-zap skip
    // them explicitly ([channelByNumber]).
    // ------------------------------------------------------------------

    suspend fun itemWindow(
        context: Context, pkg: UiPackage, applyUserOrder: Boolean
    ): PagedWindow<LibraryItemEntity> {
        val db = AppDatabase.get(context)
        val catalog = db.catalogDao()
        val daoTotal = daoTotal(context, catalog, pkg)
        val overlay = if (pkg.isAll) MoveOverlay(emptyList(), emptySet())
        else resolveMoves(context, catalog, pkg)
        // User order for this package. Stale ids (rows deleted
        // since the reorder) MUST be dropped here: the loader maps
        // an absolute position through the pinned segment by count,
        // so a hole would duplicate / shift every later row. The
        // check is one batched *ByIds query per 500 ids, so it is
        // only done for orders up to 1000 ids — a longer order keeps
        // its raw list, and a stale id in it may shift deep
        // positions (documented; reordering a >1000-row package
        // then deleting rows is the only trigger).
        val rawPinnedIds = if (applyUserOrder && !pkg.isAll && !pkg.isUser) {
            ManageStore.channelOrder(context, pkg.name)
        } else emptyList()
        val pinnedIds = if (rawPinnedIds.size <= 1000) {
            val existing = mutableSetOf<String>()
            for (chunk in rawPinnedIds.chunked(500)) {
                when (pkg.kind) {
                    PackageKind.CHANNEL ->
                        existing += catalog.channelsByIds(chunk).map { it.id }
                    PackageKind.MOVIE ->
                        existing += catalog.moviesByIds(chunk).map { it.id }
                    PackageKind.SERIES ->
                        existing += catalog.seriesByIds(chunk).map { it.id }
                }
            }
            rawPinnedIds.filter { it in existing }
        } else rawPinnedIds
        val orderSet = pinnedIds.toSet()
        val filterIds = orderSet + overlay.movedOutIds
        val total = (
            pinnedIds.size + overlay.movedIn.size +
                daoTotal - orderSet.size - overlay.movedOutIds.size
            ).coerceAtLeast(0)
        val hidden = ManageStore.hiddenChannels(context)
        var favSet: Set<String>? = null
        suspend fun favorites(): Set<String> {
            if (favSet == null) {
                favSet = db.favoriteDao().all().map { it.itemId }.toSet()
            }
            return favSet!!
        }
        // Package-name lookup for one page's rows (distinct ids
        // only — a page is usually a single package).
        val pkgNameCache = mutableMapOf<String, String>()
        suspend fun pkgName(packageId: String): String? {
            pkgNameCache[packageId]?.let { return it }
            val name = catalog.packageById(packageId)?.name
            if (name != null) pkgNameCache[packageId] = name
            return name
        }

        suspend fun convertChannels(
            rows: List<ChannelEntity>
        ): List<LibraryItemEntity> {
            val fav = favorites()
            val names = mutableMapOf<String, String?>()
            for (row in rows) {
                if (row.packageId !in names) names[row.packageId] = pkgName(row.packageId)
            }
            return rows.map { channelToLegacy(it, names[it.packageId], it.id in fav) }
        }

        suspend fun convertMovies(
            rows: List<MovieEntity>
        ): List<LibraryItemEntity> {
            val fav = favorites()
            val names = mutableMapOf<String, String?>()
            for (row in rows) {
                if (row.packageId !in names) names[row.packageId] = pkgName(row.packageId)
            }
            return rows.map { movieToLegacy(it, names[it.packageId], it.id in fav) }
        }

        suspend fun convertSeries(
            rows: List<SeriesEntity>
        ): List<LibraryItemEntity> {
            val fav = favorites()
            val names = mutableMapOf<String, String?>()
            for (row in rows) {
                if (row.packageId !in names) names[row.packageId] = pkgName(row.packageId)
            }
            return rows.map { seriesToLegacy(it, names[it.packageId], it.id in fav) }
        }

        /** Raw DAO rows for [offset, offset+limit) of the DAO stream
         *  (before order/move filtering). One query per constituent
         *  package touched (usually one). */
        suspend fun fetchDao(offset: Int, limit: Int): List<LibraryItemEntity> {
            if (limit <= 0 || offset < 0) return emptyList()
            if (pkg.isAll) {
                val ids = pkg.profileIds
                if (ids.isEmpty()) return emptyList()
                return when (pkg.kind) {
                    PackageKind.CHANNEL -> convertChannels(
                        catalog.channelsByProfilesPaged(ids, limit, offset)
                    )
                    PackageKind.MOVIE -> convertMovies(
                        catalog.moviesByProfilesPaged(ids, limit, offset)
                    )
                    PackageKind.SERIES -> convertSeries(
                        catalog.seriesByProfilesPaged(ids, limit, offset)
                    )
                }
            }
            // Per-package stream: map the offset through the
            // constituent packages' COUNTs.
            val out = mutableListOf<LibraryItemEntity>()
            var remaining = limit
            var pos = offset
            for (packageId in pkg.packageIds) {
                if (remaining <= 0) break
                val count = when (pkg.kind) {
                    PackageKind.CHANNEL -> catalog.countChannelsByPackage(packageId)
                    PackageKind.MOVIE -> catalog.countMoviesByPackage(packageId)
                    PackageKind.SERIES -> catalog.countSeriesByPackage(packageId)
                }
                if (pos >= count) {
                    pos -= count
                    continue
                }
                val take = minOf(remaining, count - pos)
                val rows = when (pkg.kind) {
                    PackageKind.CHANNEL -> convertChannels(
                        catalog.channelsByPackagePaged(packageId, take, pos)
                    )
                    PackageKind.MOVIE -> convertMovies(
                        catalog.moviesByPackagePaged(packageId, take, pos)
                    )
                    PackageKind.SERIES -> convertSeries(
                        catalog.seriesByPackagePaged(packageId, take, pos)
                    )
                }
                out += rows
                remaining -= rows.size
                pos = 0
                if (rows.size < take) break
            }
            return out
        }

        /** The DAO-stream segment [offsetC, offsetC+limit) with
         *  ordered / moved-out rows removed. Fast path (no filter)
         *  is one direct fetch; slow path scans from the start
         *  within the page budget. The flag is true ONLY when the
         *  scan provably reached the end of the DAO stream (a
         *  budget hit is NOT the end — the caller must not shrink
         *  the total on it). */
        suspend fun fetchDaoSegment(
            offsetC: Int, limit: Int
        ): Pair<List<LibraryItemEntity>, Boolean> {
            if (filterIds.isEmpty()) {
                val rows = fetchDao(offsetC, limit)
                return rows to (rows.size < limit)
            }
            val collected = mutableListOf<LibraryItemEntity>()
            var daoOffset = 0
            var pages = 0
            var exhausted = false
            while (collected.size < offsetC + limit && pages < SLOW_SCAN_PAGES) {
                val page = fetchDao(daoOffset, PAGE_SIZE)
                if (page.isEmpty()) {
                    exhausted = true
                    break
                }
                daoOffset += page.size
                pages++
                collected += page.filter { it.id !in filterIds }
                if (page.size < PAGE_SIZE) {
                    exhausted = true
                    break
                }
            }
            if (collected.size <= offsetC) return emptyList<LibraryItemEntity>() to exhausted
            return collected.subList(
                offsetC, minOf(collected.size, offsetC + limit)
            ) to exhausted
        }

        /** Pinned ids in stored order (user reorder), loaded in one
         *  batched *ByIds query per page. Missing ids (deleted
         *  since) are dropped — the next segments fill the page. */
        suspend fun fetchPinned(offset: Int, limit: Int): List<LibraryItemEntity> {
            if (offset >= pinnedIds.size) return emptyList()
            val ids = pinnedIds.subList(offset, minOf(pinnedIds.size, offset + limit))
            if (ids.isEmpty()) return emptyList()
            val fav = favorites()
            return when (pkg.kind) {
                PackageKind.CHANNEL -> {
                    val byId = catalog.channelsByIds(ids).associateBy { it.id }
                    ids.mapNotNull { byId[it] }
                        .map { channelToLegacy(it, pkgName(it.packageId), it.id in fav) }
                }
                PackageKind.MOVIE -> {
                    val byId = catalog.moviesByIds(ids).associateBy { it.id }
                    ids.mapNotNull { byId[it] }
                        .map { movieToLegacy(it, pkgName(it.packageId), it.id in fav) }
                }
                PackageKind.SERIES -> {
                    val byId = catalog.seriesByIds(ids).associateBy { it.id }
                    ids.mapNotNull { byId[it] }
                        .map { seriesToLegacy(it, pkgName(it.packageId), it.id in fav) }
                }
            }
        }

        val pinnedSize = pinnedIds.size
        val movedInSize = overlay.movedIn.size
        val loader: suspend (offset: Int, limit: Int) -> PageLoad<LibraryItemEntity> =
            { offset, limit ->
                val out = mutableListOf<LibraryItemEntity>()
                var pos = offset
                var need = limit
                // Segment A: user order. `pos` advances by the ids
                // CONSUMED, not the rows returned — stale ids (deleted
                // since the reorder) are dropped, and the next
                // segments fill the page.
                if (pos < pinnedSize && need > 0) {
                    val take = minOf(need, pinnedSize - pos)
                    val rows = fetchPinned(pos, take)
                    out += rows
                    pos += take
                    need -= rows.size
                }
                // Segment B: moved-in rows.
                val movedStart = pinnedSize
                if (pos >= movedStart && pos < movedStart + movedInSize && need > 0) {
                    val from = pos - movedStart
                    val rows = overlay.movedIn.subList(
                        from, minOf(movedInSize, from + need)
                    )
                    out += rows
                    need -= rows.size
                    pos += rows.size
                }
                // Segment C: DAO stream.
                var cExhausted = true
                if (need > 0) {
                    val offsetC = (pos - pinnedSize - movedInSize).coerceAtLeast(0)
                    val (rows, exhausted) = fetchDaoSegment(offsetC, need)
                    out += rows
                    cExhausted = exhausted
                    pos += rows.size
                } else {
                    // Nothing was asked of C — it is exhausted only
                    // when the page is already full at/beyond the
                    // end of A+B… in practice: not provable here, so
                    // never claim the end from this branch.
                    cExhausted = false
                }
                val aDone = pos >= pinnedSize
                val bDone = pos >= pinnedSize + movedInSize
                val isEnd = aDone && bDone && cExhausted
                // Hidden rows sink to the bottom of the page
                // (v1.0.4 visible-first, at page granularity).
                val rows = if (hidden.isNotEmpty() && out.size > 1) {
                    out.sortedBy { it.id in hidden }
                } else out
                PageLoad(rows, isEnd)
            }
        return PagedWindow(total, PAGE_SIZE, loader)
    }

    // ------------------------------------------------------------------
    // Search — global, capped at 200 (contract). The query has no
    // profile filter, so disabled profiles are removed here.
    // ------------------------------------------------------------------

    suspend fun searchChannels(context: Context, q: String, limit: Int = 200): List<LibraryItemEntity> {
        val query = q.trim()
        if (query.isEmpty()) return emptyList()
        val catalog = AppDatabase.get(context).catalogDao()
        val enabled = enabledProfileIds(context).toSet()
        if (enabled.isEmpty()) return emptyList()
        val rows = catalog.searchChannelsPaged(query, limit, 0)
        val db = AppDatabase.get(context)
        val fav = db.favoriteDao().all().map { it.itemId }.toSet()
        val names = mutableMapOf<String, String?>()
        val out = mutableListOf<LibraryItemEntity>()
        for (row in rows) {
            if (row.profileId !in enabled) continue
            if (row.packageId !in names) {
                names[row.packageId] = catalog.packageById(row.packageId)?.name
            }
            out += channelToLegacy(row, names[row.packageId], row.id in fav)
        }
        return out
    }

    // ------------------------------------------------------------------
    // Series / films — compatibility shims for DetailActivity's
    // "similar" pool (bounded to COMPAT_CAP, never the whole
    // library). The Activities page directly via [itemWindow].
    // Series are read as SeriesEntity rows directly — no more
    // in-memory grouping of episodes.
    // ------------------------------------------------------------------

    suspend fun films(context: Context): List<LibraryItemEntity> {
        val catalog = AppDatabase.get(context).catalogDao()
        val ids = enabledProfileIds(context)
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<LibraryItemEntity>()
        var offset = 0
        while (out.size < COMPAT_CAP) {
            val page = catalog.moviesByProfilesPaged(ids, PAGE_SIZE, offset)
            if (page.isEmpty()) break
            val db = AppDatabase.get(context)
            val fav = db.favoriteDao().all().map { it.itemId }.toSet()
            val names = mutableMapOf<String, String?>()
            for (row in page) {
                if (row.packageId !in names) {
                    names[row.packageId] = catalog.packageById(row.packageId)?.name
                }
                out += movieToLegacy(row, names[row.packageId], row.id in fav)
            }
            offset += page.size
            if (page.size < PAGE_SIZE) break
        }
        return out.take(COMPAT_CAP)
    }

    suspend fun series(context: Context): List<LibraryItemEntity> {
        val catalog = AppDatabase.get(context).catalogDao()
        val ids = enabledProfileIds(context)
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<LibraryItemEntity>()
        var offset = 0
        while (out.size < COMPAT_CAP) {
            val page = catalog.seriesByProfilesPaged(ids, PAGE_SIZE, offset)
            if (page.isEmpty()) break
            val db = AppDatabase.get(context)
            val fav = db.favoriteDao().all().map { it.itemId }.toSet()
            val names = mutableMapOf<String, String?>()
            for (row in page) {
                if (row.packageId !in names) {
                    names[row.packageId] = catalog.packageById(row.packageId)?.name
                }
                out += seriesToLegacy(row, names[row.packageId], row.id in fav)
            }
            offset += page.size
            if (page.size < PAGE_SIZE) break
        }
        return out.take(COMPAT_CAP)
    }

    // ------------------------------------------------------------------
    // Episodes — one series at a time, paged (bounded by EPISODE_CAP).
    // [seriesKey] is the Room series id OR the series title (legacy
    // callers pass the title).
    // ------------------------------------------------------------------

    private suspend fun resolveSeries(
        context: Context, seriesKey: String
    ): SeriesEntity? {
        val catalog = AppDatabase.get(context).catalogDao()
        catalog.seriesById(seriesKey)?.let { return it }
        return catalog.searchSeries(seriesKey).firstOrNull { it.title == seriesKey }
    }

    suspend fun episodesOf(context: Context, seriesId: String): List<LibraryItemEntity> {
        val catalog = AppDatabase.get(context).catalogDao()
        val series = resolveSeries(context, seriesId) ?: return emptyList()
        val pkgName = catalog.packageById(series.packageId)?.name
        val out = mutableListOf<LibraryItemEntity>()
        var offset = 0
        while (offset < EPISODE_CAP) {
            val page = catalog.episodesBySeriesPaged(series.id, PAGE_SIZE, offset)
            if (page.isEmpty()) break
            out += page.map {
                episodeToLegacy(it, pkgName, series.title, series.profileId)
            }
            offset += page.size
            if (page.size < PAGE_SIZE) break
        }
        return out
    }

    /** Episode count of a series, from COUNT (detail panel). */
    suspend fun episodeCount(context: Context, seriesKey: String): Int {
        val series = resolveSeries(context, seriesKey) ?: return 0
        return AppDatabase.get(context).catalogDao()
            .countEpisodesBySeries(series.id)
    }

    // ------------------------------------------------------------------
    // Favorites — stars only, defensive cap.
    // ------------------------------------------------------------------

    suspend fun favorites(context: Context): List<LibraryItemEntity> =
        AppDatabase.get(context).libraryDao().favorites()
            .filter { item ->
                val enabledIds = enabledSources(context).map { it.id }.toSet()
                item.sourceId == null || item.sourceId in enabledIds
            }
            .take(FAVORITE_CAP)

    suspend fun toggleFavorite(context: Context, item: LibraryItemEntity): Boolean {
        val next = !item.favorite
        AppDatabase.get(context).libraryDao().setFavorite(item.id, next)
        return next
    }

    // ------------------------------------------------------------------
    // Zapping / digit-zap — indexed, never a full list.
    // ------------------------------------------------------------------

    /** [channelNumber] is the 1-based number in the visible channel
     *  list (plan §36) — the number the remote digits zap to.
     *  Walks the global indexed stream page by page, skipping
     *  ManageStore-hidden rows; memory stays one page. */
    suspend fun channelByNumber(context: Context, number: Int): LibraryItemEntity? {
        if (number < 1) return null
        val catalog = AppDatabase.get(context).catalogDao()
        val ids = enabledProfileIds(context)
        if (ids.isEmpty()) return null
        // Fast bound: a number past the last channel must not walk
        // every page to discover that (750 queries on a huge list).
        val total = ids.sumOf { catalog.countChannelsByProfile(it) }
        if (number > total) return null
        val hidden = ManageStore.hiddenChannels(context)
        var seenVisible = 0
        var offset = 0
        while (true) {
            val page = catalog.channelsByProfilesPaged(ids, PAGE_SIZE, offset)
            if (page.isEmpty()) return null
            for (row in page) {
                if (row.id in hidden) continue
                seenVisible++
                if (seenVisible == number) {
                    val db = AppDatabase.get(context)
                    val fav = db.favoriteDao().all().map { it.itemId }.toSet()
                    val name = catalog.packageById(row.packageId)?.name
                    return channelToLegacy(row, name, row.id in fav)
                }
            }
            offset += page.size
            if (page.size < PAGE_SIZE) return null
        }
    }

    /** Visible channels as numbered play sources (1-based) for the
     *  full player. Streamed page by page — no entity list is ever
     *  retained — but the PlaySource list itself is still
     *  materialized (PlayerActivity owns it; a lazy controller
     *  zap is a follow-up, out of this pass's files). */
    /** T-103 — filter/catalog signature: the enabled profiles
     *  (id + updatedAt stamp each). Any enable/disable, import,
     *  rename or re-import changes it — so a cached catalog,
     *  search result or zap list built under an older signature
     *  must be rebuilt, never reused. */
    suspend fun catalogSignature(context: Context): String {
        val db = AppDatabase.get(context)
        return db.profileDao().enabled()
            .sortedBy { it.id }
            .joinToString(";") { "${it.id}:${it.updatedAt}" }
    }

    suspend fun channelPlaySources(context: Context): List<PlaySource> {
        val catalog = AppDatabase.get(context).catalogDao()
        val ids = enabledProfileIds(context)
        if (ids.isEmpty()) return emptyList()
        val hidden = ManageStore.hiddenChannels(context)
        val db = AppDatabase.get(context)
        val fav = db.favoriteDao().all().map { it.itemId }.toSet()
        val names = mutableMapOf<String, String?>()
        val out = mutableListOf<PlaySource>()
        var offset = 0
        var number = 0
        while (true) {
            val page = catalog.channelsByProfilesPaged(ids, PAGE_SIZE, offset)
            if (page.isEmpty()) break
            for (row in page) {
                if (row.id in hidden) continue
                if (row.packageId !in names) {
                    names[row.packageId] = catalog.packageById(row.packageId)?.name
                }
                number++
                out += playSourceOf(
                    channelToLegacy(row, names[row.packageId], row.id in fav),
                    isLive = true, channelNumber = number
                )
            }
            offset += page.size
            if (page.size < PAGE_SIZE) break
        }
        return out
    }

    /** [channelNumber] is the 1-based number in the visible channel
     *  list (plan §36) — the number the remote digits zap to. */
    fun playSourceOf(
        item: LibraryItemEntity,
        isLive: Boolean = false,
        channelNumber: Int? = null
    ): PlaySource =
        PlaySource(
            id = item.id, uri = item.uri, title = item.title,
            // T3: the playlist headers travel with the source —
            // Exo (default request properties + UA), VLC
            // (:http-custom-header) and mpv all read them.
            headers = item.headers,
            // T-119 / T-035: manifest-only headers + declared type.
            manifestHeaders = item.manifestHeaders,
            manifestType = item.manifestType,
            isLive = isLive || item.kind == ContentKind.CHANNEL.name,
            seriesId = item.seriesId, season = item.season,
            episodeIndex = item.episode ?: -1,
            channelNumber = channelNumber
        )

    /** Start playback, then open the full player. */
    fun openPlayer(context: Context, item: LibraryItemEntity, isLive: Boolean = false) {
        if (!UiSession.heavyActionAllowed()) return
        UiSession.previousChannelId = UiSession.currentChannelId?.takeIf { it != item.id }
        UiSession.currentChannelId = item.id
        UiSession.currentChannelTitle = item.title
        ZenoTvApp.controller.play(playSourceOf(item, isLive))
        context.startActivity(Intent(context, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, item.id)
            putExtra(PlayerActivity.EXTRA_TITLE, item.title)
            putExtra(PlayerActivity.EXTRA_URI, item.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, playSourceOf(item, isLive).isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, item.seriesId ?: "")
        })
    }
}

/** One loaded page: its rows, and whether the loader provably
 *  reached the end of the sequence (only then may the total
 *  shrink — a short page from a scan budget is not the end). */
data class PageLoad<T>(val rows: List<T>, val isEnd: Boolean)

/**
 * Sliding window over a paged sequence: at most 3 pages
 * ([PAGE_SIZE] rows each) are kept in memory; pages far from the
 * last loaded one are evicted. The adapter's item count is the
 * sequence's [totalCount]; unloaded positions bind as placeholders
 * and trigger a page load. [totalCount] may shrink when a page
 * load proves the sequence shorter than estimated (stale user
 * order) — the activity re-reads it after each load.
 */
class PagedWindow<T>(
    var totalCount: Int,
    private val pageSize: Int = ContentStore.PAGE_SIZE,
    private val loadPage: suspend (offset: Int, limit: Int) -> PageLoad<T>
) {
    private val pages = LinkedHashMap<Int, List<T>>()
    private val maxPages = 3

    /** Rows of one page, from cache or Room. */
    suspend fun loadPage(index: Int): List<T> {
        pages[index]?.let { return it }
        val res = loadPage(index * pageSize, pageSize)
        pages[index] = res.rows
        while (pages.size > maxPages) {
            val farthest = pages.keys.maxByOrNull { abs(it - index) } ?: break
            if (farthest == index) break
            pages.remove(farthest)
        }
        // Only a proven end shrinks the total — a short page from
        // a scan budget must never truncate the list.
        if (res.isEnd) {
            val proven = index * pageSize + res.rows.size
            if (proven < totalCount) totalCount = proven
        }
        return res.rows
    }

    /** Cached row at an absolute position, or null if its page is
     *  not loaded (placeholder). */
    fun cachedAt(pos: Int): T? {
        if (pos < 0 || pos >= totalCount) return null
        return pages[pos / pageSize]?.getOrNull(pos % pageSize)
    }

    /** Row at an absolute position, loading its page if needed. */
    suspend fun itemAt(pos: Int): T? {
        if (pos < 0 || pos >= totalCount) return null
        return loadPage(pos / pageSize).getOrNull(pos % pageSize)
    }

    fun isPageLoaded(index: Int): Boolean = pages.containsKey(index)

    /** (absolute position, row) for every cached row, in order. */
    fun cachedEntries(): List<Pair<Int, T>> {
        val out = mutableListOf<Pair<Int, T>>()
        for ((page, rows) in pages.entries.sortedBy { it.key }) {
            for ((i, row) in rows.withIndex()) {
                out += (page * pageSize + i) to row
            }
        }
        return out
    }

    /** Cached rows in order (manage dialogs operate on the loaded
     *  window — see the report). */
    fun snapshot(): List<T> = cachedEntries().map { it.second }

    /** Absolute position of a cached row id, or -1. */
    fun cachedPositionOf(id: String, idOf: (T) -> String): Int {
        for ((pos, row) in cachedEntries()) {
            if (idOf(row) == id) return pos
        }
        return -1
    }
}
