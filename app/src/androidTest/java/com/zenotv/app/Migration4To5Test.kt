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
 * T7 (Worker E): MIGRATION_4_5 must add the `headersJson` columns
 * to channels / movies / episodes WITHOUT touching a single row.
 *
 * Deliberately NO MigrationTestHelper / room-testing: there is no
 * exported schema JSON yet (app/schemas/5.json is committed after
 * the first CI build), so the v4 database is built by hand with the
 * framework helper + execSQL, rows are inserted, the REAL
 * [AppDatabase.MIGRATION_4_5] runs on the same file, and the data
 * + the new columns are verified afterwards.
 *
 * Runs on a device/emulator (connectedAndroidTest) — Room needs
 * the framework SQLite.
 */
@RunWith(AndroidJUnit4::class)
class Migration4To5Test {

    private val dbName = "migration-4-5-test.db"

    // v4 tables, WITHOUT headersJson — the column sets mirror the
    // v4 entity fields (exact nullability is irrelevant here: the
    // migration only ADDs a column, it never reads the others).
    private val createChannelsV4 = """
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
            `updatedAt` INTEGER NOT NULL
        )
    """.trimIndent()

    private val createMoviesV4 = """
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
            `updatedAt` INTEGER NOT NULL
        )
    """.trimIndent()

    private val createEpisodesV4 = """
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
            `updatedAt` INTEGER NOT NULL
        )
    """.trimIndent()

    @Test
    fun migrate4To5_preservesDataAndAddsHeadersColumns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)

        // 1. Build the v4 database and insert one row per table.
        val v4Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(createChannelsV4)
                        db.execSQL(createMoviesV4)
                        db.execSQL(createEpisodesV4)
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int
                    ) {
                    }
                })
                .build()
        )
        v4Helper.writableDatabase.use { db ->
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
                "INSERT INTO episodes (id, seriesId, seasonNumber, " +
                    "episodeNumber, title, sourceUrl, resumePositionSec, " +
                    "resumePercent, markedSeen, updatedAt) VALUES " +
                    "('ep1', 's1', 1, 2, 'Episode 2', " +
                    "'http://example.com/ep2.mp4', 0, 0.0, 0, 3000)"
            )
        }
        v4Helper.close()

        // 2. Reopen at version 5: the real migration runs.
        val v5Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int
                    ) {
                        if (oldVersion == 4 && newVersion == 5) {
                            AppDatabase.MIGRATION_4_5.migrate(db)
                        }
                    }
                })
                .build()
        )
        v5Helper.writableDatabase.use { db ->
            // 3a. Every row survived, byte for byte.
            assertEquals(1, count(db, "channels"))
            assertEquals(1, count(db, "movies"))
            assertEquals(1, count(db, "episodes"))
            assertEquals(
                "BeIN 1",
                stringValue(db, "SELECT name FROM channels WHERE id = 'ch1'")
            )
            assertEquals(
                "Film",
                stringValue(db, "SELECT title FROM movies WHERE id = 'mv1'")
            )
            assertEquals(
                "Episode 2",
                stringValue(db, "SELECT title FROM episodes WHERE id = 'ep1'")
            )
            // 3b. The new columns exist and start NULL (no headers).
            for (table in listOf("channels", "movies", "episodes")) {
                assertTrue(
                    "$table must have a headersJson column after 4->5",
                    hasColumn(db, table, "headersJson")
                )
                assertEquals(
                    null,
                    stringValue(
                        db,
                        "SELECT headersJson FROM $table LIMIT 1"
                    )
                )
            }
            // 3c. A row can now be written WITH headers.
            db.execSQL(
                "UPDATE channels SET headersJson = " +
                    "'{\"User-Agent\":\"VLC\"}' WHERE id = 'ch1'"
            )
            assertEquals(
                "{\"User-Agent\":\"VLC\"}",
                stringValue(
                    db,
                    "SELECT headersJson FROM channels WHERE id = 'ch1'"
                )
            )
        }
        v5Helper.close()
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

    private fun hasColumn(
        db: SupportSQLiteDatabase, table: String, column: String
    ): Boolean {
        db.query("PRAGMA table_info(`$table`)").use { c ->
            val nameIndex = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (c.getString(nameIndex) == column) return true
            }
            return false
        }
    }
}
