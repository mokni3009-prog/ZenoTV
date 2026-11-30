package com.zenotv.app.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Zeno TV — data model (BUILD_SPEC §2, rule 12-د).
 *
 * The content comes ONLY from the user's playlists (m3u / m3u8 URL,
 * local m3u file). There is no device-video library, no Xtream, no
 * Stalker, no EPG, no preloaded content.
 *
 * Entities (database version 5 — continues version 4, never reset):
 *  Profile  = one subscription / source (max 20).
 *  Package  = one bouquet (group) of a profile, per kind.
 *  Channel / Movie / Series / Episode = the playable content.
 *  Favorite = a star on a channel, movie or series.
 *  WatchHistory = resume / watch history (legacy rows, kept).
 *
 * Management state (§41) lives IN these tables (hidden / locked /
 * sortOrder / originSortOrder / current package / origin package) —
 * there is no separate ManagementState table: every edit is saved
 * immediately in Room, and a source refresh preserves it.
 *
 * Ids are Strings (UUIDs). On re-import an item is matched by its
 * natural key (profile + URL + title + source group, occurrence
 * among duplicates), so its id — and therefore its management state
 * and its favorites — survive a refresh.
 *
 * LEGACY COMPAT: the UI layer still uses the old `LibraryDao` /
 * `LibraryItemEntity` API (from the Zeno Player base). That API is
 * kept here as a plain-Kotlin projection over the new tables
 * ([LegacyLibraryDao]) so the rest of the app keeps compiling
 * while the UI migrates to the new model. It is deprecated and
 * must not be used by new code.
 */

/** Content kind — the three separate interfaces (channels / films / series). */
enum class ContentKind { VIDEO, CHANNEL, FILM, SERIES, EPISODE }

/** Source type of a profile: the three import methods, nothing else. */
enum class SourceType { M3U_URL, M3U8_URL, M3U_FILE }

/** Kind of a package: which interface its items belong to. */
enum class PackageKind { CHANNEL, MOVIE, SERIES }

/** What a favorite points at (channels / movies / series only). */
enum class FavoriteKind { CHANNEL, MOVIE, SERIES }

// ---------------------------------------------------------------------
// Entities
// ---------------------------------------------------------------------

@Entity(tableName = "profiles")
data class ProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** M3U_URL / M3U8_URL / M3U_FILE. */
    val sourceType: String,
    /** The URL, or the SAF Uri string for a local file. Local only — never leaves the device. */
    val sourceRef: String,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val lastImportAt: Long? = null,
    /** Counts snapshot after the last complete import (rule 12-أ). */
    val packagesCount: Int = 0,
    val channelsCount: Int = 0,
    val filmsCount: Int = 0,
    val seriesCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "packages",
    foreignKeys = [
        ForeignKey(
            entity = ProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("profileId"), Index("profileId", "kind", "sourcePackageId")]
)
data class PackageEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    /** The group name as it appears in the source (group-title). */
    val sourcePackageId: String,
    val name: String,
    /** CHANNEL / MOVIE / SERIES. */
    val kind: String,
    /** True for packages created by the user (only those can be deleted). */
    val userCreated: Boolean = false,
    val hidden: Boolean = false,
    val locked: Boolean = false,
    /** User order (per package for channels, per profile+kind for packages). */
    val sortOrder: Int = 0,
    /** Source order — "Réinitialiser les listes" restores this. */
    val originSortOrder: Int = 0
)

@Entity(
    tableName = "channels",
    foreignKeys = [
        ForeignKey(
            entity = ProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("profileId"), Index("packageId"), Index("profileId", "sourceUrl")]
)
data class ChannelEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    /** Current package (changes when the user moves the channel). No FK:
     *  deleting a user package reassigns its channels first. */
    val packageId: String,
    val sourceUrl: String,
    val name: String,
    val logoUrl: String? = null,
    /** Channel number, for zapping by number (1-based, import order). */
    val channelNumber: Int? = null,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
    val originSortOrder: Int = 0,
    /** The package the channel came from — back here when a user package is deleted. */
    val originPackageId: String,
    val lastPlayedAt: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    /** Per-channel request headers (T3) as one flat JSON object
     *  string (`{"User-Agent":"…"}`) — null when the playlist
     *  declares none. See [M3uParser.encodeHeaders]. */
    val headersJson: String? = null
)

@Entity(
    tableName = "movies",
    foreignKeys = [
        ForeignKey(
            entity = ProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("profileId"), Index("packageId")]
)
data class MovieEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    val packageId: String,
    val sourceUrl: String,
    val title: String,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val rating: Float? = null,
    val year: Int? = null,
    val durationSec: Long? = null,
    val genres: String? = null,
    val director: String? = null,
    /** JSON array of cast names. */
    val castJson: String? = null,
    val synopsis: String? = null,
    val resumePositionSec: Long = 0L,
    val resumePercent: Float = 0f,
    val markedSeen: Boolean = false,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
    val originSortOrder: Int = 0,
    val originPackageId: String,
    val updatedAt: Long = System.currentTimeMillis(),
    /** Per-item request headers (T3) as one flat JSON object
     *  string — null when the playlist declares none. */
    val headersJson: String? = null
)

@Entity(
    tableName = "series",
    foreignKeys = [
        ForeignKey(
            entity = ProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("profileId"), Index("packageId")]
)
data class SeriesEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    val packageId: String,
    /** First episode URL, when the series came from a single entry. */
    val sourceUrl: String? = null,
    val title: String,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val rating: Float? = null,
    val year: Int? = null,
    val durationSec: Long? = null,
    val genres: String? = null,
    val director: String? = null,
    val castJson: String? = null,
    val synopsis: String? = null,
    val resumePositionSec: Long = 0L,
    val resumePercent: Float = 0f,
    val markedSeen: Boolean = false,
    val seasonsCount: Int = 0,
    val hidden: Boolean = false,
    val sortOrder: Int = 0,
    val originSortOrder: Int = 0,
    val originPackageId: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(
            entity = SeriesEntity::class,
            parentColumns = ["id"],
            childColumns = ["seriesId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("seriesId"), Index("seriesId", "seasonNumber", "episodeNumber")]
)
data class EpisodeEntity(
    @PrimaryKey val id: String,
    val seriesId: String,
    val seasonNumber: Int = 1,
    val episodeNumber: Int = 1,
    val title: String,
    val durationSec: Long? = null,
    val sourceUrl: String,
    val thumbUrl: String? = null,
    val resumePositionSec: Long = 0L,
    val resumePercent: Float = 0f,
    val markedSeen: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    /** Per-episode request headers (T3) as one flat JSON object
     *  string — null when the playlist declares none. */
    val headersJson: String? = null
)

@Entity(tableName = "favorites", primaryKeys = ["itemType", "itemId"])
data class FavoriteEntity(
    /** CHANNEL / MOVIE / SERIES. */
    val itemType: String,
    val itemId: String,
    val addedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "watch_history")
data class WatchHistoryEntity(
    @PrimaryKey val itemId: String,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val watchedAt: Long = System.currentTimeMillis()
)

// ---------------------------------------------------------------------
// Legacy projection types (kept for the UI layer — see header)
// ---------------------------------------------------------------------

/** Old flat library row (Zeno Player base). Not a table anymore. */
data class LibraryItemEntity(
    val id: String,
    val title: String,
    val kind: String,
    val uri: String,
    val category: String?,
    val posterUrl: String?,
    val posterPath: String?,
    val durationMs: Long,
    val year: Int?,
    val synopsis: String?,
    val sourceId: String?,
    val seriesId: String?,
    val season: Int?,
    val episode: Int?,
    val resumePositionMs: Long = 0L,
    val watched: Boolean = false,
    val favorite: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    /** Per-item request headers (T3) — decoded from the stored
     *  headersJson by the toLegacy projections. */
    val headers: Map<String, String> = emptyMap()
)

/** Old source row (Zeno Player base). A projection of [ProfileEntity]. */
data class PlaylistSourceEntity(
    val id: String,
    val name: String,
    val kind: String, // M3U_URL, M3U_FILE, M3U8_URL
    val url: String,
    val enabled: Boolean = true,
    val channelCount: Int = 0,
    val filmCount: Int = 0,
    val seriesCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

// ---------------------------------------------------------------------
// DAOs — new model
// ---------------------------------------------------------------------

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    suspend fun all(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE enabled = 1 ORDER BY createdAt ASC")
    suspend fun enabled(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): ProfileEntity?

    @Query("SELECT COUNT(*) FROM profiles")
    suspend fun count(): Int

    /**
     * Profiles that never completed an import (R-00B orphan
     * candidates): the import sets lastImportAt only at the end
     * of a successful load, so a profile stuck at NULL either
     * died mid-import or failed before saving anything.
     */
    @Query("SELECT * FROM profiles WHERE lastImportAt IS NULL ORDER BY createdAt ASC")
    suspend fun withNoImport(): List<ProfileEntity>

    /**
     * Safe upsert (v1.0.5 — R-00A). This MUST never be REPLACE:
     * `INSERT OR REPLACE` deletes the conflicting profile row
     * first, and that delete fires `ON DELETE CASCADE` on
     * packages / channels / movies / series (and episodes via
     * their series) — it silently wiped the whole just-verified
     * list every time [LegacyLibraryDao.upsertSource] ran after
     * a successful edit / re-import, on rename, and on the
     * enable/disable toggle, while the profile snapshot kept
     * claiming the loaded counts. INSERT-or-IGNORE + UPDATE
     * writes the same final row with no delete and no cascade.
     * Same signature and same callers as before.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(profile: ProfileEntity): Long

    @Update
    suspend fun update(profile: ProfileEntity)

    @Transaction
    suspend fun upsert(profile: ProfileEntity) {
        if (insert(profile) == -1L) update(profile)
    }

    @Query("UPDATE profiles SET name = :name, updatedAt = :now WHERE id = :id")
    suspend fun rename(id: String, name: String, now: Long = System.currentTimeMillis())

    @Query("UPDATE profiles SET enabled = :enabled, updatedAt = :now WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean, now: Long = System.currentTimeMillis())

    @Query(
        "UPDATE profiles SET packagesCount = :packages, channelsCount = :channels, " +
            "filmsCount = :films, seriesCount = :series, lastImportAt = :now, " +
            "updatedAt = :now WHERE id = :id"
    )
    suspend fun setCounts(
        id: String, packages: Int, channels: Int, films: Int, series: Int,
        now: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM profiles WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface CatalogDao {
    // -- packages --
    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today. NEVER add a ForeignKey
    // pointing here without converting this to INSERT OR IGNORE +
    // @Update first (see R-00A on ProfileDao.upsert / upsertSeries
    // — REPLACE deletes the row first and the delete fires
    // ON DELETE CASCADE).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPackage(pkg: PackageEntity)

    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today — see [upsertPackage].
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPackages(pkgs: List<PackageEntity>)

    @Update
    suspend fun updatePackage(pkg: PackageEntity)

    @Query("SELECT * FROM packages WHERE id = :id LIMIT 1")
    suspend fun packageById(id: String): PackageEntity?

    @Query(
        "SELECT * FROM packages WHERE profileId = :profileId AND kind = :kind " +
            "AND sourcePackageId = :sourcePackageId LIMIT 1"
    )
    suspend fun packageByNaturalKey(
        profileId: String, kind: String, sourcePackageId: String
    ): PackageEntity?

    @Query("SELECT * FROM packages WHERE profileId = :profileId ORDER BY sortOrder ASC")
    suspend fun packagesByProfile(profileId: String): List<PackageEntity>

    @Query(
        "SELECT * FROM packages WHERE profileId = :profileId AND kind = :kind " +
            "ORDER BY hidden ASC, sortOrder ASC"
    )
    suspend fun packagesByProfileAndKind(profileId: String, kind: String): List<PackageEntity>

    /** Merged packages of every enabled profile: visible first, hidden last.
     *  T2 (Worker E): a provider package with no items never shows —
     *  an empty bouquet is a provider-side hole, not a list. User
     *  packages (`userCreated = 1`, e.g. "+ Nouvelle liste" kept
     *  empty on purpose) always show. */
    @Query(
        "SELECT p.* FROM packages p JOIN profiles pr ON pr.id = p.profileId " +
            "WHERE pr.enabled = 1 AND p.kind = :kind " +
            "AND (p.userCreated = 1 OR " +
            "(:kind = 'CHANNEL' AND EXISTS (SELECT 1 FROM channels c WHERE c.packageId = p.id)) OR " +
            "(:kind = 'MOVIE' AND EXISTS (SELECT 1 FROM movies m WHERE m.packageId = p.id)) OR " +
            "(:kind = 'SERIES' AND EXISTS (SELECT 1 FROM series s WHERE s.packageId = p.id))) " +
            "ORDER BY p.hidden ASC, pr.createdAt ASC, p.sortOrder ASC"
    )
    suspend fun mergedPackages(kind: String): List<PackageEntity>

    @Query("SELECT COUNT(*) FROM packages WHERE profileId = :profileId")
    suspend fun countPackagesByProfile(profileId: String): Int

    /** Provider packages only (user packages are excluded from import counts). */
    @Query("SELECT COUNT(*) FROM packages WHERE profileId = :profileId AND userCreated = 0")
    suspend fun countProviderPackagesByProfile(profileId: String): Int

    @Query("SELECT COUNT(*) FROM packages WHERE profileId = :profileId AND kind = :kind")
    suspend fun countPackagesByProfileAndKind(profileId: String, kind: String): Int

    @Query(
        "SELECT COALESCE(MAX(sortOrder), -1) FROM packages " +
            "WHERE profileId = :profileId AND kind = :kind"
    )
    suspend fun maxPackageSortOrder(profileId: String, kind: String): Int

    @Query("DELETE FROM packages WHERE id = :id")
    suspend fun deletePackage(id: String)

    @Query("DELETE FROM packages WHERE profileId = :profileId")
    suspend fun deletePackagesByProfile(profileId: String)

    // T1 (Worker E): NEVER pass a ~150k keep-list to a NOT IN
    // query — SQLite allows at most 999 variables (API 28) /
    // 32766. The import path uses chunked *ByIds deletes instead.
    // The public *NotIn methods below guard the size (<= 500);
    // the *NotInRaw queries are the unguarded statements and
    // must only be called through the guard.
    @Query(
        "DELETE FROM packages WHERE profileId = :profileId AND kind = :kind " +
            "AND userCreated = 0 AND id NOT IN (:keepIds)"
    )
    suspend fun deletePackagesNotInRaw(profileId: String, kind: String, keepIds: List<String>)

    suspend fun deletePackagesNotIn(profileId: String, kind: String, keepIds: List<String>) {
        require(keepIds.size <= 500) { "NotIn keep-list too large: ${keepIds.size}" }
        deletePackagesNotInRaw(profileId, kind, keepIds)
    }

    // Chunked deletes by EXPLICIT ids (v1.0.3): the importer deletes
    // exactly the stale ids it computed (kept ∪ stale == all rows),
    // ≤500 ids per statement. NEVER pass a ~150 000-id keep list to
    // a NOT IN query — SQLite allows at most 999 variables (API 28)
    // / 32766, and 2026-11-30 proved it fails with
    // "too many SQL variables" ("Échec du chargement : too many SQL
    // variables … DELETE FROM channels WHERE profileId = ? AND id
    // NOT IN …"). The *NotIn methods above are kept for callers
    // with small lists only; the import path must not use them.
    @Query("DELETE FROM packages WHERE id IN (:ids)")
    suspend fun deletePackagesByIds(ids: List<String>)

    // -- channels --
    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today. NEVER add a ForeignKey
    // pointing here without converting this to INSERT OR IGNORE +
    // @Update first (see R-00A on ProfileDao.upsert / upsertSeries
    // — REPLACE deletes the row first and the delete fires
    // ON DELETE CASCADE).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChannel(channel: ChannelEntity)

    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today — see [upsertChannel].
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChannels(channels: List<ChannelEntity>)

    @Update
    suspend fun updateChannel(channel: ChannelEntity)

    @Query("SELECT * FROM channels WHERE id = :id LIMIT 1")
    suspend fun channelById(id: String): ChannelEntity?

    @Query("SELECT * FROM channels WHERE id IN (:ids)")
    suspend fun channelsByIds(ids: List<String>): List<ChannelEntity>

    @Query("SELECT * FROM channels WHERE profileId = :profileId ORDER BY sortOrder ASC")
    suspend fun channelsByProfile(profileId: String): List<ChannelEntity>

    @Query(
        "SELECT * FROM channels WHERE packageId = :packageId " +
            "ORDER BY hidden ASC, sortOrder ASC"
    )
    suspend fun channelsByPackage(packageId: String): List<ChannelEntity>

    @Query(
        "SELECT * FROM channels WHERE packageId = :packageId AND hidden = 0 " +
            "ORDER BY sortOrder ASC"
    )
    suspend fun visibleChannelsByPackage(packageId: String): List<ChannelEntity>

    @Query("SELECT * FROM channels WHERE name LIKE '%' || :q || '%' ORDER BY name ASC")
    suspend fun searchChannels(q: String): List<ChannelEntity>

    // -- paged reads (v1.0.5): the UI must never load a whole
    // profile into memory — one page at a time, same tables and
    // columns as the unpaged queries above.
    @Query("SELECT * FROM channels WHERE packageId = :packageId ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun channelsByPackagePaged(packageId: String, limit: Int, offset: Int): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels WHERE packageId = :packageId")
    suspend fun countChannelsByPackage(packageId: String): Int

    @Query("SELECT * FROM channels WHERE name LIKE '%' || :q || '%' ORDER BY name ASC LIMIT :limit OFFSET :offset")
    suspend fun searchChannelsPaged(q: String, limit: Int, offset: Int): List<ChannelEntity>

    @Query("SELECT * FROM channels WHERE profileId IN (:profileIds) ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun channelsByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<ChannelEntity>

    // Streaming import (v1.0.5): match ONE batch of incoming
    // entries against the stored rows by natural key (URL) —
    // never load the whole profile into matching queues. The
    // caller chunks [urls] to ≤500 (SQLite's variable limit).
    @Query("SELECT * FROM channels WHERE profileId = :profileId AND sourceUrl IN (:urls)")
    suspend fun channelsByProfileAndUrls(profileId: String, urls: List<String>): List<ChannelEntity>

    // Stale sweep (v1.0.5): id-only pages — no entity is ever
    // materialised for rows that are only being checked for
    // deletion. The caller collects the stale ids, then deletes
    // them chunked via [deleteChannelsByIds].
    @Query("SELECT id FROM channels WHERE profileId = :profileId ORDER BY id ASC LIMIT :limit OFFSET :offset")
    suspend fun channelIdsByProfilePaged(profileId: String, limit: Int, offset: Int): List<String>

    // Keyset pages for the stale sweep (v1.0.6): OFFSET pages
    // re-scan from the start on every page (O(n²) — ~19 s on a
    // 150 000-row library in simulation); resuming after the last
    // id seen keeps the sweep linear.
    @Query("SELECT id FROM channels WHERE profileId = :profileId AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun channelIdsByProfileAfter(profileId: String, limit: Int, afterId: String): List<String>

    /** Highest stored channel sortOrder in a package (-1 when empty). */
    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM channels WHERE packageId = :packageId")
    suspend fun maxChannelSortOrder(packageId: String): Int

    @Query("SELECT COUNT(*) FROM channels WHERE profileId = :profileId")
    suspend fun countChannelsByProfile(profileId: String): Int

    @Query("DELETE FROM channels WHERE profileId = :profileId")
    suspend fun deleteChannelsByProfile(profileId: String)

    @Query("DELETE FROM channels WHERE profileId = :profileId AND id NOT IN (:keepIds)")
    suspend fun deleteChannelsNotInRaw(profileId: String, keepIds: List<String>)

    /** T1 guard: keep-list capped at 500 (see [deletePackagesNotIn]). */
    suspend fun deleteChannelsNotIn(profileId: String, keepIds: List<String>) {
        require(keepIds.size <= 500) { "NotIn keep-list too large: ${keepIds.size}" }
        deleteChannelsNotInRaw(profileId, keepIds)
    }

    @Query("DELETE FROM channels WHERE id IN (:ids)")
    suspend fun deleteChannelsByIds(ids: List<String>)

    // Channels carry no resume columns (BUILD_SPEC §2: a channel
    // has only lastPlayedAt — resume lives on movies / series /
    // episodes). The old query referenced resumePositionSec /
    // resumePercent on channels and broke KSP (no such column).
    @Query(
        "UPDATE channels SET lastPlayedAt = :now, updatedAt = :now WHERE id = :id"
    )
    suspend fun markChannelPlayed(id: String, now: Long = System.currentTimeMillis())

    // -- movies --
    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today. NEVER add a ForeignKey
    // pointing here without converting this to INSERT OR IGNORE +
    // @Update first (see R-00A on ProfileDao.upsert / upsertSeries
    // — REPLACE deletes the row first and the delete fires
    // ON DELETE CASCADE).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMovie(movie: MovieEntity)

    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today — see [upsertMovie].
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMovies(movies: List<MovieEntity>)

    @Update
    suspend fun updateMovie(movie: MovieEntity)

    @Query("SELECT * FROM movies WHERE id = :id LIMIT 1")
    suspend fun movieById(id: String): MovieEntity?

    @Query("SELECT * FROM movies WHERE id IN (:ids)")
    suspend fun moviesByIds(ids: List<String>): List<MovieEntity>

    @Query("SELECT * FROM movies WHERE profileId = :profileId ORDER BY sortOrder ASC")
    suspend fun moviesByProfile(profileId: String): List<MovieEntity>

    @Query(
        "SELECT * FROM movies WHERE packageId = :packageId " +
            "ORDER BY hidden ASC, sortOrder ASC"
    )
    suspend fun moviesByPackage(packageId: String): List<MovieEntity>

    @Query(
        "SELECT * FROM movies WHERE title LIKE '%' || :q || '%' " +
            "OR synopsis LIKE '%' || :q || '%' ORDER BY title ASC"
    )
    suspend fun searchMovies(q: String): List<MovieEntity>

    // -- paged reads (v1.0.5, see channels above) --
    @Query("SELECT * FROM movies WHERE packageId = :packageId ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun moviesByPackagePaged(packageId: String, limit: Int, offset: Int): List<MovieEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE packageId = :packageId")
    suspend fun countMoviesByPackage(packageId: String): Int

    @Query("SELECT * FROM movies WHERE profileId IN (:profileIds) ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun moviesByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<MovieEntity>

    // Streaming import (v1.0.5): batched natural-key match, see [channelsByProfileAndUrls].
    @Query("SELECT * FROM movies WHERE profileId = :profileId AND sourceUrl IN (:urls)")
    suspend fun moviesByProfileAndUrls(profileId: String, urls: List<String>): List<MovieEntity>

    // Stale sweep (v1.0.5): id-only pages, see [channelIdsByProfilePaged].
    @Query("SELECT id FROM movies WHERE profileId = :profileId ORDER BY id ASC LIMIT :limit OFFSET :offset")
    suspend fun movieIdsByProfilePaged(profileId: String, limit: Int, offset: Int): List<String>

    // Keyset pages for the stale sweep (v1.0.6), see [channelIdsByProfileAfter].
    @Query("SELECT id FROM movies WHERE profileId = :profileId AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun movieIdsByProfileAfter(profileId: String, limit: Int, afterId: String): List<String>

    /** Highest stored movie sortOrder in a package (-1 when empty). */
    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM movies WHERE packageId = :packageId")
    suspend fun maxMovieSortOrder(packageId: String): Int

    @Query("SELECT COUNT(*) FROM movies WHERE profileId = :profileId")
    suspend fun countMoviesByProfile(profileId: String): Int

    @Query("DELETE FROM movies WHERE profileId = :profileId")
    suspend fun deleteMoviesByProfile(profileId: String)

    @Query("DELETE FROM movies WHERE profileId = :profileId AND id NOT IN (:keepIds)")
    suspend fun deleteMoviesNotInRaw(profileId: String, keepIds: List<String>)

    /** T1 guard: keep-list capped at 500 (see [deletePackagesNotIn]). */
    suspend fun deleteMoviesNotIn(profileId: String, keepIds: List<String>) {
        require(keepIds.size <= 500) { "NotIn keep-list too large: ${keepIds.size}" }
        deleteMoviesNotInRaw(profileId, keepIds)
    }

    @Query("DELETE FROM movies WHERE id IN (:ids)")
    suspend fun deleteMoviesByIds(ids: List<String>)

    @Query(
        "UPDATE movies SET resumePositionSec = :posSec, resumePercent = :percent, " +
            "markedSeen = :seen, updatedAt = :now WHERE id = :id"
    )
    suspend fun setMovieResume(
        id: String, posSec: Long, percent: Float, seen: Boolean,
        now: Long = System.currentTimeMillis()
    )

    // -- series --
    /**
     * Safe upserts (v1.0.5 — same R-00A mechanism as profiles):
     * a series row is the FK parent of its episodes
     * (`ON DELETE CASCADE`), so `INSERT OR REPLACE` on an
     * existing series id first deletes the row and with it every
     * stored episode — the streaming import upserts series rows
     * in pass 2a and only matches episodes in pass 2b, so a
     * REPLACE here would make every re-imported episode look
     * brand-new (new ids, lost resume/history). INSERT-or-IGNORE
     * + UPDATE writes the same final rows with no delete.
     * Same signatures and same callers as before.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSeries(series: SeriesEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSeriesList(series: List<SeriesEntity>): List<Long>

    @Transaction
    suspend fun upsertSeries(series: SeriesEntity) {
        if (insertSeries(series) == -1L) updateSeries(series)
    }

    @Transaction
    suspend fun upsertSeriesList(series: List<SeriesEntity>) {
        if (series.isEmpty()) return
        val results = insertSeriesList(series)
        for (i in series.indices) {
            if (results.getOrNull(i) == -1L) updateSeries(series[i])
        }
    }

    @Update
    suspend fun updateSeries(series: SeriesEntity)

    @Query("SELECT * FROM series WHERE id = :id LIMIT 1")
    suspend fun seriesById(id: String): SeriesEntity?

    @Query("SELECT * FROM series WHERE id IN (:ids)")
    suspend fun seriesByIds(ids: List<String>): List<SeriesEntity>

    @Query("SELECT * FROM series WHERE profileId = :profileId ORDER BY sortOrder ASC")
    suspend fun seriesByProfile(profileId: String): List<SeriesEntity>

    @Query(
        "SELECT * FROM series WHERE packageId = :packageId " +
            "ORDER BY hidden ASC, sortOrder ASC"
    )
    suspend fun seriesByPackage(packageId: String): List<SeriesEntity>

    @Query(
        "SELECT * FROM series WHERE title LIKE '%' || :q || '%' " +
            "OR synopsis LIKE '%' || :q || '%' ORDER BY title ASC"
    )
    suspend fun searchSeries(q: String): List<SeriesEntity>

    // -- paged reads (v1.0.5, see channels above) --
    @Query("SELECT * FROM series WHERE packageId = :packageId ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun seriesByPackagePaged(packageId: String, limit: Int, offset: Int): List<SeriesEntity>

    @Query("SELECT COUNT(*) FROM series WHERE packageId = :packageId")
    suspend fun countSeriesByPackage(packageId: String): Int

    @Query("SELECT * FROM series WHERE profileId IN (:profileIds) ORDER BY sortOrder ASC LIMIT :limit OFFSET :offset")
    suspend fun seriesByProfilesPaged(profileIds: List<String>, limit: Int, offset: Int): List<SeriesEntity>

    // Streaming import (v1.0.5): batched natural-key match by title
    // (series are matched by title, as before), see [channelsByProfileAndUrls].
    @Query("SELECT * FROM series WHERE profileId = :profileId AND title IN (:titles)")
    suspend fun seriesByProfileAndTitles(profileId: String, titles: List<String>): List<SeriesEntity>

    // Stale sweep (v1.0.5): id-only pages, see [channelIdsByProfilePaged].
    @Query("SELECT id FROM series WHERE profileId = :profileId ORDER BY id ASC LIMIT :limit OFFSET :offset")
    suspend fun seriesIdsByProfilePaged(profileId: String, limit: Int, offset: Int): List<String>

    // Keyset pages for the stale sweep (v1.0.6), see [channelIdsByProfileAfter].
    @Query("SELECT id FROM series WHERE profileId = :profileId AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun seriesIdsByProfileAfter(profileId: String, limit: Int, afterId: String): List<String>

    /** Highest stored series sortOrder in a package (-1 when empty). */
    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM series WHERE packageId = :packageId")
    suspend fun maxSeriesSortOrder(packageId: String): Int

    @Query("SELECT COUNT(*) FROM series WHERE profileId = :profileId")
    suspend fun countSeriesByProfile(profileId: String): Int

    @Query("DELETE FROM series WHERE profileId = :profileId")
    suspend fun deleteSeriesByProfile(profileId: String)

    @Query("DELETE FROM series WHERE profileId = :profileId AND id NOT IN (:keepIds)")
    suspend fun deleteSeriesNotInRaw(profileId: String, keepIds: List<String>)

    /** T1 guard: keep-list capped at 500 (see [deletePackagesNotIn]). */
    suspend fun deleteSeriesNotIn(profileId: String, keepIds: List<String>) {
        require(keepIds.size <= 500) { "NotIn keep-list too large: ${keepIds.size}" }
        deleteSeriesNotInRaw(profileId, keepIds)
    }

    @Query("DELETE FROM series WHERE id IN (:ids)")
    suspend fun deleteSeriesByIds(ids: List<String>)

    @Query(
        "UPDATE series SET resumePositionSec = :posSec, resumePercent = :percent, " +
            "markedSeen = :seen, updatedAt = :now WHERE id = :id"
    )
    suspend fun setSeriesResume(
        id: String, posSec: Long, percent: Float, seen: Boolean,
        now: Long = System.currentTimeMillis()
    )

    // -- episodes --
    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today. NEVER add a ForeignKey
    // pointing here without converting this to INSERT OR IGNORE +
    // @Update first (see R-00A on ProfileDao.upsert / upsertSeries
    // — REPLACE deletes the row first and the delete fires
    // ON DELETE CASCADE).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpisode(episode: EpisodeEntity)

    // WARNING (T12 — Worker E): REPLACE is safe ONLY because this
    // table has no FK children today — see [upsertEpisode].
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpisodes(episodes: List<EpisodeEntity>)

    @Update
    suspend fun updateEpisode(episode: EpisodeEntity)

    @Query("SELECT * FROM episodes WHERE id = :id LIMIT 1")
    suspend fun episodeById(id: String): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE id IN (:ids)")
    suspend fun episodesByIds(ids: List<String>): List<EpisodeEntity>

    @Query(
        "SELECT * FROM episodes WHERE seriesId = :seriesId " +
            "ORDER BY seasonNumber ASC, episodeNumber ASC"
    )
    suspend fun episodesBySeries(seriesId: String): List<EpisodeEntity>

    /**
     * All episodes of many series in ONE query (chunked by the
     * caller to ≤500 ids — SQLite's variable limit). The import
     * used to call [episodesBySeries] once per series (N+1 queries
     * inside one transaction; thousands of round-trips on a big
     * list, v1.0.4).
     */
    @Query(
        "SELECT * FROM episodes WHERE seriesId IN (:seriesIds) " +
            "ORDER BY seriesId ASC, seasonNumber ASC, episodeNumber ASC"
    )
    suspend fun episodesBySeriesIds(seriesIds: List<String>): List<EpisodeEntity>

    @Query(
        "SELECT * FROM episodes WHERE title LIKE '%' || :q || '%' ORDER BY title ASC"
    )
    suspend fun searchEpisodes(q: String): List<EpisodeEntity>

    // -- paged reads (v1.0.5, see channels above) --
    @Query("SELECT * FROM episodes WHERE seriesId = :seriesId ORDER BY seasonNumber ASC, episodeNumber ASC LIMIT :limit OFFSET :offset")
    suspend fun episodesBySeriesPaged(seriesId: String, limit: Int, offset: Int): List<EpisodeEntity>

    @Query("SELECT COUNT(*) FROM episodes WHERE seriesId = :seriesId")
    suspend fun countEpisodesBySeries(seriesId: String): Int

    // Stale sweep (v1.0.5): id-only pages over the episodes of one
    // profile (episodes carry no profileId — the join is on their
    // series). Runs BEFORE stale series rows are deleted.
    @Query(
        "SELECT e.id FROM episodes e JOIN series s ON s.id = e.seriesId " +
            "WHERE s.profileId = :profileId ORDER BY e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun episodeIdsByProfilePaged(profileId: String, limit: Int, offset: Int): List<String>

    // Keyset pages for the stale sweep (v1.0.6), see [channelIdsByProfileAfter].
    @Query(
        "SELECT e.id FROM episodes e JOIN series s ON s.id = e.seriesId " +
            "WHERE s.profileId = :profileId AND e.id > :afterId ORDER BY e.id ASC LIMIT :limit"
    )
    suspend fun episodeIdsByProfileAfter(profileId: String, limit: Int, afterId: String): List<String>

    @Query("DELETE FROM episodes WHERE seriesId IN (SELECT id FROM series WHERE profileId = :profileId)")
    suspend fun deleteEpisodesByProfile(profileId: String)

    @Query("DELETE FROM episodes WHERE id = :id")
    suspend fun deleteEpisode(id: String)

    @Query("DELETE FROM episodes WHERE seriesId = :seriesId")
    suspend fun deleteEpisodesBySeries(seriesId: String)

    @Query("DELETE FROM episodes WHERE seriesId = :seriesId AND id NOT IN (:keepIds)")
    suspend fun deleteEpisodesNotInRaw(seriesId: String, keepIds: List<String>)

    /** T1 guard: keep-list capped at 500 (see [deletePackagesNotIn]). */
    suspend fun deleteEpisodesNotIn(seriesId: String, keepIds: List<String>) {
        require(keepIds.size <= 500) { "NotIn keep-list too large: ${keepIds.size}" }
        deleteEpisodesNotInRaw(seriesId, keepIds)
    }

    @Query("DELETE FROM episodes WHERE id IN (:ids)")
    suspend fun deleteEpisodesByIds(ids: List<String>)

    @Query(
        "UPDATE episodes SET resumePositionSec = :posSec, resumePercent = :percent, " +
            "markedSeen = :seen, updatedAt = :now WHERE id = :id"
    )
    suspend fun setEpisodeResume(
        id: String, posSec: Long, percent: Float, seen: Boolean,
        now: Long = System.currentTimeMillis()
    )

    // -- management reset (§41 "Réinitialiser les listes") --
    @Query(
        "UPDATE packages SET hidden = 0, locked = 0, sortOrder = originSortOrder " +
            "WHERE profileId = :profileId"
    )
    suspend fun resetPackagesManagement(profileId: String)

    // packageId returns to the origin package ONLY when that package
    // still exists (v1.0.4): a legacy/corrupt row whose origin
    // package is gone used to be assigned a dangling packageId and
    // vanish from every screen — it now stays where it is.
    @Query(
        "UPDATE channels SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END WHERE profileId = :profileId"
    )
    suspend fun resetChannelsManagement(profileId: String)

    @Query(
        "UPDATE movies SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END WHERE profileId = :profileId"
    )
    suspend fun resetMoviesManagement(profileId: String)

    @Query(
        "UPDATE series SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END WHERE profileId = :profileId"
    )
    suspend fun resetSeriesManagement(profileId: String)

    @Query("UPDATE packages SET hidden = 0, locked = 0, sortOrder = originSortOrder")
    suspend fun resetAllPackagesManagement()

    @Query(
        "UPDATE channels SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END"
    )
    suspend fun resetAllChannelsManagement()

    @Query(
        "UPDATE movies SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END"
    )
    suspend fun resetAllMoviesManagement()

    @Query(
        "UPDATE series SET hidden = 0, sortOrder = originSortOrder, " +
            "packageId = CASE WHEN EXISTS (SELECT 1 FROM packages WHERE id = originPackageId) " +
            "THEN originPackageId ELSE packageId END"
    )
    suspend fun resetAllSeriesManagement()
}

@Dao
interface FavoriteDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(favorite: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE itemType = :itemType AND itemId = :itemId")
    suspend fun delete(itemType: String, itemId: String)

    @Query("DELETE FROM favorites WHERE itemId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query(
        "SELECT COUNT(*) FROM favorites WHERE itemType = :itemType AND itemId = :itemId"
    )
    suspend fun count(itemType: String, itemId: String): Int

    @Query("SELECT * FROM favorites WHERE itemType = :itemType ORDER BY addedAt DESC")
    suspend fun byType(itemType: String): List<FavoriteEntity>

    @Query("SELECT * FROM favorites ORDER BY addedAt DESC")
    suspend fun all(): List<FavoriteEntity>

    @Query(
        "DELETE FROM favorites WHERE itemId IN (SELECT id FROM channels WHERE profileId = :profileId) " +
            "OR itemId IN (SELECT id FROM movies WHERE profileId = :profileId) " +
            "OR itemId IN (SELECT id FROM series WHERE profileId = :profileId)"
    )
    suspend fun deleteForProfile(profileId: String)
}

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: WatchHistoryEntity)

    @Query("SELECT * FROM watch_history ORDER BY watchedAt DESC LIMIT 50")
    suspend fun history(): List<WatchHistoryEntity>

    /**
     * Delete the history rows of one profile's items (channels /
     * films / series). Profile deletion used to leave them orphaned
     * — rows pointing at deleted ids, still shown in history (v1.0.4).
     */
    @Query(
        "DELETE FROM watch_history WHERE itemId IN (SELECT id FROM channels WHERE profileId = :profileId) " +
            "OR itemId IN (SELECT id FROM movies WHERE profileId = :profileId) " +
            "OR itemId IN (SELECT id FROM series WHERE profileId = :profileId)"
    )
    suspend fun deleteForProfile(profileId: String)

    /**
     * T6 (Worker E): delete history rows of the given item ids —
     * the import's orphan purge for watch_history, next to the
     * favorites purge. Called chunked (<= 500 ids) from the same
     * transaction, only after a fully successful load.
     */
    @Query("DELETE FROM watch_history WHERE itemId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM watch_history")
    suspend fun clear()
}

// ---------------------------------------------------------------------
// Legacy facade — plain Kotlin projection over the new DAOs.
// Deprecated: new code uses ProfileDao / CatalogDao / FavoriteDao.
// ---------------------------------------------------------------------

/** Old DAO API (Zeno Player base). Kept so the UI layer compiles. */
interface LibraryDao {
    suspend fun all(): List<LibraryItemEntity>
    suspend fun byKind(kind: String): List<LibraryItemEntity>
    suspend fun favorites(): List<LibraryItemEntity>
    suspend fun search(q: String): List<LibraryItemEntity>
    suspend fun byId(id: String): LibraryItemEntity?
    suspend fun upsert(item: LibraryItemEntity)
    suspend fun upsertAll(items: List<LibraryItemEntity>)
    suspend fun update(item: LibraryItemEntity)
    suspend fun setResume(id: String, pos: Long, watched: Boolean)
    suspend fun setFavorite(id: String, fav: Boolean)
    suspend fun deleteBySource(sourceId: String)
    suspend fun countBySourceAndKind(sourceId: String, kind: String): Int
    suspend fun countBySource(sourceId: String): Int
    suspend fun setSourceCounts(id: String, ch: Int, f: Int, s: Int)
    suspend fun sources(): List<PlaylistSourceEntity>
    suspend fun upsertSource(source: PlaylistSourceEntity)
    suspend fun deleteSource(id: String)
    suspend fun upsertHistory(entry: WatchHistoryEntity)
    suspend fun history(): List<WatchHistoryEntity>
    suspend fun clearHistory()
}

@Deprecated("Legacy projection over the new model — use ProfileDao/CatalogDao/FavoriteDao.")
class LegacyLibraryDao(
    private val profiles: ProfileDao,
    private val catalog: CatalogDao,
    private val favorites: FavoriteDao,
    private val historyDao: HistoryDao
) : LibraryDao {

    private suspend fun packageNames(): Map<String, String> {
        // Packages of every profile (names are only used as display categories).
        val out = mutableMapOf<String, String>()
        for (p in profiles.all()) {
            for (pkg in catalog.packagesByProfile(p.id)) out[pkg.id] = pkg.name
        }
        return out
    }

    private suspend fun favoriteIds(): Set<String> =
        favorites.all().map { it.itemId }.toSet()

    private fun toLegacy(
        c: ChannelEntity, pkgName: String?, fav: Boolean
    ) = LibraryItemEntity(
        id = c.id, title = c.name, kind = ContentKind.CHANNEL.name, uri = c.sourceUrl,
        category = pkgName, posterUrl = c.logoUrl, posterPath = null, durationMs = 0L,
        year = null, synopsis = null, sourceId = c.profileId, seriesId = null,
        season = null, episode = null, resumePositionMs = 0L, watched = false,
        favorite = fav, updatedAt = c.updatedAt,
        headers = M3uParser.decodeHeaders(c.headersJson)
    )

    private fun toLegacy(
        m: MovieEntity, pkgName: String?, fav: Boolean
    ) = LibraryItemEntity(
        id = m.id, title = m.title, kind = ContentKind.FILM.name, uri = m.sourceUrl,
        category = pkgName, posterUrl = m.posterUrl, posterPath = null,
        durationMs = (m.durationSec ?: 0L) * 1000L, year = m.year,
        synopsis = m.synopsis, sourceId = m.profileId, seriesId = null,
        season = null, episode = null,
        resumePositionMs = m.resumePositionSec * 1000L, watched = m.markedSeen,
        favorite = fav, updatedAt = m.updatedAt,
        headers = M3uParser.decodeHeaders(m.headersJson)
    )

    private fun toLegacy(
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

    private fun toLegacy(
        e: EpisodeEntity, pkgName: String?, seriesTitle: String?, profileId: String?
    ) = LibraryItemEntity(
        id = e.id, title = e.title, kind = ContentKind.EPISODE.name, uri = e.sourceUrl,
        category = pkgName, posterUrl = e.thumbUrl, posterPath = null,
        durationMs = (e.durationSec ?: 0L) * 1000L, year = null, synopsis = null,
        sourceId = profileId, seriesId = seriesTitle,
        season = e.seasonNumber, episode = e.episodeNumber,
        resumePositionMs = e.resumePositionSec * 1000L, watched = e.markedSeen,
        favorite = false, updatedAt = e.updatedAt,
        headers = M3uParser.decodeHeaders(e.headersJson)
    )

    override suspend fun all(): List<LibraryItemEntity> {
        val pkgs = packageNames()
        val fav = favoriteIds()
        val out = mutableListOf<LibraryItemEntity>()
        for (p in profiles.all()) {
            for (c in catalog.channelsByProfile(p.id)) {
                out += toLegacy(c, pkgs[c.packageId], c.id in fav)
            }
            for (m in catalog.moviesByProfile(p.id)) {
                out += toLegacy(m, pkgs[m.packageId], m.id in fav)
            }
            for (s in catalog.seriesByProfile(p.id)) {
                out += toLegacy(s, pkgs[s.packageId], s.id in fav)
                for (e in catalog.episodesBySeries(s.id)) {
                    out += toLegacy(e, pkgs[s.packageId], s.title, s.profileId)
                }
            }
        }
        return out.sortedByDescending { it.updatedAt }
    }

    override suspend fun byKind(kind: String): List<LibraryItemEntity> {
        val pkgs = packageNames()
        val fav = favoriteIds()
        return when (kind) {
            ContentKind.CHANNEL.name -> {
                val out = mutableListOf<LibraryItemEntity>()
                for (p in profiles.all()) {
                    for (c in catalog.channelsByProfile(p.id)) {
                        out += toLegacy(c, pkgs[c.packageId], c.id in fav)
                    }
                }
                out.sortedBy { it.title }
            }
            ContentKind.FILM.name -> {
                val out = mutableListOf<LibraryItemEntity>()
                for (p in profiles.all()) {
                    for (m in catalog.moviesByProfile(p.id)) {
                        out += toLegacy(m, pkgs[m.packageId], m.id in fav)
                    }
                }
                out.sortedBy { it.title }
            }
            ContentKind.SERIES.name -> {
                val out = mutableListOf<LibraryItemEntity>()
                for (p in profiles.all()) {
                    for (s in catalog.seriesByProfile(p.id)) {
                        out += toLegacy(s, pkgs[s.packageId], s.id in fav)
                    }
                }
                out.sortedBy { it.title }
            }
            ContentKind.EPISODE.name -> {
                val out = mutableListOf<LibraryItemEntity>()
                for (p in profiles.all()) {
                    for (s in catalog.seriesByProfile(p.id)) {
                        for (e in catalog.episodesBySeries(s.id)) {
                            out += toLegacy(e, pkgs[s.packageId], s.title, s.profileId)
                        }
                    }
                }
                out.sortedBy { it.title }
            }
            else -> emptyList() // VIDEO: no device-video library in Zeno TV.
        }
    }

    override suspend fun favorites(): List<LibraryItemEntity> {
        val pkgs = packageNames()
        val out = mutableListOf<LibraryItemEntity>()
        for (f in favorites.all()) {
            when (f.itemType) {
                FavoriteKind.CHANNEL.name -> catalog.channelById(f.itemId)?.let {
                    out += toLegacy(it, pkgs[it.packageId], true)
                }
                FavoriteKind.MOVIE.name -> catalog.movieById(f.itemId)?.let {
                    out += toLegacy(it, pkgs[it.packageId], true)
                }
                FavoriteKind.SERIES.name -> catalog.seriesById(f.itemId)?.let {
                    out += toLegacy(it, pkgs[it.packageId], true)
                }
            }
        }
        return out.sortedBy { it.title }
    }

    override suspend fun search(q: String): List<LibraryItemEntity> {
        if (q.isBlank()) return all()
        val pkgs = packageNames()
        val fav = favoriteIds()
        val out = mutableListOf<LibraryItemEntity>()
        for (c in catalog.searchChannels(q)) {
            out += toLegacy(c, pkgs[c.packageId], c.id in fav)
        }
        for (m in catalog.searchMovies(q)) {
            out += toLegacy(m, pkgs[m.packageId], m.id in fav)
        }
        for (s in catalog.searchSeries(q)) {
            out += toLegacy(s, pkgs[s.packageId], s.id in fav)
            for (e in catalog.episodesBySeries(s.id)) {
                out += toLegacy(e, pkgs[s.packageId], s.title, s.profileId)
            }
        }
        for (e in catalog.searchEpisodes(q)) {
            val s = catalog.seriesById(e.seriesId)
            out += toLegacy(e, s?.let { pkgs[it.packageId] }, s?.title, s?.profileId)
        }
        // Category (package name) matches, like the old query did.
        val pkgHit = pkgs.filter { (_, name) ->
            name.contains(q, ignoreCase = true)
        }.keys
        if (pkgHit.isNotEmpty()) {
            for (p in profiles.all()) {
                for (c in catalog.channelsByProfile(p.id)) {
                    if (c.packageId in pkgHit && out.none { it.id == c.id }) {
                        out += toLegacy(c, pkgs[c.packageId], c.id in fav)
                    }
                }
            }
        }
        return out.distinctBy { it.id }.sortedBy { it.title }
    }

    override suspend fun byId(id: String): LibraryItemEntity? {
        val pkgs = packageNames()
        val fav = favoriteIds()
        catalog.channelById(id)?.let { return toLegacy(it, pkgs[it.packageId], id in fav) }
        catalog.movieById(id)?.let { return toLegacy(it, pkgs[it.packageId], id in fav) }
        catalog.seriesById(id)?.let { return toLegacy(it, pkgs[it.packageId], id in fav) }
        catalog.episodeById(id)?.let { e ->
            val s = catalog.seriesById(e.seriesId)
            return toLegacy(e, s?.let { pkgs[it.packageId] }, s?.title, s?.profileId)
        }
        return null
    }

    /** Best-effort legacy write: resolves the package by its source name. */
    private suspend fun resolvePackage(profileId: String, kind: String, group: String?): PackageEntity? {
        if (profileId.isBlank()) return null
        val name = group ?: return null
        catalog.packageByNaturalKey(profileId, kind, name)?.let { return it }
        val sort = catalog.maxPackageSortOrder(profileId, kind) + 1
        val pkg = PackageEntity(
            id = java.util.UUID.randomUUID().toString(),
            profileId = profileId, sourcePackageId = name, name = name, kind = kind,
            sortOrder = sort, originSortOrder = sort
        )
        catalog.upsertPackage(pkg)
        return pkg
    }

    override suspend fun upsert(item: LibraryItemEntity) {
        val profileId = item.sourceId ?: return
        val now = System.currentTimeMillis()
        when (item.kind) {
            ContentKind.CHANNEL.name -> {
                val pkg = resolvePackage(profileId, PackageKind.CHANNEL.name, item.category)
                    ?: return
                catalog.upsertChannel(
                    ChannelEntity(
                        id = item.id, profileId = profileId, packageId = pkg.id,
                        sourceUrl = item.uri, name = item.title,
                        logoUrl = item.posterUrl, originPackageId = pkg.id,
                        updatedAt = now
                    )
                )
            }
            ContentKind.FILM.name -> {
                val pkg = resolvePackage(profileId, PackageKind.MOVIE.name, item.category)
                    ?: return
                catalog.upsertMovie(
                    MovieEntity(
                        id = item.id, profileId = profileId, packageId = pkg.id,
                        sourceUrl = item.uri, title = item.title,
                        posterUrl = item.posterUrl, year = item.year,
                        synopsis = item.synopsis,
                        durationSec = item.durationMs / 1000L,
                        resumePositionSec = item.resumePositionMs / 1000L,
                        markedSeen = item.watched, originPackageId = pkg.id,
                        updatedAt = now
                    )
                )
            }
            ContentKind.SERIES.name -> {
                val pkg = resolvePackage(profileId, PackageKind.SERIES.name, item.category)
                    ?: return
                catalog.upsertSeries(
                    SeriesEntity(
                        id = item.id, profileId = profileId, packageId = pkg.id,
                        sourceUrl = item.uri, title = item.title,
                        posterUrl = item.posterUrl, year = item.year,
                        synopsis = item.synopsis,
                        resumePositionSec = item.resumePositionMs / 1000L,
                        markedSeen = item.watched, originPackageId = pkg.id,
                        updatedAt = now
                    )
                )
            }
            ContentKind.EPISODE.name -> {
                // Episodes need a series; the legacy id carried the series title.
                val seriesTitle = item.seriesId ?: item.title
                // No package, no orphan: like the channel/film/series
                // branches above, a null package aborts the upsert
                // instead of creating a series with packageId = ""
                // (a ghost package no screen can show, v1.0.4).
                val pkg = resolvePackage(profileId, PackageKind.SERIES.name, item.category)
                    ?: return
                val seriesId = catalog.seriesByProfile(profileId)
                    .firstOrNull { it.title == seriesTitle }?.id
                    ?: java.util.UUID.randomUUID().toString().also { newId ->
                        catalog.upsertSeries(
                            SeriesEntity(
                                id = newId, profileId = profileId,
                                packageId = pkg.id,
                                title = seriesTitle,
                                originPackageId = pkg.id
                            )
                        )
                    }
                catalog.upsertEpisode(
                    EpisodeEntity(
                        id = item.id, seriesId = seriesId,
                        seasonNumber = item.season ?: 1,
                        episodeNumber = item.episode ?: 1,
                        title = item.title, durationSec = item.durationMs / 1000L,
                        sourceUrl = item.uri, thumbUrl = item.posterUrl,
                        resumePositionSec = item.resumePositionMs / 1000L,
                        markedSeen = item.watched, updatedAt = now
                    )
                )
            }
            else -> Unit
        }
    }

    override suspend fun upsertAll(items: List<LibraryItemEntity>) {
        for (item in items) upsert(item)
    }

    override suspend fun update(item: LibraryItemEntity) = upsert(item)

    override suspend fun setResume(id: String, pos: Long, watched: Boolean) {
        val item = byId(id) ?: return
        val posSec = pos / 1000L
        val percent = if (item.durationMs > 0) {
            (pos.toFloat() / item.durationMs.toFloat() * 100f).coerceIn(0f, 100f)
        } else 0f
        when (item.kind) {
            ContentKind.FILM.name -> catalog.setMovieResume(id, posSec, percent, watched)
            ContentKind.SERIES.name -> catalog.setSeriesResume(id, posSec, percent, watched)
            ContentKind.EPISODE.name -> catalog.setEpisodeResume(id, posSec, percent, watched)
            ContentKind.CHANNEL.name -> catalog.markChannelPlayed(id)
            else -> Unit
        }
    }

    override suspend fun setFavorite(id: String, fav: Boolean) {
        val item = byId(id) ?: return
        val type = when (item.kind) {
            ContentKind.CHANNEL.name -> FavoriteKind.CHANNEL.name
            ContentKind.FILM.name -> FavoriteKind.MOVIE.name
            ContentKind.SERIES.name -> FavoriteKind.SERIES.name
            else -> return
        }
        if (fav) favorites.insert(FavoriteEntity(itemType = type, itemId = id))
        else favorites.delete(type, id)
    }

    override suspend fun deleteBySource(sourceId: String) {
        favorites.deleteForProfile(sourceId)
        catalog.deleteEpisodesByProfile(sourceId)
        catalog.deleteChannelsByProfile(sourceId)
        catalog.deleteMoviesByProfile(sourceId)
        catalog.deleteSeriesByProfile(sourceId)
        catalog.deletePackagesByProfile(sourceId)
    }

    override suspend fun countBySourceAndKind(sourceId: String, kind: String): Int {
        return when (kind) {
            ContentKind.CHANNEL.name -> catalog.countChannelsByProfile(sourceId)
            ContentKind.FILM.name -> catalog.countMoviesByProfile(sourceId)
            ContentKind.SERIES.name, ContentKind.EPISODE.name ->
                catalog.countSeriesByProfile(sourceId)
            else -> 0
        }
    }

    override suspend fun countBySource(sourceId: String): Int {
        return catalog.countChannelsByProfile(sourceId) +
            catalog.countMoviesByProfile(sourceId) +
            catalog.countSeriesByProfile(sourceId)
    }

    override suspend fun setSourceCounts(id: String, ch: Int, f: Int, s: Int) {
        val p = profiles.byId(id) ?: return
        profiles.setCounts(id, p.packagesCount, ch, f, s)
    }

    override suspend fun sources(): List<PlaylistSourceEntity> {
        return profiles.all().map {
            PlaylistSourceEntity(
                id = it.id, name = it.name, kind = it.sourceType, url = it.sourceRef,
                enabled = it.enabled, channelCount = it.channelsCount,
                filmCount = it.filmsCount, seriesCount = it.seriesCount,
                updatedAt = it.updatedAt
            )
        }.sortedBy { it.name }
    }

    override suspend fun upsertSource(source: PlaylistSourceEntity) {
        val existing = profiles.byId(source.id)
        profiles.upsert(
            ProfileEntity(
                id = source.id, name = source.name, sourceType = source.kind,
                sourceRef = source.url, enabled = source.enabled,
                // Rename must not reset the profile's history.
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                lastImportAt = existing?.lastImportAt,
                channelsCount = source.channelCount, filmsCount = source.filmCount,
                seriesCount = source.seriesCount,
                packagesCount = existing?.packagesCount ?: 0,
                updatedAt = source.updatedAt
            )
        )
    }

    override suspend fun deleteSource(id: String) {
        deleteBySource(id)
        profiles.delete(id)
    }

    override suspend fun upsertHistory(entry: WatchHistoryEntity) {
        historyDao.upsert(entry)
    }

    override suspend fun history(): List<WatchHistoryEntity> = historyDao.history()

    override suspend fun clearHistory() = historyDao.clear()
}

@Database(
    entities = [
        ProfileEntity::class, PackageEntity::class, ChannelEntity::class,
        MovieEntity::class, SeriesEntity::class, EpisodeEntity::class,
        FavoriteEntity::class, WatchHistoryEntity::class
    ],
    version = 5,
    // T7 (Worker E): the schema is exported so migrations are
    // testable — see app/build.gradle.kts `room.schemaLocation`
    // and app/schemas/ (generated by the build, committed).
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profileDao(): ProfileDao
    abstract fun catalogDao(): CatalogDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun historyDao(): HistoryDao

    /** Legacy projection (deprecated) — see [LegacyLibraryDao]. */
    fun libraryDao(): LibraryDao =
        LegacyLibraryDao(profileDao(), catalogDao(), favoriteDao(), historyDao())

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        // T8 (Worker E — permanent rule, Easy Xtream pattern):
        // any future Migration that DELETES user data MUST say so
        // here in the comment — why the wipe is unavoidable, what
        // is lost, and the alternative offered — before it is
        // written. A silent wipe is never acceptable ("old lists
        // are never deleted" — coach's standing rule).
        /**
         * v1.0.6 (T3): per-item request headers. Three plain
         * `ADD COLUMN` statements — no data moves, no deletes,
         * existing rows get NULL (= no headers, as before).
         * Explicit, as the no-destructive-migration rule
         * requires: without this Room would refuse to open the
         * database instead of wiping the user's lists.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN headersJson TEXT")
                db.execSQL("ALTER TABLE movies ADD COLUMN headersJson TEXT")
                db.execSQL("ALTER TABLE episodes ADD COLUMN headersJson TEXT")
            }
        }

        fun get(context: android.content.Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: androidx.room.Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "zeno-tv.db"
                // NO fallbackToDestructiveMigration (v1.0.4): a
                // destructive fallback would wipe every profile, list,
                // favorite and §41 edit the first time the schema
                // version rises — directly against the coach's rule
                // "old lists are never deleted". Any future version
                // bump MUST ship an explicit Migration; without one
                // Room fails loudly at open (a build-time signal)
                // instead of silently deleting the user's data.
                ).addMigrations(MIGRATION_4_5).build().also { INSTANCE = it }
            }
        }
    }
}
