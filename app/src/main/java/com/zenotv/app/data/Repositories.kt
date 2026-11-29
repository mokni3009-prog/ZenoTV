package com.zenotv.app.data

import com.zenotv.app.DnsConfig

import com.zenotv.app.VlcUserAgent

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Repositories: device videos (MediaStore),
 * OpenSubtitles, TMDb posters.
 *
 * Honest limits (also in the plan §28-33): OpenSubtitles and TMDb need
 * an API key, entered in Settings; without a key those features stay
 * off and the app never pretends they work. Subtitle files (.srt/.ass/
 * .vtt) next to a video are always found locally, no key needed.
 */
object MediaStoreRepository {

    /**
     * Device videos via MediaStore.
     *
     * ANDROID 9 FIX (v1.0.1): BUCKET_DISPLAY_NAME was added in
     * API 29 — on API 28 the query throws (invalid column) and the
     * uncaught exception in the launch coroutine killed the app on
     * first launch. The column is now requested only on API 29+,
     * read with getColumnIndex (never ...OrThrow), and the WHOLE
     * scan is wrapped in try/catch returning an empty list — a
     * MediaStore problem can never kill the app again, it just
     * degrades to an empty device-videos list.
     */
    suspend fun scanDeviceVideos(context: Context): List<LibraryItemEntity> =
        withContext(Dispatchers.IO) {
            try {
                val out = mutableListOf<LibraryItemEntity>()
                val hasBucket = Build.VERSION.SDK_INT >= 29
                val projection = buildList {
                    add(MediaStore.Video.Media._ID)
                    add(MediaStore.Video.Media.TITLE)
                    add(MediaStore.Video.Media.DISPLAY_NAME)
                    add(MediaStore.Video.Media.DURATION)
                    add(MediaStore.Video.Media.DATE_ADDED)
                    if (hasBucket) add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                }.toTypedArray()
                val cursor = context.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection, null, null,
                    "${MediaStore.Video.Media.DATE_ADDED} DESC"
                ) ?: return@withContext out
                cursor.use {
                    val idCol = it.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val titleCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.TITLE)
                    val nameCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val durCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val bucketCol = if (hasBucket) {
                        it.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                    } else -1
                    while (it.moveToNext()) {
                        val id = it.getLong(idCol)
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id
                        ).toString()
                        val title = it.getString(titleCol)
                            ?: it.getString(nameCol)?.substringBeforeLast('.')
                            ?: "Vidéo"
                        out += LibraryItemEntity(
                            id = "device-$id",
                            title = title,
                            kind = ContentKind.VIDEO.name,
                            uri = uri,
                            category = if (bucketCol >= 0) it.getString(bucketCol) else null,
                            posterUrl = null,
                            posterPath = null,
                            durationMs = it.getLong(durCol),
                            year = null,
                            synopsis = null,
                            sourceId = null,
                            seriesId = null,
                            season = null,
                            episode = null
                        )
                    }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
}

/** OpenSubtitles REST client — needs an API key from Settings (off by default). */
object SubtitleDownloader {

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
