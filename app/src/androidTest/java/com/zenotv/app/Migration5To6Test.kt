package com.zenotv.app

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zenotv.app.data.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * T-102 — MIGRATION_5_6 must add the v1.0.7 columns (syncGen /
 * etag / lastModified / catalogFingerprint / manifestHeadersJson /
 * manifestType) + the engine_lessons / search_history tables
 * WITHOUT touching a single row.
 *
 * T-102 rule, applied here: a migration that adds a DERIVED column
 * must fill it with `UPDATE … SET new = old` inside the migration
 * itself. This migration adds NO derived column — every new column
 * is either a fresh value (syncGen = 0, etag/lastModified/
 * catalogFingerprint/manifestHeadersJson/manifestType = NULL) or a
 * brand-new table — so no UPDATE fill was needed, and the test
 * proves the defaults instead.
 *
 * Deliberately NO MigrationTestHelper / room-testing: there is no
 * exported schema JSON yet (app/schemas/6.json is committed after
 * the first CI build), so the v5 database is built by hand with the
 * framework helper + execSQL, rows are inserted, the REAL
 * [AppDatabase.MIGRATION_5_6] runs on the same file, and the data +
 * the new columns are verified afterwards.
 *
 * Runs on a device/emulator (connectedAndroidTest) — Room needs
 * the framework SQLite.
 */
@RunWith(AndroidJUnit4::class)
class Migration5To6Test {

    private val dbName = "migration-5-6-test.db"

    // v5 tables, WITHOUT the v6 columns — the column sets mirror
    // the v5 entity fields (exact nullability is irrelevant here:
    // the migration only ADDs columns / tables, it never reads the
    // others).
    private val createProfilesV5 = """
        CREATE TABLE IF NOT EXISTS `profiles` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `name` TEXT NOT NULL,
            `sourceType` TEXT NOT NULL,
            `sourceRef` TEXT NOT NULL,
            `enabled` INTEGER NOT NULL,
            `createdAt` INTEGER NOT NULL,
            `lastImportAt` INTEGER,
            `packagesCount` INTEGER NOT NULL,
            `channelsCount` INTEGER NOT NULL,
            `filmsCount` INTEGER NOT NULL,
            `seriesCount` INTEGER NOT NULL,
            `updatedAt` INTEGER NOT NULL
        )
    """.trimIndent()

    private val createPackagesV5 = """
        CREATE TABLE IF NOT EXISTS `packages` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `profileId` TEXT NOT NULL,
            `sourcePackageId` TEXT NOT NULL,
            `name` TEXT NOT NULL,
            `kind` TEXT NOT NULL,
            `userCreated` INTEGER NOT NULL,
            `hidden` INTEGER NOT NULL,
            `locked` INTEGER NOT NULL,
            `sortOrder` INTEGER NOT NULL,
            `originSortOrder` INTEGER NOT NULL
        )
    """.trimIndent()

    private val createChannelsV5 = """
        CREATE TABLE IF NOT EXISTS `channels` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `profileId` TEXT NOT NULL,
            `packageId` TEXT NOT NULL,
            `sourceUrl` TEXT NOT NULL,
            `name` TEXT NOT NULL,
            `logoUrl` TEXT,
            `channelNumber` INTEGER,
            `hidden` INTEGER NOT NULL,
            `sortOrder` INTEGER NOT NULL,
            `originSortOrder` INTEGER NOT NULL,
            `originPackageId` TEXT NOT NULL,
            `lastPlayedAt` INTEGER,
            `updatedAt` INTEGER NOT NULL,
            `headersJson` TEXT
        )
    """.trimIndent()

    private val createMoviesV5 = """
        CREATE TABLE IF NOT EXISTS `movies` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `profileId` TEXT NOT NULL,
            `packageId` TEXT NOT NULL,
            `sourceUrl` TEXT NOT NULL,
            `title` TEXT NOT NULL,
            `posterUrl` TEXT,
            `backdropUrl` TEXT,
            `rating` REAL,
            `year` INTEGER,
            `durationSec` INTEGER,
            `genres` TEXT,
            `director` TEXT,
            `castJson` TEXT,
            `synopsis` TEXT,
            `resumePositionSec` INTEGER NOT NULL,
            `resumePercent` REAL NOT NULL,
            `markedSeen` INTEGER NOT NULL,
            `hidden` INTEGER NOT NULL,
            `sortOrder` INTEGER NOT NULL,
            `originSortOrder` INTEGER NOT NULL,
            `originPackageId` TEXT NOT NULL,
            `updatedAt` INTEGER NOT NULL,
            `headersJson` TEXT
        )
    """.trimIndent()

    private val createSeriesV5 = """
        CREATE TABLE IF NOT EXISTS `series` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `profileId` TEXT NOT NULL,
            `packageId` TEXT NOT NULL,
            `sourceUrl` TEXT,
            `title` TEXT NOT NULL,
            `posterUrl` TEXT,
            `backdropUrl` TEXT,
            `rating` REAL,
            `year` INTEGER,
            `durationSec` INTEGER,
            `genres` TEXT,
            `director` TEXT,
            `castJson` TEXT,
            `synopsis` TEXT,
            `resumePositionSec` INTEGER NOT NULL,
            `resumePercent` REAL NOT NULL,
            `markedSeen` INTEGER NOT NULL,
            `seasonsCount` INTEGER NOT NULL,
            `hidden` INTEGER NOT NULL,
            `sortOrder` INTEGER NOT NULL,
            `originSortOrder` INTEGER NOT NULL,
            `originPackageId` TEXT NOT NULL,
            `updatedAt` INTEGER NOT NULL
        )
    """.trimIndent()

    private val createEpisodesV5 = """
        CREATE TABLE IF NOT EXISTS `episodes` (
            `id` TEXT NOT NULL PRIMARY KEY,
            `seriesId` TEXT NOT NULL,
            `seasonNumber` INTEGER NOT NULL,
            `episodeNumber` INTEGER NOT NULL,
            `title` TEXT NOT NULL,
            `durationSec` INTEGER,
            `sourceUrl` TEXT NOT NULL,
            `thumbUrl` TEXT,
            `resumePositionSec` INTEGER NOT NULL,
            `resumePercent` REAL NOT NULL,
            `markedSeen` INTEGER NOT NULL,
            `updatedAt` INTEGER NOT NULL,
            `headersJson` TEXT
        )
    """.trimIndent()

    @Test
    fun migrate5To6_preservesDataAndAddsColumns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)

        // 1. Build the v5 database and insert one row per table.
        val v5Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(createProfilesV5)
                        db.execSQL(createPackagesV5)
                        db.execSQL(createChannelsV5)
                        db.execSQL(createMoviesV5)
                        db.execSQL(createSeriesV5)
                        db.execSQL(createEpisodesV5)
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int
                    ) {
                    }
                })
                .build()
        )
        v5Helper.writableDatabase.use { db ->
            db.execSQL(
                "INSERT INTO profiles (id, name, sourceType, sourceRef, " +
                    "enabled, createdAt, packagesCount, channelsCount, " +
                    "filmsCount, seriesCount, updatedAt) VALUES " +
                    "('p1', 'Ma liste', 'M3U_URL', 'http://example.com/list.m3u', " +
                    "1, 1000, 1, 1, 1, 1, 1000)"
            )
            db.execSQL(
                "INSERT INTO packages (id, profileId, sourcePackageId, " +
                    "name, kind, userCreated, hidden, locked, sortOrder, " +
                    "originSortOrder) VALUES " +
                    "('pkg1', 'p1', 'g', 'Sports', 'CHANNEL', 0, 0, 0, 0, 0)"
            )
            db.execSQL(
                "INSERT INTO channels (id, profileId, packageId, sourceUrl, " +
                    "name, hidden, sortOrder, originSortOrder, " +
                    "originPackageId, updatedAt) VALUES " +
                    "('ch1', 'p1', 'pkg1', 'http://example.com/live.m3u8', " +
                    "'BeIN 1', 0, 1, 1, 'pkg1', 1000)"
            )
            db.execSQL(
                "INSERT INTO movies (id, profileId, packageId, sourceUrl, " +
                    "title, resumePositionSec, resumePercent, markedSeen, " +
                    "hidden, sortOrder, originSortOrder, originPackageId, " +
                    "updatedAt) VALUES ('mv1', 'p1', 'pkg1', " +
                    "'http://example.com/film.mp4', 'Film', 0, 0.0, 0, 0, " +
                    "1, 1, 'pkg1', 2000)"
            )
            db.execSQL(
                "INSERT INTO series (id, profileId, packageId, title, " +
                    "resumePositionSec, resumePercent, markedSeen, " +
                    "seasonsCount, hidden, sortOrder, originSortOrder, " +
                    "originPackageId, updatedAt) VALUES ('s1', 'p1', 'pkg1', " +
                    "'Série', 0, 0.0, 0, 2, 0, 1, 1, 'pkg1', 3000)"
            )
            db.execSQL(
                "INSERT INTO episodes (id, seriesId, seasonNumber, " +
                    "episodeNumber, title, sourceUrl, resumePositionSec, " +
                    "resumePercent, markedSeen, updatedAt) VALUES " +
                    "('ep1', 's1', 1, 2, 'Episode 2', " +
                    "'http://example.com/ep2.mp4', 0, 0.0, 0, 3000)"
            )
        }
        v5Helper.close()

        // 2. Reopen at version 6: the real migration runs.
        val v6Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int
                    ) {
                        if (oldVersion == 5 && newVersion == 6) {
                            AppDatabase.MIGRATION_5_6.migrate(db)
                        }
                    }
                })
                .build()
        )
        v6Helper.writableDatabase.use { db ->
            // 3a. Every row survived, byte for byte.
            assertEquals(1, count(db, "profiles"))
            assertEquals(1, count(db, "packages"))
            assertEquals(1, count(db, "channels"))
            assertEquals(1, count(db, "movies"))
            assertEquals(1, count(db, "series"))
            assertEquals(1, count(db, "episodes"))
            assertEquals(
                "Ma liste",
                stringValue(db, "SELECT name FROM profiles WHERE id = 'p1'")
            )
            assertEquals(
                "BeIN 1",
                stringValue(db, "SELECT name FROM channels WHERE id = 'ch1'")
            )
            assertEquals(
                "Episode 2",
                stringValue(db, "SELECT title FROM episodes WHERE id = 'ep1'")
            )
            // 3b. The new columns exist with their defaults.
            for (table in listOf("profiles", "packages", "channels", "movies", "series", "episodes")) {
                assertTrue(
                    "$table must have a syncGen column after 5->6",
                    hasColumn(db, table, "syncGen")
                )
                assertEquals(
                    0,
                    intValue(db, "SELECT syncGen FROM $table LIMIT 1")
                )
            }
            for (col in listOf("etag", "lastModified", "catalogFingerprint")) {
                assertTrue("profiles must have a $col column after 5->6", hasColumn(db, "profiles", col))
                assertEquals(null, stringValue(db, "SELECT $col FROM profiles LIMIT 1"))
            }
            for (table in listOf("channels", "movies", "episodes")) {
                for (col in listOf("manifestHeadersJson", "manifestType")) {
                    assertTrue("$table must have a $col column after 5->6", hasColumn(db, table, col))
                    assertEquals(null, stringValue(db, "SELECT $col FROM $table LIMIT 1"))
                }
            }
            // 3c. The new tables exist and are empty.
            assertEquals(0, count(db, "engine_lessons"))
            assertEquals(0, count(db, "search_history"))
            // 3d. A row can now be written WITH the new columns.
            db.execSQL(
                "UPDATE channels SET syncGen = 7, manifestType = 'hls', " +
                    "manifestHeadersJson = '{\"X-Key\":\"v\"}' WHERE id = 'ch1'"
            )
            assertEquals(7, intValue(db, "SELECT syncGen FROM channels WHERE id = 'ch1'"))
            assertEquals(
                "hls",
                stringValue(db, "SELECT manifestType FROM channels WHERE id = 'ch1'")
            )
        }
        v6Helper.close()
        context.deleteDatabase(dbName)
    }

    private fun count(db: SupportSQLiteDatabase, table: String): Int {
        db.query("SELECT COUNT(*) FROM $table").use { c ->
            c.moveToFirst()
            return c.getInt(0)
        }
    }

    private fun stringValue(db: SupportSQLiteDatabase, sql: String): String? {
        db.query(sql).use { c ->
            if (!c.moveToFirst()) return null
            return if (c.isNull(0)) null else c.getString(0)
        }
    }

    private fun intValue(db: SupportSQLiteDatabase, sql: String): Int {
        db.query(sql).use { c ->
            c.moveToFirst()
            return c.getInt(0)
        }
    }

    private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean {
        db.query("PRAGMA table_info($table)").use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (c.getString(nameIdx) == column) return true
            }
            return false
        }
    }
}
