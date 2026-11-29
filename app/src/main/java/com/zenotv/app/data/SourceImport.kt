package com.zenotv.app.data

import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.ZenoTvApp

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Complete source import — the no-omissions rule (rule 12-أ).
 *
 * Three import methods, nothing else: m3u URL / m3u8 URL / local m3u
 * file. Every source is loaded in THREE phases:
 *  1. DISCOVERY — the whole list is scanned first and counted
 *     exactly (packages / channels / films / series). Nothing is
 *     stored yet.
 *  2. LOAD — every single discovered entry is stored, in batches,
 *     with progress. No limits, no truncation, no silently dropped
 *     entries: duplicate names, duplicate URLs, missing logos and
 *     unusual characters are all kept.
 *  3. VERIFICATION — the database is counted again per kind and
 *     the loaded totals must EXACTLY match the discovered counts.
 *     Any difference is a FAILURE: the transaction is rolled back
 *     and [ImportProgress.Failed] is reported, never hidden.
 *
 * Management is preserved (§41): on re-import, items are matched
 * by their natural key (profile + URL + title + source group,
 * occurrence among duplicates), so their ids — and therefore
 * their hidden / locked / order / current package and their
 * favorites — survive a refresh. Items the provider removed are
 * deleted; brand-new provider packages appear at the end and stay
 * visible when [Prefs.newPackagesVisible] is on.
 *
 * An m3u8 URL can be a channel LIST or a single HLS stream. The
 * content decides ([M3uParser.ParseResult.mediaPlaylist]): a media
 * playlist becomes ONE channel; a list is imported as a list.
 * No EPG is ever fetched (no x-tvg-url, no guide).
 *
 * Everything runs on Dispatchers.IO with progress callbacks; the UI
 * only renders what the callbacks report.
 */
object SourceImporter {

    data class SourceCounts(
        val channels: Int,
        val films: Int,
        val series: Int,
        val packages: Int = 0
    ) {
        val total: Int get() = channels + films + series + packages
        val itemsTotal: Int get() = channels + films + series
    }

    data class ImportResult(
        val profileId: String,
        val discovered: SourceCounts,
        val loaded: SourceCounts,
        val malformed: Int
    )

    sealed class ImportProgress {
        data class Discovering(val scanned: Int) : ImportProgress()
        data class Discovered(val counts: SourceCounts, val malformed: Int) : ImportProgress()
        data class Loading(val loaded: Int, val total: Int) : ImportProgress()
        data class Done(
            val counts: SourceCounts,
            val loaded: SourceCounts,
            val malformed: Int,
            val exactMatch: Boolean
        ) : ImportProgress()
        data class Failed(val message: String) : ImportProgress()
    }

    private const val BATCH = 500

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Default package (per kind) when an entry has no group-title. */
    private fun defaultPackageName(kind: PackageKind): String = when (kind) {
        PackageKind.CHANNEL -> "Chaînes"
        PackageKind.MOVIE -> "Films"
        PackageKind.SERIES -> "Séries"
    }

    // ------------------------------------------------------------------
    // Primary API — import into an existing profile
    // ------------------------------------------------------------------

    /** m3u list from a URL (streamed — never held whole in memory). */
    suspend fun importM3uUrl(
        profileId: String, url: String, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        if (url.isBlank()) {
            onProgress(ImportProgress.Failed("empty"))
            return@withContext null
        }
        val req = Request.Builder().url(url).build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onProgress(ImportProgress.Failed("HTTP ${resp.code}"))
                    return@withContext null
                }
                val reader = resp.body?.byteStream()?.bufferedReader()
                    ?: run {
                        onProgress(ImportProgress.Failed("empty"))
                        return@withContext null
                    }
                importReader(profileId, url, reader, db, onProgress)
            }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "network"))
            null
        }
    }

    /**
     * m3u8 link: a channel list (imported as a list) or a single HLS
     * stream (imported as one channel). The content decides.
     */
    suspend fun importM3u8Url(
        profileId: String, url: String, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = importM3uUrl(profileId, url, db, onProgress)

    /** Local m3u file on the device (SAF Uri, or file:// Uri). */
    suspend fun importLocalM3u(
        profileId: String, context: Context, uri: Uri, db: AppDatabase,
        onProgress: (ImportProgress) -> Unit
    ): ImportResult? = withContext(Dispatchers.IO) {
        val reader = try {
            if (uri.scheme == "file") {
                java.io.File(uri.path ?: "").bufferedReader()
            } else {
                context.contentResolver.openInputStream(uri)?.bufferedReader()
                    ?: run {
                        onProgress(ImportProgress.Failed("empty"))
                        return@withContext null
                    }
            }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "file"))
            return@withContext null
        }
        importReader(profileId, uri.toString(), reader, db, onProgress)
    }

    // ------------------------------------------------------------------
    // Legacy overloads — create a profile, then import into it.
    // Kept so the current UI compiles; new code creates the profile
    // first (ProfileRepository) and calls the primary API above.
    // ------------------------------------------------------------------

    @Deprecated("Create the profile with ProfileRepository, then use importM3uUrl(profileId, …).")
    suspend fun importM3uUrl(
        name: String, url: String, @Suppress("UNUSED_PARAMETER") dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val db = AppDatabase.get(ZenoTvApp.instance)
        val profile = ProfileRepository(db)
            .create(name, SourceType.M3U_URL, url)
            .getOrElse {
                onProgress(ImportProgress.Failed(it.message ?: "profiles"))
                return@withContext null
            }
        importM3uUrl(profile.id, url, db, onProgress)?.discovered
    }

    @Deprecated("Create the profile with ProfileRepository, then use importLocalM3u(profileId, …).")
    suspend fun importLocalM3u(
        context: Context, uri: Uri, @Suppress("UNUSED_PARAMETER") dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val db = AppDatabase.get(ZenoTvApp.instance)
        val profile = ProfileRepository(db)
            .create("Fichier local", SourceType.M3U_FILE, uri.toString())
            .getOrElse {
                onProgress(ImportProgress.Failed(it.message ?: "profiles"))
                return@withContext null
            }
        importLocalM3u(profile.id, context, uri, db, onProgress)?.discovered
    }

    // ------------------------------------------------------------------
    // Shared parse + load
    // ------------------------------------------------------------------

    private suspend fun importReader(
        profileId: String, sourceRef: String, reader: BufferedReader,
        db: AppDatabase, onProgress: (ImportProgress) -> Unit
    ): ImportResult? {
        // Phase 1 — DISCOVERY: parse the whole list, count exactly.
        val parsed = M3uParser.parse(reader) { scanned ->
            onProgress(ImportProgress.Discovering(scanned))
        }
        val profile = db.profileDao().byId(profileId)
        val entries = when {
            parsed.mediaPlaylist -> {
                // Single HLS stream: one channel, titled after the profile.
                listOf(
                    M3uParser.M3uEntry(
                        title = profile?.name ?: titleFromUrl(sourceRef),
                        url = sourceRef, logo = null, group = null,
                        tvgId = null, kind = ContentKind.CHANNEL
                    )
                )
            }
            parsed.entries.isEmpty() -> {
                onProgress(ImportProgress.Failed("empty"))
                return null
            }
            else -> parsed.entries
        }
        val cls = M3uParser.classify(entries)
        // Series are counted as SERIES (grouped by title), not as
        // episode entries — the loaded count is the series rows.
        val discoveredSeries = entries
            .filter { it.kind == ContentKind.SERIES }
            .map {
                (it.seriesTitle ?: it.title) to
                    (it.group ?: defaultPackageName(PackageKind.SERIES))
            }.distinct().size
        val discoveredPackages = entries.map {
            val kind = when (it.kind) {
                ContentKind.CHANNEL -> PackageKind.CHANNEL
                ContentKind.FILM -> PackageKind.MOVIE
                else -> PackageKind.SERIES
            }
            kind to (it.group ?: defaultPackageName(kind))
        }.distinct().size
        val discovered = SourceCounts(
            channels = cls.channels.size, films = cls.films.size,
            series = discoveredSeries, packages = discoveredPackages
        )
        onProgress(ImportProgress.Discovered(discovered, parsed.malformedLines))

        // Phases 2 + 3 — load + verify in ONE transaction. Any
        // mismatch throws inside the transaction and rolls back.
        val loaded: SourceCounts
        try {
            loaded = db.withTransaction {
                loadIntoProfile(db, profileId, entries, discovered, onProgress)
            }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "import"))
            return null
        }
        onProgress(ImportProgress.Done(discovered, loaded, parsed.malformedLines, true))
        return ImportResult(profileId, discovered, loaded, parsed.malformedLines)
    }

    private fun titleFromUrl(url: String): String {
        val name = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return name.ifEmpty { url }
    }

    /**
     * The load itself. Must run inside [withTransaction].
     * Returns the counts read back from the database; throws when
     * they differ from [discovered] (the transaction then rolls back).
     */
    private suspend fun loadIntoProfile(
        db: AppDatabase, profileId: String, entries: List<M3uParser.M3uEntry>,
        discovered: SourceCounts, onProgress: (ImportProgress) -> Unit
    ): SourceCounts {
        val catalog = db.catalogDao()
        val profiles = db.profileDao()
        val favorites = db.favoriteDao()

        // ---- existing state (for matching, management is preserved) ----
        // Provider packages only for matching: a user package that
        // happens to share a provider group's name is NOT the same package.
        val existingPkgs = catalog.packagesByProfile(profileId)
        val pkgByKey = existingPkgs.filter { !it.userCreated }
            .associateBy { it.kind to it.sourcePackageId }
        val pkgNameById = existingPkgs.associate { it.id to it.sourcePackageId }
        val pkgKindById = existingPkgs.associate { it.id to it.kind }
        val pkgSortNext = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) {
            val cur = pkgSortNext[pkg.id] ?: 0
            if (pkg.sortOrder >= cur) pkgSortNext[pkg.id] = pkg.sortOrder + 1
        }
        val maxPkgSort = mutableMapOf<String, Int>()
        for (pkg in existingPkgs) {
            val cur = maxPkgSort[pkg.kind] ?: -1
            if (pkg.sortOrder > cur) maxPkgSort[pkg.kind] = pkg.sortOrder
        }

        fun groupOf(e: M3uParser.M3uEntry, kind: PackageKind): String =
            e.group ?: defaultPackageName(kind)

        // Package lookup/creation, in first-seen order. New provider
        // packages are appended at the end (highest sortOrder).
        val pkgUpserts = mutableListOf<PackageEntity>()
        val pkgByKeyLive = pkgByKey.toMutableMap()
        var pkgOriginIndex = 0
        val pkgOrigin = mutableMapOf<Pair<String, String>, Int>()
        for (pkg in existingPkgs) {
            if (!pkg.userCreated) {
                if (pkgOrigin.putIfAbsent(pkg.kind to pkg.sourcePackageId, pkgOriginIndex) == null) {
                    pkgOriginIndex++
                }
            }
        }
        fun ensurePackage(kind: PackageKind, group: String): PackageEntity {
            val key = kind.name to group
            pkgByKeyLive[key]?.let { return it }
            val sort = (maxPkgSort[kind.name] ?: -1) + 1
            maxPkgSort[kind.name] = sort
            val pkg = PackageEntity(
                id = UUID.randomUUID().toString(),
                profileId = profileId, sourcePackageId = group, name = group,
                kind = kind.name,
                hidden = !Prefs.newPackagesVisible,
                sortOrder = sort, originSortOrder = pkgOriginIndex
            )
            pkgOriginIndex++
            pkgByKeyLive[key] = pkg
            pkgUpserts += pkg
            pkgSortNext[pkg.id] = 0
            return pkg
        }

        // ---- existing items, keyed by natural key (occurrence queues) ----
        val channelQueue = mutableMapOf<String, ArrayDeque<ChannelEntity>>()
        for (c in catalog.channelsByProfile(profileId)) {
            val g = pkgNameById[c.packageId]
                ?: pkgKindById[c.packageId]?.let {
                    defaultPackageName(PackageKind.valueOf(it))
                } ?: defaultPackageName(PackageKind.CHANNEL)
            val key = listOf(c.sourceUrl, c.name, g).joinToString("\u0001")
            channelQueue.getOrPut(key) { ArrayDeque() }.addLast(c)
        }
        val movieQueue = mutableMapOf<String, ArrayDeque<MovieEntity>>()
        for (m in catalog.moviesByProfile(profileId)) {
            val g = pkgNameById[m.packageId] ?: defaultPackageName(PackageKind.MOVIE)
            val key = listOf(m.sourceUrl, m.title, g).joinToString("\u0001")
            movieQueue.getOrPut(key) { ArrayDeque() }.addLast(m)
        }
        val seriesQueue = mutableMapOf<String, ArrayDeque<SeriesEntity>>()
        for (s in catalog.seriesByProfile(profileId)) {
            val g = pkgNameById[s.packageId] ?: defaultPackageName(PackageKind.SERIES)
            val key = listOf(s.title, g).joinToString("\u0001")
            seriesQueue.getOrPut(key) { ArrayDeque() }.addLast(s)
        }
        val episodeQueues = mutableMapOf<String, MutableMap<String, ArrayDeque<EpisodeEntity>>>()
        for (s in catalog.seriesByProfile(profileId)) {
            val map = mutableMapOf<String, ArrayDeque<EpisodeEntity>>()
            for (e in catalog.episodesBySeries(s.id)) {
                val key = "${e.seasonNumber}:${e.episodeNumber}"
                map.getOrPut(key) { ArrayDeque() }.addLast(e)
            }
            episodeQueues[s.id] = map
        }

        val channelUpserts = mutableListOf<ChannelEntity>()
        val movieUpserts = mutableListOf<MovieEntity>()
        val seriesUpserts = mutableListOf<SeriesEntity>()
        val episodeUpserts = mutableListOf<EpisodeEntity>()
        val keptPackageIds = existingPkgs.filter { it.userCreated }.map { it.id }.toMutableSet()
        val keptChannelIds = mutableSetOf<String>()
        val keptMovieIds = mutableSetOf<String>()
        val keptSeriesIds = mutableSetOf<String>()
        val deletedIds = mutableSetOf<String>()
        var channelNumber = 0
        var processed = 0
        val totalItems = entries.size

        // Origin order inside each package (for originSortOrder).
        val originIndexByPackage = mutableMapOf<String, Int>()

        fun nextSort(packageId: String): Int {
            val next = pkgSortNext[packageId] ?: 0
            pkgSortNext[packageId] = next + 1
            return next
        }

        fun nextOrigin(packageId: String): Int {
            val next = originIndexByPackage[packageId] ?: 0
            originIndexByPackage[packageId] = next + 1
            return next
        }

        // ---- series entries are grouped: one Series + its Episodes ----
        val seriesGroups = LinkedHashMap<String, MutableList<M3uParser.M3uEntry>>()
        val ordered = mutableListOf<M3uParser.M3uEntry>()
        for (e in entries) {
            if (e.kind == ContentKind.SERIES) {
                val base = e.seriesTitle ?: e.title
                val g = groupOf(e, PackageKind.SERIES)
                seriesGroups.getOrPut("$base\u0001$g") { mutableListOf() }.add(e)
            } else {
                ordered.add(e)
            }
        }

        // ---- channels & films ----
        for (e in ordered) {
            when (e.kind) {
                ContentKind.CHANNEL -> {
                    val pkg = ensurePackage(PackageKind.CHANNEL, groupOf(e, PackageKind.CHANNEL))
                    keptPackageIds += pkg.id
                    channelNumber++
                    val key = listOf(e.url, e.title, groupOf(e, PackageKind.CHANNEL))
                        .joinToString("\u0001")
                    val old = channelQueue[key]?.removeFirstOrNull()
                    val origin = nextOrigin(pkg.id)
                    if (old != null) {
                        keptChannelIds += old.id
                        channelUpserts += old.copy(
                            sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                            channelNumber = channelNumber,
                            originSortOrder = origin, originPackageId = pkg.id
                        )
                    } else {
                        channelUpserts += ChannelEntity(
                            id = UUID.randomUUID().toString(),
                            profileId = profileId, packageId = pkg.id,
                            sourceUrl = e.url, name = e.title, logoUrl = e.logo,
                            channelNumber = channelNumber,
                            sortOrder = nextSort(pkg.id), originSortOrder = origin,
                            originPackageId = pkg.id
                        ).also { keptChannelIds += it.id }
                    }
                }
                ContentKind.FILM -> {
                    val pkg = ensurePackage(PackageKind.MOVIE, groupOf(e, PackageKind.MOVIE))
                    keptPackageIds += pkg.id
                    val key = listOf(e.url, e.title, groupOf(e, PackageKind.MOVIE))
                        .joinToString("\u0001")
                    val old = movieQueue[key]?.removeFirstOrNull()
                    val origin = nextOrigin(pkg.id)
                    if (old != null) {
                        keptMovieIds += old.id
                        movieUpserts += old.copy(
                            sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                            originSortOrder = origin, originPackageId = pkg.id
                        )
                    } else {
                        movieUpserts += MovieEntity(
                            id = UUID.randomUUID().toString(),
                            profileId = profileId, packageId = pkg.id,
                            sourceUrl = e.url, title = e.title, posterUrl = e.logo,
                            sortOrder = nextSort(pkg.id), originSortOrder = origin,
                            originPackageId = pkg.id
                        ).also { keptMovieIds += it.id }
                    }
                }
                else -> Unit
            }
            processed++
            if (processed % 200 == 0) {
                onProgress(ImportProgress.Loading(processed, totalItems))
            }
        }

        // ---- series + episodes ----
        for ((_, eps) in seriesGroups) {
            val first = eps.first()
            val pkg = ensurePackage(PackageKind.SERIES, groupOf(first, PackageKind.SERIES))
            keptPackageIds += pkg.id
            val base = first.seriesTitle ?: first.title
            val key = listOf(base, groupOf(first, PackageKind.SERIES)).joinToString("\u0001")
            val old = seriesQueue[key]?.removeFirstOrNull()
            val origin = nextOrigin(pkg.id)
            val seriesId: String
            var maxSeason = 0
            if (old != null) {
                seriesId = old.id
                keptSeriesIds += old.id
                seriesUpserts += old.copy(
                    sourceUrl = first.url, title = base, posterUrl = first.logo,
                    originSortOrder = origin, originPackageId = pkg.id
                )
            } else {
                seriesId = UUID.randomUUID().toString()
                seriesUpserts += SeriesEntity(
                    id = seriesId, profileId = profileId, packageId = pkg.id,
                    sourceUrl = first.url, title = base, posterUrl = first.logo,
                    sortOrder = nextSort(pkg.id), originSortOrder = origin,
                    originPackageId = pkg.id
                )
                keptSeriesIds += seriesId
            }
            val epQueue = episodeQueues[seriesId]
            var nextEp = 1
            for (ep in eps) {
                val season = ep.season ?: 1
                val episodeNo = ep.episode ?: nextEp
                if (episodeNo >= nextEp) nextEp = episodeNo + 1
                if (season > maxSeason) maxSeason = season
                val epKey = "$season:$episodeNo"
                val oldEp = epQueue?.get(epKey)?.removeFirstOrNull()
                if (oldEp != null) {
                    episodeUpserts += oldEp.copy(
                        title = ep.title, sourceUrl = ep.url, thumbUrl = ep.logo
                    )
                } else {
                    episodeUpserts += EpisodeEntity(
                        id = UUID.randomUUID().toString(), seriesId = seriesId,
                        seasonNumber = season, episodeNumber = episodeNo,
                        title = ep.title, sourceUrl = ep.url, thumbUrl = ep.logo
                    )
                }
                processed++
                if (processed % 200 == 0) {
                    onProgress(ImportProgress.Loading(processed, totalItems))
                }
            }
            val idx = seriesUpserts.indexOfLast { it.id == seriesId }
            if (idx >= 0) {
                val s = seriesUpserts[idx]
                seriesUpserts[idx] = s.copy(seasonsCount = maxOf(s.seasonsCount, maxSeason))
            }
        }
        onProgress(ImportProgress.Loading(processed, totalItems))

        // ---- write (batched) ----
        // Existing provider packages keep their stored order; only
        // refresh originSortOrder for packages seen in this import.
        for (pkg in existingPkgs) {
            if (!pkg.userCreated) {
                val origin = pkgOrigin[pkg.kind to pkg.sourcePackageId]
                if (origin != null && pkg.originSortOrder != origin) {
                    pkgUpserts += pkg.copy(originSortOrder = origin)
                }
            }
        }
        pkgUpserts.chunked(BATCH).forEach { catalog.upsertPackages(it) }
        channelUpserts.chunked(BATCH).forEach { catalog.upsertChannels(it) }
        movieUpserts.chunked(BATCH).forEach { catalog.upsertMovies(it) }
        seriesUpserts.chunked(BATCH).forEach { catalog.upsertSeriesList(it) }
        episodeUpserts.chunked(BATCH).forEach { catalog.upsertEpisodes(it) }

        // ---- delete what the provider removed (favorites go with it) ----
        for (queue in channelQueue.values) for (c in queue) deletedIds += c.id
        for (queue in movieQueue.values) for (m in queue) deletedIds += m.id
        for (queue in seriesQueue.values) for (s in queue) deletedIds += s.id
        for ((_, map) in episodeQueues) for (queue in map.values) {
            for (e in queue) deletedIds += e.id
        }
        if (deletedIds.isNotEmpty()) favorites.deleteByIds(deletedIds.toList())
        if (keptChannelIds.isNotEmpty()) {
            catalog.deleteChannelsNotIn(profileId, keptChannelIds.toList())
        } else {
            catalog.deleteChannelsByProfile(profileId)
        }
        if (keptMovieIds.isNotEmpty()) {
            catalog.deleteMoviesNotIn(profileId, keptMovieIds.toList())
        } else {
            catalog.deleteMoviesByProfile(profileId)
        }
        if (keptSeriesIds.isNotEmpty()) {
            catalog.deleteSeriesNotIn(profileId, keptSeriesIds.toList())
        } else {
            catalog.deleteSeriesByProfile(profileId)
        }
        // Episodes of kept series that were not in this import.
        for (seriesId in keptSeriesIds) {
            val kept = episodeUpserts.filter { it.seriesId == seriesId }.map { it.id }
            if (kept.isNotEmpty()) catalog.deleteEpisodesNotIn(seriesId, kept)
            else catalog.deleteEpisodesBySeries(seriesId)
        }
        // Provider packages not seen in this import are deleted.
        // User packages are never deleted by an import.
        for (kind in PackageKind.values()) {
            val keptForKind = existingPkgs
                .filter { it.kind == kind.name && !it.userCreated && it.id in keptPackageIds }
                .map { it.id } + pkgUpserts
                .filter { it.kind == kind.name }
                .map { it.id }
            if (keptForKind.isNotEmpty()) {
                catalog.deletePackagesNotIn(profileId, kind.name, keptForKind)
            } else {
                for (pkg in existingPkgs) {
                    if (pkg.kind == kind.name && !pkg.userCreated) {
                        catalog.deletePackage(pkg.id)
                    }
                }
            }
        }

        // ---- verification (inside the transaction): counts must match ----
        // Packages are counted provider-only: user packages are not
        // part of the discovered counts.
        val loaded = SourceCounts(
            channels = catalog.countChannelsByProfile(profileId),
            films = catalog.countMoviesByProfile(profileId),
            series = catalog.countSeriesByProfile(profileId),
            packages = catalog.countProviderPackagesByProfile(profileId)
        )
        if (loaded != discovered) {
            throw IllegalStateException(
                "counts mismatch: discovered=$discovered loaded=$loaded"
            )
        }
        profiles.setCounts(
            profileId, loaded.packages, loaded.channels, loaded.films, loaded.series
        )
        return loaded
    }
}
