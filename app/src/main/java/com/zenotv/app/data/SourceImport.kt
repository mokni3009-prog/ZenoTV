package com.zenotv.app.data

import com.zenotv.app.DnsConfig

import com.zenotv.app.VlcUserAgent

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Complete source import — the no-omissions rule.
 *
 * Every source (m3u/m3u8 URL, local m3u file) is
 * loaded in TWO phases:
 *  1. DISCOVERY — the whole list is scanned first and counted
 *     exactly (channels / films / series). Nothing is stored yet.
 *  2. LOAD — every single discovered entry is stored, in batches,
 *     with progress. No limits, no truncation, no silently dropped
 *     entries: duplicate names, duplicate URLs, missing logos and
 *     unusual characters are all kept (entry ids are positional, so
 *     two entries can never collide).
 *  Then VERIFICATION — the database is counted again per kind and
 *  the loaded totals must EXACTLY match the discovered counts. If
 *  they ever differ, that is reported as a mismatch (a bug), never
 *  hidden.
 * Everything runs on Dispatchers.IO with progress callbacks; the UI
 * only renders what the callbacks report. Lists are rendered
 * virtualized (RecyclerView) — items appear as the user scrolls,
 * but ALL data is loaded and reachable; virtualized display is not
 * omission.
 */
object SourceImporter {

    data class SourceCounts(
        val channels: Int,
        val films: Int,
        val series: Int
    ) {
        val total: Int get() = channels + films + series
    }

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

    // ---------------------------------------------------------------- m3u --

    /** m3u/m3u8 list from a URL (streamed — never held whole in memory). */
    suspend fun importM3uUrl(
        name: String, url: String, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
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
                importM3uReader(name, "M3U_URL", url, reader, dao, onProgress)
            }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "network"))
            null
        }
    }

    /** Local m3u file on the device (same rule as a URL list). */
    suspend fun importLocalM3u(
        context: Context, uri: Uri, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val reader = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()
                ?: run {
                    onProgress(ImportProgress.Failed("empty"))
                    return@withContext null
                }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "file"))
            return@withContext null
        }
        importM3uReader("Fichier local", "M3U_FILE", uri.toString(), reader, dao, onProgress)
    }

    private suspend fun importM3uReader(
        name: String, kind: String, url: String,
        reader: BufferedReader, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts {
        // Phase 1 — DISCOVERY: parse the whole list, count exactly.
        val parsed = M3uParser.parse(reader) { scanned ->
            onProgress(ImportProgress.Discovering(scanned))
        }
        val cls = M3uParser.classify(parsed.entries)
        val discovered = SourceCounts(cls.channels.size, cls.films.size, cls.series.size)
        onProgress(ImportProgress.Discovered(discovered, parsed.malformedLines))

        // Phase 2 — LOAD: every entry, in batches, positional ids so
        // duplicates can never collide and replace each other.
        val sourceId = UUID.randomUUID().toString()
        dao.upsertSource(
            PlaylistSourceEntity(
                id = sourceId, name = name, kind = kind, url = url
            )
        )
        // Real batched insert (keeps memory and transactions bounded).
        var inserted = 0
        parsed.entries.chunked(BATCH).forEach { batch ->
            val startIndex = inserted
            val entities = batch.mapIndexed { i, e ->
                toEntity("src-$sourceId-${startIndex + i}", e, sourceId)
            }
            dao.upsertAll(entities)
            inserted += entities.size
            onProgress(ImportProgress.Loading(inserted, discovered.total))
        }

        // VERIFICATION — loaded totals must exactly match discovered.
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name)
        )
        val exact = loadedCounts.channels == discovered.channels &&
            loadedCounts.films == discovered.films &&
            loadedCounts.series == discovered.series
        dao.setSourceCounts(
            sourceId, loadedCounts.channels, loadedCounts.films,
            loadedCounts.series
        )
        onProgress(
            ImportProgress.Done(
                discovered, loadedCounts, parsed.malformedLines, exact
            )
        )
        return discovered
    }

    private fun toEntity(id: String, e: M3uParser.M3uEntry, sourceId: String) =
        LibraryItemEntity(
            id = id,
            title = e.title,
            kind = e.kind.name,
            uri = e.url,
            category = e.group,
            posterUrl = e.logo,
            posterPath = null,
            durationMs = 0L,
            year = null,
            synopsis = null,
            sourceId = sourceId,
            seriesId = if (e.kind == ContentKind.SERIES) e.title else null,
            season = null,
            episode = null
        )
}
