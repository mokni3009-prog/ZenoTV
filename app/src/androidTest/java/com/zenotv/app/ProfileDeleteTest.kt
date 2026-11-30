package com.zenotv.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ChannelEntity
import com.zenotv.app.data.EpisodeEntity
import com.zenotv.app.data.FavoriteEntity
import com.zenotv.app.data.MovieEntity
import com.zenotv.app.data.PackageEntity
import com.zenotv.app.data.ProfileEntity
import com.zenotv.app.data.ProfileRepository
import com.zenotv.app.data.SeriesEntity
import com.zenotv.app.data.WatchHistoryEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T-096 — profile delete removes ONLY that profile's rows.
 *
 * The delete stays on FK CASCADE (packages / channels / movies /
 * series + episodes via their series) + explicit
 * favorites/history deletes ([ProfileRepository.delete]); this test
 * proves the scope: two profiles with mirrored content, delete one,
 * and every row of the other profile — content, favorites, history
 * (including the resume position) — survives untouched.
 *
 * Out of scope for this test (no per-profile rows exist to delete):
 * - "order" (ManageStore user order lives in SharedPreferences,
 *   keyed by package NAME, not by profile);
 * - "subtitles" (subtitle settings are global prefs, not per-item
 *   rows — there is no subtitle table).
 * Engine lessons are also global (keyed by stable channel id) and
 * are intentionally NOT deleted with the profile: channel ids are
 * UUIDs, so a deleted profile's lessons can never collide with a
 * later profile's channels.
 *
 * Runs on a device/emulator (connectedAndroidTest) — Room needs the
 * framework SQLite.
 */
@RunWith(AndroidJUnit4::class)
class ProfileDeleteTest {

    private lateinit var db: AppDatabase

    @After
    fun close() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun delete_removesOnlyItsOwnProfile() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val profiles = db.profileDao()
        val catalog = db.catalogDao()
        val favorites = db.favoriteDao()
        val history = db.historyDao()

        // Two profiles with mirrored content.
        profiles.upsert(ProfileEntity(id = "A", name = "A", sourceType = "M3U_URL", sourceRef = "http://a"))
        profiles.upsert(ProfileEntity(id = "B", name = "B", sourceType = "M3U_URL", sourceRef = "http://b"))
        catalog.upsertPackage(PackageEntity(id = "pkgA", profileId = "A", sourcePackageId = "g", name = "G", kind = "CHANNEL"))
        catalog.upsertPackage(PackageEntity(id = "pkgB", profileId = "B", sourcePackageId = "g", name = "G", kind = "CHANNEL"))
        catalog.upsertChannel(ChannelEntity(id = "chA", profileId = "A", packageId = "pkgA", sourceUrl = "http://a/1", name = "Ch A", originPackageId = "pkgA"))
        catalog.upsertChannel(ChannelEntity(id = "chB", profileId = "B", packageId = "pkgB", sourceUrl = "http://b/1", name = "Ch B", originPackageId = "pkgB"))
        catalog.upsertMovie(MovieEntity(id = "mvA", profileId = "A", packageId = "pkgA", sourceUrl = "http://a/m", title = "Mv A", originPackageId = "pkgA"))
        catalog.upsertMovie(MovieEntity(id = "mvB", profileId = "B", packageId = "pkgB", sourceUrl = "http://b/m", title = "Mv B", originPackageId = "pkgB"))
        catalog.insertSeries(SeriesEntity(id = "seA", profileId = "A", packageId = "pkgA", title = "Se A", originPackageId = "pkgA"))
        catalog.insertSeries(SeriesEntity(id = "seB", profileId = "B", packageId = "pkgB", title = "Se B", originPackageId = "pkgB"))
        catalog.upsertEpisode(EpisodeEntity(id = "epA", seriesId = "seA", title = "Ep A", sourceUrl = "http://a/e"))
        catalog.upsertEpisode(EpisodeEntity(id = "epB", seriesId = "seB", title = "Ep B", sourceUrl = "http://b/e"))

        // Favorites + history (history carries the resume position).
        favorites.insert(FavoriteEntity("CHANNEL", "chA"))
        favorites.insert(FavoriteEntity("CHANNEL", "chB"))
        favorites.insert(FavoriteEntity("MOVIE", "mvA"))
        favorites.insert(FavoriteEntity("SERIES", "seB"))
        history.upsert(WatchHistoryEntity("chA", "Ch A", positionMs = 12_345L, durationMs = 60_000L))
        history.upsert(WatchHistoryEntity("mvA", "Mv A", positionMs = 999L, durationMs = 60_000L))
        history.upsert(WatchHistoryEntity("chB", "Ch B", positionMs = 777L, durationMs = 60_000L))

        ProfileRepository(db).delete("A")

        // The deleted profile is gone — content, favorites, history.
        assertNull(profiles.byId("A"))
        assertNull(catalog.channelById("chA"))
        assertNull(catalog.movieById("mvA"))
        assertNull(catalog.seriesById("seA"))
        assertEquals(0, catalog.episodesBySeries("seA").size)
        assertTrue(favorites.all().none { it.itemId == "chA" || it.itemId == "mvA" })
        assertTrue(history.history().none { it.itemId == "chA" || it.itemId == "mvA" })

        // The surviving profile is untouched — every row of it.
        assertNotNull(profiles.byId("B"))
        assertNotNull(catalog.channelById("chB"))
        assertNotNull(catalog.movieById("mvB"))
        assertNotNull(catalog.seriesById("seB"))
        assertEquals(1, catalog.episodesBySeries("seB").size)
        assertEquals(1, favorites.all().count { it.itemId == "chB" })
        assertEquals(1, favorites.all().count { it.itemId == "seB" })
        val keptHistory = history.history().filter { it.itemId == "chB" }
        assertEquals(1, keptHistory.size)
        assertEquals(777L, keptHistory.first().positionMs)
    }
}
