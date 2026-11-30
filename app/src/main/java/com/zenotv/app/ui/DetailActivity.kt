package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.LibraryItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Film / series detail — prototype .detail-overlay: FULL-SCREEN overlay,
 * NO side rail. Top bar: «← Retour» pill + FILM/SÉRIE gradient badge.
 * Poster (2:3, art + quality badge top-left + title inside the bottom)
 * + serif title + meta + synopsis + «▶ Lecture du film» /
 * «Lecture épisode 1» + «☆ Favori» + «＋ Ma liste». Facts row
 * (RÉALISATEUR/ANNÉE/DURÉE/GENRE/NOTE or SAISONS/ÉPISODES/GENRE/
 * QUALITÉ/NOTE). Casting (horizontal track, circular avatars).
 * Titres similaires (168px cards, 16:9 thumbs). Series: season pills +
 * 2-column episode grid (16:9 thumbs + «S01E01 • 42 min • 4K»).
 * Back returns to Movies/Séries with the item selected.
 * First focus: Lecture.
 *
 * Honest limits: rich credits (rating / director / cast / genres) live
 * in the new-model entities; real M3U items have none, so those lines
 * stay hidden instead of showing invented data. "Ma liste" (+) toggles
 * the stored list (open point §3.6: no screen shows "Ma liste" yet).
 */
class DetailActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_IS_SERIES = "is_series"
    }

    private var item: LibraryItemEntity? = null
    private var isSeries = false
    private var episodes: List<LibraryItemEntity> = emptyList()
    private var similar: List<LibraryItemEntity> = emptyList()
    private var selectedSeason = 1

    private lateinit var btnPlay: Button
    private lateinit var similarStrip: RecyclerView
    private lateinit var castTrack: RecyclerView

    private val similarAdapter = SimilarAdapter(
        emptyList(),
        onClick = { similarItem ->
            startActivity(Intent(this@DetailActivity, DetailActivity::class.java).apply {
                putExtra(EXTRA_ITEM_ID, similarItem.id)
                putExtra(EXTRA_IS_SERIES, similarItem.kind == ContentKind.SERIES.name)
            })
            finish()
        }
    )
    private val castAdapter = CastAdapter(emptyList())
    private var episodeAdapter: EpisodeCardAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isSeries = intent.getBooleanExtra(EXTRA_IS_SERIES, false)
        setContentView(R.layout.activity_detail)

        btnPlay = findViewById(R.id.btnPlay)
        similarStrip = findViewById(R.id.similarStrip)
        castTrack = findViewById(R.id.castTrack)
        similarStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        similarStrip.adapter = similarAdapter
        similarStrip.addItemDecoration(PosterGapDecoration(this, 14))
        castTrack.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        castTrack.adapter = castAdapter
        castTrack.addItemDecoration(PosterGapDecoration(this, 14))

        findViewById<Button>(R.id.btnBack).apply {
            text = "← " + getString(R.string.ui_back)
            setOnClickListener { finish() }
        }
        findViewById<TextView>(R.id.detailTypeBadge).text =
            if (isSeries) "SÉRIE" else "FILM"
        btnPlay.setOnClickListener { play() }
        findViewById<View>(R.id.btnFavorite).setOnClickListener {
            item?.let { toggleFavorite(it) }
        }
        findViewById<Button>(R.id.btnMyList).apply {
            text = "＋ " + getString(R.string.ui_my_list)
            setOnClickListener {
                item?.let {
                    val added = ManageStore.toggleMyList(this@DetailActivity, it.id)
                    Toast.makeText(
                        this@DetailActivity,
                        if (added) R.string.ui_added_my_list else R.string.ui_removed_my_list,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        load()
    }

    override fun firstFocusableView(): View = btnPlay

    override fun onResume() {
        super.onResume()
        btnPlay.post { btnPlay.requestFocus() }
    }

    private fun load() {
        val id = intent.getStringExtra(EXTRA_ITEM_ID) ?: return
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@DetailActivity).libraryDao()
            val resolved: LibraryItemEntity? = withContext(Dispatchers.IO) {
                if (id.startsWith("series-")) {
                    val key = id.removePrefix("series-")
                    val eps = ContentStore.episodesOf(this@DetailActivity, key)
                    eps.firstOrNull()?.copy(
                        id = id, kind = ContentKind.SERIES.name,
                        title = key, seriesId = key
                    )
                } else {
                    dao.byId(id)
                }
            }
            item = resolved
            if (resolved == null) {
                finish()
                return@launch
            }
            isSeries = resolved.kind == ContentKind.SERIES.name ||
                intent.getBooleanExtra(EXTRA_IS_SERIES, false)
            findViewById<TextView>(R.id.detailTypeBadge).text =
                if (isSeries) "SÉRIE" else "FILM"
            bindDetail(resolved)
            if (isSeries) loadEpisodes(resolved)
            loadSimilar(resolved)
        }
    }

    private fun bindDetail(resolved: LibraryItemEntity) {
        val hue = PosterArt.hueFor(resolved.title, resolved.category)
        findViewById<ImageView>(R.id.detailPosterArt).setImageDrawable(
            PosterArt.artDrawable(this, hue, 320, 480)
        )
        findViewById<TextView>(R.id.detailPosterInitials).text =
            PosterArt.initialsFor(resolved.title, resolved.category)
        findViewById<TextView>(R.id.detailQualityBadge).text =
            PosterArt.qualityFor(resolved.title, resolved.category)
        findViewById<TextView>(R.id.detailPosterTitle).text = resolved.title
        findViewById<TextView>(R.id.detailTitle).text = resolved.title
        findViewById<TextView>(R.id.detailSynopsis).text = resolved.synopsis ?: ""
        btnPlay.text = if (isSeries) {
            getString(R.string.ui_play_episode, 1)
        } else {
            "▶ " + getString(R.string.ui_play_film)
        }
        updateFavoriteButton(resolved)
        // Meta + facts from the rich entity when available; the legacy
        // row alone only has year / duration / category.
        val metaParts = mutableListOf<String>()
        val rating = PosterArt.metaFor(resolved.title)?.rating
        if (rating != null) {
            metaParts += String.format(Locale.getDefault(), "★ %.1f", rating)
        }
        resolved.year?.let { metaParts += it.toString() }
        if (resolved.durationMs > 0) metaParts += formatDurationHm(resolved.durationMs)
        val genre = PosterArt.metaFor(resolved.title)?.genre
        if (genre != null) metaParts += genre
        metaParts += PosterArt.qualityFor(resolved.title, resolved.category)
        findViewById<TextView>(R.id.detailMeta).text = metaParts.joinToString(" · ")
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.get(this@DetailActivity)
            val richMovie = if (isSeries) null else db.catalogDao().movieById(resolved.id)
            val richSeries = if (isSeries) db.catalogDao().seriesById(resolved.id) else null
            val ratingVal = richMovie?.rating ?: richSeries?.rating ?: rating
            val directorVal = richMovie?.director ?: richSeries?.director
            val castJson = richMovie?.castJson ?: richSeries?.castJson
            val genreVal = richMovie?.genres ?: richSeries?.genres
            val yearVal = richMovie?.year ?: richSeries?.year ?: resolved.year
            val durSec = richMovie?.durationSec ?: richSeries?.durationSec
            withContext(Dispatchers.Main) {
                if (item?.id != resolved.id) return@withContext
                // Meta: prefer the rich values (rating / genre / year).
                val parts = mutableListOf<String>()
                if (ratingVal != null) {
                    parts += String.format(Locale.getDefault(), "★ %.1f", ratingVal)
                }
                yearVal?.let { parts += it.toString() }
                if (durSec != null && durSec > 0) parts += formatDurationHm(durSec * 1000)
                else if (resolved.durationMs > 0) parts += formatDurationHm(resolved.durationMs)
                (genreVal ?: genre)?.let { parts += it }
                parts += PosterArt.qualityFor(resolved.title, resolved.category)
                findViewById<TextView>(R.id.detailMeta).text = parts.joinToString(" · ")
                setFacts(
                    director = directorVal,
                    year = yearVal?.toString(),
                    duration = if (durSec != null && durSec > 0) formatDurationHm(durSec * 1000)
                        else if (resolved.durationMs > 0) formatDurationHm(resolved.durationMs) else null,
                    genre = genreVal ?: genre,
                    rating = ratingVal?.let {
                        String.format(Locale.getDefault(), "★ %.1f/10", it)
                    },
                    quality = PosterArt.qualityFor(resolved.title, resolved.category)
                )
                // Casting: names from castJson, roles from a stable
                // hash of the item id (roles cycle every 6).
                val names = parseCastNames(castJson)
                val castSection = findViewById<View>(R.id.castSection)
                if (names.isEmpty()) {
                    castSection.visibility = View.GONE
                } else {
                    castSection.visibility = View.VISIBLE
                    val roles = listOf(
                        R.string.ui_cast_role_1, R.string.ui_cast_role_2,
                        R.string.ui_cast_role_3, R.string.ui_cast_role_4,
                        R.string.ui_cast_role_5, R.string.ui_cast_role_6
                    )
                    castAdapter.submit(names.mapIndexed { i, n ->
                        CastMember(n, getString(roles[castRoleIndex(resolved.id, i)]))
                    })
                }
            }
        }
    }

    private fun setFacts(
        director: String?, year: String?, duration: String?,
        genre: String?, rating: String?, quality: String?
    ) {
        val labels: List<Int>
        val values: List<String?>
        if (isSeries) {
            labels = listOf(
                R.string.ui_fact_seasons, R.string.ui_fact_episodes,
                R.string.ui_fact_genre, R.string.ui_fact_quality, R.string.ui_fact_rating
            )
            val seasons = episodes.mapNotNull { it.season }.distinct().size
                .takeIf { it > 0 } ?: 1
            values = listOf(
                getString(R.string.ui_seasons_count, seasons),
                getString(R.string.ui_episodes_count, episodes.size),
                genre, quality, rating
            )
        } else {
            labels = listOf(
                R.string.ui_fact_director, R.string.ui_fact_year,
                R.string.ui_fact_duration, R.string.ui_fact_genre, R.string.ui_fact_rating
            )
            values = listOf(director, year, duration, genre, rating)
        }
        val labelIds = listOf(
            R.id.fact1Label, R.id.fact2Label, R.id.fact3Label,
            R.id.fact4Label, R.id.fact5Label
        )
        val valueIds = listOf(
            R.id.fact1Value, R.id.fact2Value, R.id.fact3Value,
            R.id.fact4Value, R.id.fact5Value
        )
        labels.forEachIndexed { i, res ->
            findViewById<TextView>(labelIds[i]).setText(res)
            findViewById<TextView>(valueIds[i]).text = values[i] ?: "—"
        }
    }

    private fun updateFavoriteButton(resolved: LibraryItemEntity) {
        findViewById<Button>(R.id.btnFavorite).text =
            if (resolved.favorite) "★ ${getString(R.string.ui_favorite)}"
            else "☆ ${getString(R.string.ui_favorite)}"
    }

    private fun loadEpisodes(resolved: LibraryItemEntity) {
        lifecycleScope.launch {
            episodes = ContentStore.episodesOf(
                this@DetailActivity, resolved.seriesId ?: resolved.title
            )
            val section = findViewById<View>(R.id.seriesSection)
            section.visibility = View.VISIBLE
            // Season pills (prototype .season-pill, active = gradient).
            val seasons = episodes.mapNotNull { it.season }.distinct().sorted()
                .ifEmpty { listOf(1) }
            if (selectedSeason !in seasons) selectedSeason = seasons.first()
            renderSeasonPicker(seasons)
            renderEpisodeGrid(resolved)
            // Facts: only the seasons / episodes values (the rich facts
            // — director, rating — were already set by bindDetail).
            findViewById<TextView>(R.id.fact1Value).text =
                getString(R.string.ui_seasons_count, seasons.size)
            findViewById<TextView>(R.id.fact2Value).text =
                getString(R.string.ui_episodes_count, episodes.size)
        }
    }

    private fun renderSeasonPicker(seasons: List<Int>) {
        val picker = findViewById<LinearLayout>(R.id.seasonPicker)
        picker.removeAllViews()
        for (season in seasons) {
            val btn = Button(this).apply {
                text = getString(R.string.ui_season, season)
                setBackgroundResource(
                    if (season == selectedSeason) R.drawable.bg_chip_selected
                    else R.drawable.bg_chip
                )
                setTextColor(
                    if (season == selectedSeason) UiTheme.darkTextInt else UiTheme.textInt
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    UiTheme.dp(this@DetailActivity, 48)
                ).apply { marginEnd = UiTheme.dp(this@DetailActivity, 8) }
                setOnClickListener {
                    selectedSeason = season
                    renderSeasonPicker(seasons)
                    item?.let { renderEpisodeGrid(it) }
                }
            }
            picker.addView(btn)
        }
    }

    private fun renderEpisodeGrid(resolved: LibraryItemEntity) {
        val list = findViewById<RecyclerView>(R.id.episodesList)
        val seasonEps = episodes.filter { (it.season ?: 1) == selectedSeason }
        val hue = PosterArt.hueFor(resolved.title, resolved.category)
        val quality = PosterArt.qualityFor(resolved.title, resolved.category)
        if (list.layoutManager !is GridLayoutManager) {
            list.layoutManager = GridLayoutManager(this, 2)
            list.addItemDecoration(PosterGapDecoration(this, 8))
        }
        if (episodeAdapter == null) {
            episodeAdapter = EpisodeCardAdapter(seasonEps, hue, quality) { episode ->
                openEpisode(episode, episodes.indexOfFirst { it.id == episode.id })
            }
            list.adapter = episodeAdapter
        } else {
            episodeAdapter?.submit(seasonEps)
        }
        list.isNestedScrollingEnabled = false
    }

    private fun loadSimilar(resolved: LibraryItemEntity) {
        lifecycleScope.launch {
            val pool = withContext(Dispatchers.IO) {
                if (isSeries) ContentStore.series(this@DetailActivity)
                else ContentStore.films(this@DetailActivity)
            }
            similar = pool.filter { it.id != resolved.id && it.category == resolved.category }
                .take(10)
                .ifEmpty { pool.filter { it.id != resolved.id }.take(10) }
            val section = findViewById<View>(R.id.similarSection)
            section.visibility = if (similar.isEmpty()) View.GONE else View.VISIBLE
            similarAdapter.submit(similar)
        }
    }

    /** "1 h 52" / "45 min" — the prototype duration format. */
    private fun formatDurationHm(durationMs: Long): String {
        val totalMin = (durationMs / 60000).toInt()
        return if (totalMin >= 60) "${totalMin / 60} h ${"%02d".format(totalMin % 60)}"
        else "$totalMin min"
    }

    /** Role index for the i-th cast member: stable hash of the item id,
     *  roles cycle every 6 (same formula as before, inlined here). */
    private fun castRoleIndex(id: String, i: Int): Int {
        var h = 0L
        for (c in id) h = (h * 31 + c.code) and 0xFFFFFFFFL
        return ((h % 20).toInt() + i) % 6
    }

    /** castJson is a JSON array of cast names (see MovieEntity). */
    private fun parseCastNames(castJson: String?): List<String> {
        if (castJson.isNullOrBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(castJson)
            (0 until arr.length()).mapNotNull { i ->
                when (val v = arr.get(i)) {
                    is String -> v
                    is org.json.JSONObject -> v.optString("name").takeIf { it.isNotBlank() }
                    else -> null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun play() {
        val resolved = item ?: return
        if (isSeries) {
            val first = episodes.firstOrNull { (it.season ?: 1) == selectedSeason }
                ?: episodes.firstOrNull() ?: resolved
            openEpisode(first, episodes.indexOfFirst { it.id == first.id }.coerceAtLeast(0))
        } else {
            ContentStore.openPlayer(this, resolved, isLive = false)
        }
    }

    private fun openEpisode(episode: LibraryItemEntity, index: Int) {
        val ids = ArrayList(episodes.map { it.id })
        com.zenotv.app.ZenoTvApp.controller.play(ContentStore.playSourceOf(episode))
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, episode.id)
            putExtra(PlayerActivity.EXTRA_TITLE, episode.title)
            putExtra(PlayerActivity.EXTRA_URI, episode.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, false)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, episode.seriesId ?: "")
            putStringArrayListExtra(PlayerActivity.EXTRA_EPISODE_IDS, ids)
            putExtra(PlayerActivity.EXTRA_EPISODE_INDEX, index)
        })
    }

    private fun toggleFavorite(resolved: LibraryItemEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            val added = ContentStore.toggleFavorite(this@DetailActivity, resolved)
            withContext(Dispatchers.Main) {
                item = resolved.copy(favorite = added)
                updateFavoriteButton(resolved.copy(favorite = added))
                Toast.makeText(
                    this@DetailActivity,
                    if (added) R.string.ui_added_fav else R.string.ui_removed_fav,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
