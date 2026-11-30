package com.zenotv.app.data

import com.zenotv.app.DnsConfig
import com.zenotv.app.VlcUserAgent

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Repositories: profiles, §41 management, favorites.
 *
 * The device-video library (MediaStore) was REMOVED (BUILD_SPEC
 * §13.1): content comes from the playlists only. The
 * [MediaStoreRepository] stub below exists only so the old call
 * sites keep compiling until their owners remove them — it scans
 * nothing and always returns an empty list.
 *
 * OpenSubtitles and TMDb are kept as-is (key-gated, off by
 * default): BUILD_SPEC does not remove them (§39 lists them among
 * the competitive features whose implementation plan is still
 * open, §15). Without a key they stay off and the app never
 * pretends they work. Subtitle files (.srt/.ass/.vtt) next to a
 * video are always found locally, no key needed.
 */

// ---------------------------------------------------------------------
// Profiles — up to 20, one card each (enable/disable, edit, delete)
// ---------------------------------------------------------------------

class ProfileRepository(private val db: AppDatabase) {

    companion object {
        /** Hard limit (BUILD_SPEC §2): at most 20 profiles. */
        const val MAX_PROFILES = 20

        /** User-facing (French) message when profile creation fails
         *  for any reason other than the 20-profile limit — shown on
         *  the add screen, never a raw exception message (raw
         *  messages can carry SQL). Shared by [create] and its call
         *  sites in AddListActivity. */
        const val CREATE_FAILED_MESSAGE =
            "Échec de la création du profil : veuillez réessayer"
    }

    private val profiles get() = db.profileDao()
    private val catalog get() = db.catalogDao()
    private val favorites get() = db.favoriteDao()

    suspend fun all(): List<ProfileEntity> = profiles.all()

    suspend fun enabled(): List<ProfileEntity> = profiles.enabled()

    suspend fun byId(id: String): ProfileEntity? = profiles.byId(id)

    suspend fun count(): Int = profiles.count()

    /** True when at least one profile is enabled (else: empty state + Profile button). */
    suspend fun hasEnabled(): Boolean = profiles.enabled().isNotEmpty()

    /**
     * Create a profile (enabled by default). Fails when 20 profiles
     * already exist — the UI shows the limit message.
     *
     * Coach's standing rule (v1.0.3): adding a new list NEVER touches
     * the old lists — no data deleted, no profile disabled. This
     * only inserts the new profile; every other profile keeps its
     * rows and its enabled state, and content stays merged from all
     * enabled profiles (`mergedPackages` / `enabled = 1`).
     */
    suspend fun create(
        name: String, sourceType: SourceType, sourceRef: String
    ): Result<ProfileEntity> {
        // Check + insert inside ONE transaction (v1.0.4): two
        // simultaneous creates could otherwise both pass the
        // 20-profile check and push the count to 21.
        //
        // CRASH FIX (v1.0.5 — profile-creation crash, coach
        // 2026-11-30 15:14): a Room failure inside this transaction
        // used to THROW out of create() — and both call sites in
        // AddListActivity only handled Result.failure, so the
        // exception escaped the lifecycleScope launch uncaught and
        // killed the app in the middle of creating a profile. Every
        // failure is now a Result.failure with a fixed French
        // message (never a raw exception message); the call sites
        // show it on the add screen.
        return try {
            db.withTransaction {
                if (profiles.count() >= MAX_PROFILES) {
                    Result.failure(
                        IllegalStateException("Limite de 20 profils atteinte")
                    )
                } else {
                    val profile = ProfileEntity(
                        id = UUID.randomUUID().toString(),
                        name = name.ifBlank { "Liste" },
                        sourceType = sourceType.name,
                        sourceRef = sourceRef,
                        enabled = true
                    )
                    profiles.upsert(profile)
                    Result.success(profile)
                }
            }
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(CREATE_FAILED_MESSAGE, t))
        }
    }

    suspend fun rename(id: String, name: String) {
        profiles.rename(id, name.ifBlank { "Liste" })
    }

    /** Disabling never deletes: the profile stays, dimmed, re-enableable. */
    suspend fun setEnabled(id: String, enabled: Boolean) {
        profiles.setEnabled(id, enabled)
    }

    suspend fun delete(id: String) {
        db.withTransaction {
            favorites.deleteForProfile(id)
            // Watch history rows of this profile's items go with it
            // (v1.0.4: they used to stay orphaned, pointing at
            // deleted ids, still shown in history).
            db.historyDao().deleteForProfile(id)
            profiles.delete(id) // FK cascade removes packages + content.
        }
    }
}

// ---------------------------------------------------------------------
// Management (§41) — hide / reorder / move / lock / show hidden
// ---------------------------------------------------------------------

class ManagementRepository(private val db: AppDatabase) {

    private val catalog get() = db.catalogDao()

    // -- packages (channel packages + VOD packages) --

    /** Merged packages of every enabled profile: visible first, hidden last (dimmed, no tag). */
    suspend fun packages(kind: PackageKind): List<PackageEntity> =
        catalog.mergedPackages(kind.name)

    suspend fun visiblePackages(kind: PackageKind): List<PackageEntity> =
        catalog.mergedPackages(kind.name).filter { !it.hidden }

    suspend fun hiddenPackages(kind: PackageKind): List<PackageEntity> =
        catalog.mergedPackages(kind.name).filter { it.hidden }

    suspend fun setPackagesHidden(ids: List<String>, hidden: Boolean) {
        // One transaction (v1.0.4): a crash mid-loop used to leave
        // half the packages in the new state and half in the old one.
        db.withTransaction {
            for (id in ids) {
                catalog.packageById(id)?.let {
                    catalog.updatePackage(it.copy(hidden = hidden))
                }
            }
        }
    }

    suspend fun setPackagesLocked(ids: List<String>, locked: Boolean) {
        db.withTransaction {
            for (id in ids) {
                catalog.packageById(id)?.let {
                    catalog.updatePackage(it.copy(locked = locked))
                }
            }
        }
    }

    /**
     * Save an explicit package order (the UI computes the new order —
     * including moving a multi-selected block as one, keeping the
     * relative order inside the block).
     */
    suspend fun reorderPackages(orderedIds: List<String>) {
        db.withTransaction {
            orderedIds.forEachIndexed { index, id ->
                catalog.packageById(id)?.let {
                    if (it.sortOrder != index) {
                        catalog.updatePackage(it.copy(sortOrder = index))
                    }
                }
            }
        }
    }

    /** "+ Nouvelle liste": an empty user package, last in the list. */
    suspend fun addUserPackage(
        profileId: String, kind: PackageKind, name: String
    ): PackageEntity {
        val sort = catalog.maxPackageSortOrder(profileId, kind.name) + 1
        val pkg = PackageEntity(
            id = UUID.randomUUID().toString(),
            profileId = profileId, sourcePackageId = name, name = name,
            kind = kind.name, userCreated = true,
            sortOrder = sort, originSortOrder = sort
        )
        catalog.upsertPackage(pkg)
        return pkg
    }

    /**
     * Delete a user package (provider packages can never be deleted).
     * Its channels / movies / series automatically return to their
     * origin packages. Returns how many items moved back.
     */
    suspend fun deleteUserPackage(packageId: String): Int {
        val pkg = catalog.packageById(packageId) ?: return 0
        if (!pkg.userCreated) return 0
        var moved = 0
        db.withTransaction {
            val channels = catalog.channelsByPackage(packageId)
            val movies = catalog.moviesByPackage(packageId)
            val series = catalog.seriesByPackage(packageId)
            val nextSort = mutableMapOf<String, Int>()
            // Next free sortOrder at the END of [destId], caching the
            // running value so a batch of moved items keeps its order.
            suspend fun endOf(destId: String): Int {
                val cur = nextSort[destId]
                if (cur != null) return cur
                val max = (
                    catalog.channelsByPackage(destId).map { it.sortOrder } +
                        catalog.moviesByPackage(destId).map { it.sortOrder } +
                        catalog.seriesByPackage(destId).map { it.sortOrder }
                    ).maxOrNull() ?: -1
                nextSort[destId] = max + 1
                return max + 1
            }
            // Where an item returns to: its origin package — unless
            // that package is gone (legacy/corrupt row), in which
            // case the profile's default package ("Sans groupe"),
            // created if needed. Never a dangling packageId (v1.0.4).
            suspend fun destinationFor(kind: PackageKind, originPackageId: String): String {
                if (catalog.packageById(originPackageId) != null) return originPackageId
                return defaultPackageId(pkg.profileId, kind)
            }
            for (c in channels) {
                val destId = destinationFor(PackageKind.CHANNEL, c.originPackageId)
                val sort = endOf(destId)
                nextSort[destId] = sort + 1
                catalog.updateChannel(
                    c.copy(packageId = destId, sortOrder = sort)
                )
                moved++
            }
            for (m in movies) {
                val destId = destinationFor(PackageKind.MOVIE, m.originPackageId)
                val sort = endOf(destId)
                nextSort[destId] = sort + 1
                catalog.updateMovie(
                    m.copy(packageId = destId, sortOrder = sort)
                )
                moved++
            }
            for (s in series) {
                val destId = destinationFor(PackageKind.SERIES, s.originPackageId)
                val sort = endOf(destId)
                nextSort[destId] = sort + 1
                catalog.updateSeries(
                    s.copy(packageId = destId, sortOrder = sort)
                )
                moved++
            }
            catalog.deletePackage(packageId)
        }
        return moved
    }

    /** The profile's default package ("Sans groupe") for a kind —
     *  found, or created at the end of the list. */
    private suspend fun defaultPackageId(profileId: String, kind: PackageKind): String {
        catalog.packagesByProfile(profileId)
            .firstOrNull {
                it.kind == kind.name && it.sourcePackageId == "Sans groupe" &&
                    !it.userCreated
            }?.let { return it.id }
        val sort = catalog.maxPackageSortOrder(profileId, kind.name) + 1
        val pkg = PackageEntity(
            id = UUID.randomUUID().toString(),
            profileId = profileId, sourcePackageId = "Sans groupe",
            name = "Sans groupe", kind = kind.name,
            sortOrder = sort, originSortOrder = sort
        )
        catalog.upsertPackage(pkg)
        return pkg.id
    }

    // -- channels --

    /** Channels of a package: visible first (user order), hidden last, dimmed. */
    suspend fun channels(packageId: String): List<ChannelEntity> =
        catalog.channelsByPackage(packageId)

    /** Channels for zapping: visible only, in user order. */
    suspend fun zappingChannels(packageId: String): List<ChannelEntity> =
        catalog.visibleChannelsByPackage(packageId)

    suspend fun setChannelsHidden(ids: List<String>, hidden: Boolean) {
        // One transaction (v1.0.4): a crash mid-loop used to leave
        // half the channels in the new state and half in the old one.
        db.withTransaction {
            for (id in ids) {
                catalog.channelById(id)?.let {
                    catalog.updateChannel(it.copy(hidden = hidden))
                }
            }
        }
    }

    /** Save an explicit channel order inside its package (block moves included). */
    suspend fun reorderChannels(orderedIds: List<String>) {
        db.withTransaction {
            orderedIds.forEachIndexed { index, id ->
                catalog.channelById(id)?.let {
                    if (it.sortOrder != index) {
                        catalog.updateChannel(it.copy(sortOrder = index))
                    }
                }
            }
        }
    }

    /**
     * Move channels to another package: they leave the old one and
     * enter at the END of the new one, keeping their relative order.
     * The target must be a CHANNEL package — a channel moved into a
     * film/series package would vanish from every screen (v1.0.4).
     */
    suspend fun moveChannels(ids: List<String>, targetPackageId: String) {
        val target = catalog.packageById(targetPackageId) ?: return
        if (target.kind != PackageKind.CHANNEL.name) return
        db.withTransaction {
            var next = (
                catalog.channelsByPackage(targetPackageId).map { it.sortOrder } +
                    catalog.moviesByPackage(targetPackageId).map { it.sortOrder } +
                    catalog.seriesByPackage(targetPackageId).map { it.sortOrder }
                ).maxOrNull()?.plus(1) ?: 0
            for (id in ids) {
                catalog.channelById(id)?.let {
                    catalog.updateChannel(
                        it.copy(packageId = targetPackageId, sortOrder = next++)
                    )
                }
            }
        }
    }

    // -- reset --

    /**
     * "Réinitialiser les listes": everything back to the source
     * layout (order, visibility, locks, packages). All profiles
     * when [profileId] is null, one profile otherwise. The UI
     * confirms first.
     */
    suspend fun resetLists(profileId: String? = null) {
        db.withTransaction {
            if (profileId == null) {
                catalog.resetAllPackagesManagement()
                catalog.resetAllChannelsManagement()
                catalog.resetAllMoviesManagement()
                catalog.resetAllSeriesManagement()
            } else {
                catalog.resetPackagesManagement(profileId)
                catalog.resetChannelsManagement(profileId)
                catalog.resetMoviesManagement(profileId)
                catalog.resetSeriesManagement(profileId)
            }
        }
    }
}

// ---------------------------------------------------------------------
// Favorites — a star on a channel, movie or series (instant both ways)
// ---------------------------------------------------------------------

class FavoritesRepository(private val db: AppDatabase) {

    private val favorites get() = db.favoriteDao()
    private val catalog get() = db.catalogDao()

    suspend fun isFavorite(kind: FavoriteKind, itemId: String): Boolean =
        favorites.count(kind.name, itemId) > 0

    suspend fun add(kind: FavoriteKind, itemId: String) {
        favorites.insert(FavoriteEntity(itemType = kind.name, itemId = itemId))
    }

    suspend fun remove(kind: FavoriteKind, itemId: String) {
        favorites.delete(kind.name, itemId)
    }

    /** Toggle the star; returns the new state (true = now a favorite). */
    suspend fun toggle(kind: FavoriteKind, itemId: String): Boolean {
        return if (isFavorite(kind, itemId)) {
            remove(kind, itemId)
            false
        } else {
            add(kind, itemId)
            true
        }
    }

    // SQLite's variable limit is 999 on API 28: an IN (:ids) with
    // more ids than that crashes (v1.0.4 — a user with >999 favorites
    // crashed the Favori screen). Every favorites list is fetched in
    // batches of 500, like the import's BATCH.
    private companion object {
        private const val IDS_BATCH = 500
    }

    suspend fun favoriteChannels(): List<ChannelEntity> {
        val ids = favorites.byType(FavoriteKind.CHANNEL.name).map { it.itemId }
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<ChannelEntity>()
        for (chunk in ids.chunked(IDS_BATCH)) out += catalog.channelsByIds(chunk)
        return out.sortedBy { it.name }
    }

    suspend fun favoriteMovies(): List<MovieEntity> {
        val ids = favorites.byType(FavoriteKind.MOVIE.name).map { it.itemId }
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<MovieEntity>()
        for (chunk in ids.chunked(IDS_BATCH)) out += catalog.moviesByIds(chunk)
        return out.sortedBy { it.title }
    }

    suspend fun favoriteSeries(): List<SeriesEntity> {
        val ids = favorites.byType(FavoriteKind.SERIES.name).map { it.itemId }
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<SeriesEntity>()
        for (chunk in ids.chunked(IDS_BATCH)) out += catalog.seriesByIds(chunk)
        return out.sortedBy { it.title }
    }
}

// ---------------------------------------------------------------------
// Device videos — REMOVED (BUILD_SPEC §13.1)
// ---------------------------------------------------------------------

/**
 * REMOVED: Zeno TV has no device-video library — content comes from
 * the playlists only. No MediaStore scan, no BUCKET_DISPLAY_NAME,
 * no local-video tabs. This stub exists only so the old call sites
 * keep compiling until their owners remove them; it scans nothing
 * and always returns an empty list.
 */
@Deprecated("MediaStore scan removed (BUILD_SPEC §13.1) — always returns an empty list.")
object MediaStoreRepository {
    @Suppress("UNUSED_PARAMETER")
    suspend fun scanDeviceVideos(context: Context): List<LibraryItemEntity> = emptyList()
}

/** OpenSubtitles REST client — needs an API key from Settings (off by default). */
object SubtitleDownloader {

    /**
     * T-120: the key-gated entry point — reads the stored key from
     * [Prefs.openSubtitlesKey]. With no key stored (the default)
     * this is a no-op returning an empty list: the feature is OFF
     * until the user pastes a key in Settings. The UI call site
     * (a subtitle picker in the player) is a UI addition and waits
     * for a coach decision.
     */
    suspend fun searchWithStoredKey(
        query: String, languages: String = "fr,en,ar"
    ): List<SubtitleResult> =
        search(com.zenotv.app.Prefs.openSubtitlesKey, query, languages)

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class SubtitleResult(val language: String, val fileName: String, val downloadUrl: String)

    suspend fun search(
        apiKey: String, query: String, languages: String = "fr,en,ar"
    ): List<SubtitleResult> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext emptyList()
        val url = "https://api.opensubtitles.com/api/v1/subtitles" +
            "?query=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&languages=$languages"
        val req = Request.Builder().url(url)
            .header("Api-Key", apiKey)
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("data") ?: return@withContext emptyList()
                val out = mutableListOf<SubtitleResult>()
                for (i in 0 until arr.length()) {
                    val attrs = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                    val file = attrs.optJSONArray("files")?.optJSONObject(0) ?: continue
                    out += SubtitleResult(
                        language = attrs.optString("language"),
                        fileName = file.optString("file_name"),
                        downloadUrl = attrs.optString("download_url")
                    )
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun downloadToFile(url: String, dest: java.io.File): Boolean =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext false
                    dest.outputStream().use { out ->
                        resp.body?.byteStream()?.copyTo(out)
                    }
                    true
                }
            } catch (_: Exception) {
                false
            }
        }
}

/** TMDb posters/metadata — needs an API key from Settings (off by default). */
object TmdbClient {

    /**
     * T-121: the key-gated entry point — reads the stored key from
     * [Prefs.tmdbKey]. With no key stored (the default) this is a
     * no-op returning null: the feature is OFF until the user pastes
     * a key in Settings. The UI call site (posters in the VOD detail
     * panel) is a UI addition and waits for a coach decision.
     */
    suspend fun searchMovieWithStoredKey(query: String): TmdbResult? =
        searchMovie(com.zenotv.app.Prefs.tmdbKey, query)

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class TmdbResult(
        val title: String, val posterPath: String?, val year: Int?, val overview: String?
    )

    suspend fun searchMovie(apiKey: String, query: String): TmdbResult? =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext null
            val url = "https://api.themoviedb.org/3/search/movie" +
                "?api_key=$apiKey&language=fr-FR" +
                "&query=${java.net.URLEncoder.encode(query, "UTF-8")}"
            val req = Request.Builder().url(url).build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val first = json.optJSONArray("results")?.optJSONObject(0)
                        ?: return@withContext null
                    TmdbResult(
                        title = first.optString("title"),
                        posterPath = first.optString("poster_path")
                            .takeIf { it.isNotBlank() }
                            ?.let { "https://image.tmdb.org/t/p/w342$it" },
                        year = first.optString("release_date").take(4).toIntOrNull(),
                        overview = first.optString("overview").takeIf { it.isNotBlank() }
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
}
