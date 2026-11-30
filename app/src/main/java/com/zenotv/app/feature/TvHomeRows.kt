package com.zenotv.app.feature

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.os.Build
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.ui.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * T-136 — Android TV home-screen rows (Favorites + Recent).
 *
 * Two rows, built from Room:
 *  - **Favoris** — the user's favourite channels / films / series
 *    (newest first);
 *  - **Récents** — the watch history (most recent first).
 *
 * HONEST LIMITS (read before expecting rows on the launcher):
 *  1. Publishing a row writes to the TV Provider (TvContract),
 *     which needs `WRITE_EPG_DATA` — a signature | privileged
 *     permission a sideloaded app cannot hold. No new permission
 *     is declared (zero-new-permissions rule), so [publish] degrades
 *     gracefully: on a normal device it returns false and the rows
 *     simply do not appear; the data ([buildRows]) is still ready.
 *  2. A preview channel also needs a TvInputService of ours as its
 *     input id — there is none yet (a whole service + manifest
 *     entry). Until one exists the provider rejects the insert,
 *     which [publish] also treats as "not published" (false).
 *  The manifest half is done: leanback is already declared
 *  optional (same APK runs on phones/tablets/TV).
 */
object TvHomeRows {

    /** One program on a row: enough to open the player on it. */
    data class HomeProgram(
        val id: String,
        val title: String,
        val isLive: Boolean,
        val uri: String,
        val seriesId: String = ""
    )

    data class HomeRow(val title: String, val programs: List<HomeProgram>)

    const val MAX_PROGRAMS_PER_ROW = 20

    /** The deep link that opens [program] in the player. */
    fun playerIntentFor(context: Context, program: HomeProgram): Intent =
        Intent(context, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, program.id)
            putExtra(PlayerActivity.EXTRA_TITLE, program.title)
            putExtra(PlayerActivity.EXTRA_URI, program.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, program.isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, program.seriesId)
        }

    /** Build the two rows from Room. Never throws (empty rows on error). */
    suspend fun buildRows(context: Context): List<HomeRow> = withContext(Dispatchers.IO) {
        try {
            val db = AppDatabase.get(context)
            val rows = mutableListOf<HomeRow>()
            // Favoris (newest first) — titles/URIs resolved from the
            // catalog; a favourite whose item was deleted is skipped.
            val favPrograms = db.favoriteDao().all()
                .take(MAX_PROGRAMS_PER_ROW)
                .mapNotNull { fav ->
                    when (fav.itemType) {
                        "CHANNEL" -> db.catalogDao().channelById(fav.itemId)?.let {
                            HomeProgram(it.id, it.name, true, it.sourceUrl)
                        }
                        "MOVIE" -> db.catalogDao().movieById(fav.itemId)?.let {
                            HomeProgram(it.id, it.title, false, it.sourceUrl)
                        }
                        "SERIES" -> db.catalogDao().seriesById(fav.itemId)?.let {
                            HomeProgram(
                                it.id, it.title, false,
                                it.sourceUrl ?: "", it.id
                            )
                        }
                        else -> null
                    }
                }
            if (favPrograms.isNotEmpty()) rows += HomeRow("Favoris", favPrograms)
            // Récents (most recent first) — the history row carries
            // the title; the URI is resolved from the catalog (the
            // item may be a channel or a film/series).
            val recentPrograms = db.historyDao().history()
                .take(MAX_PROGRAMS_PER_ROW)
                .mapNotNull { h ->
                    db.catalogDao().channelById(h.itemId)?.let {
                        HomeProgram(it.id, h.title, true, it.sourceUrl)
                    } ?: db.catalogDao().movieById(h.itemId)?.let {
                        HomeProgram(it.id, h.title, false, it.sourceUrl)
                    } ?: db.catalogDao().seriesById(h.itemId)?.let {
                        HomeProgram(it.id, h.title, false, it.sourceUrl ?: "", it.id)
                    }
                }
            if (recentPrograms.isNotEmpty()) rows += HomeRow("Récents", recentPrograms)
            rows
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Publish [rows] to the TV Provider as preview channels. Returns
     * true when at least one channel was published, false otherwise
     * (no permission, no input service, old Android — all degrade
     * to false). Never throws. The previously published channels of
     * this app are replaced (delete + re-insert).
     */
    fun publish(context: Context, rows: List<HomeRow>): Boolean {
        if (rows.isEmpty()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val resolver = context.contentResolver
            val inputId = "${context.packageName}/.tv.ZenoTvInputService"
            // Replace our previous channels (and their programs).
            val old = resolver.query(
                TvContract.Channels.CONTENT_URI,
                arrayOf(TvContract.Channels._ID),
                "${TvContract.Channels.COLUMN_INPUT_ID} = ?",
                arrayOf(inputId), null
            )
            val oldIds = mutableListOf<Long>()
            old?.use { c ->
                while (c.moveToNext()) oldIds += c.getLong(0)
            }
            for (id in oldIds) {
                resolver.delete(
                    TvContract.buildChannelUri(id), null, null
                )
                resolver.delete(
                    TvContract.PreviewPrograms.CONTENT_URI,
                    "${TvContract.PreviewPrograms.COLUMN_CHANNEL_ID} = ?",
                    arrayOf(id.toString())
                )
            }
            var published = 0
            for (row in rows) {
                val channelValues = ContentValues().apply {
                    put(TvContract.Channels.COLUMN_DISPLAY_NAME, "Zeno TV — ${row.title}")
                    put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
                    put(TvContract.Channels.COLUMN_INPUT_ID, inputId)
                }
                val channelUri = resolver.insert(
                    TvContract.Channels.CONTENT_URI, channelValues
                ) ?: continue
                val channelId = channelUri.lastPathSegment?.toLongOrNull() ?: continue
                for (program in row.programs) {
                    val intentUri = playerIntentFor(context, program)
                        .toUri(Intent.URI_INTENT_SCHEME)
                    val programValues = ContentValues().apply {
                        put(
                            TvContract.PreviewPrograms.COLUMN_CHANNEL_ID,
                            channelId
                        )
                        put(TvContract.PreviewPrograms.COLUMN_TITLE, program.title)
                        put(
                            TvContract.PreviewPrograms.COLUMN_TYPE,
                            if (program.isLive) TvContract.PreviewPrograms.TYPE_TV_SERIES
                            else TvContract.PreviewPrograms.TYPE_MOVIE
                        )
                        put(TvContract.PreviewPrograms.COLUMN_INTENT_URI, intentUri)
                    }
                    resolver.insert(
                        TvContract.PreviewPrograms.CONTENT_URI, programValues
                    )
                }
                published++
            }
            published > 0
        } catch (_: Throwable) {
            // SecurityException (no WRITE_EPG_DATA), or the provider
            // rejecting the channel (no input service): the rows
            // simply do not appear. Never a crash.
            false
        }
    }
}
