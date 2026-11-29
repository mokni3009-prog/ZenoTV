package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.LibraryItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Film / series detail — UI_SPEC §3.6/§3.7: backdrop + poster + big
 * title + rating/year/duration/genres + director/cast + full synopsis
 * + Lecture + Favori + "+" (Ma liste) + similar row; series adds a
 * season picker + episode list (tap an episode = play it, next episode
 * auto-plays). Back returns to Movies/Séries with the item selected.
 * First focus: Lecture.
 *
 * Honest limits: M3U sources carry no rating, director, cast or
 * genres, so those lines stay hidden instead of showing invented data.
 * "Ma liste" (+) is kept as in the prototype (open point §3.6: no
 * screen shows "Ma liste" yet).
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

    private lateinit var btnPlay: Button
    private lateinit var similarStrip: RecyclerView

    private val similarAdapter = PosterAdapter(
        emptyList(), null,
        onClick = { similarItem ->
            startActivity(Intent(this@DetailActivity, DetailActivity::class.java).apply {
                putExtra(EXTRA_ITEM_ID, similarItem.id)
                putExtra(EXTRA_IS_SERIES, similarItem.kind == ContentKind.SERIES.name)
            })
            finish()
        }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isSeries = intent.getBooleanExtra(EXTRA_IS_SERIES, false)
        setContentView(R.layout.activity_detail)
        SideRail.bind(
            this,
            if (isSeries) RailSection.SERIES else RailSection.MOVIES,
            collapsed = true
        )

        btnPlay = findViewById(R.id.btnPlay)
        similarStrip = findViewById(R.id.similarStrip)
        similarStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        similarStrip.adapter = similarAdapter
        similarStrip.addItemDecoration(PosterGapDecoration(this, 14))

        btnPlay.setOnClickListener { play() }
        findViewById<View>(R.id.btnFavorite).setOnClickListener {
            item?.let { toggleFavorite(it) }
        }
        findViewById<View>(R.id.btnMyList).setOnClickListener {
            item?.let {
                val added = ManageStore.toggleMyList(this, it.id)
                Toast.makeText(
                    this,
                    if (added) R.string.ui_added_my_list else R.string.ui_removed_my_list,
                    Toast.LENGTH_SHORT
                ).show()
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
            bindDetail(resolved)
            if (isSeries) loadEpisodes(resolved)
            loadSimilar(resolved)
        }
    }

    private fun bindDetail(resolved: LibraryItemEntity) {
        findViewById<TextView>(R.id.detailTitle).text = resolved.title
        findViewById<TextView>(R.id.detailPosterInitials).text =
            resolved.title.split(" ").filter { it.isNotBlank() }
                .take(2).joinToString("") { it.first().uppercaseChar().toString() }
        val metaParts = mutableListOf<String>()
        resolved.year?.let { metaParts += it.toString() }
        if (resolved.durationMs > 0) {
            metaParts += "%d min".format(resolved.durationMs / 60000)
        }
        resolved.category?.let { metaParts += it }
        findViewById<TextView>(R.id.detailMeta).text = metaParts.joinToString(" · ")
        // No director / cast / genres in M3U data: hide, don't invent.
        findViewById<TextView>(R.id.detailDirector).visibility = View.GONE
        findViewById<TextView>(R.id.detailCast).visibility = View.GONE
        findViewById<TextView>(R.id.detailSynopsis).text = resolved.synopsis ?: ""
        updateFavoriteButton(resolved)
    }

    private fun updateFavoriteButton(resolved: LibraryItemEntity) {
        findViewById<Button>(R.id.btnFavorite).text =
            if (resolved.favorite) "★ ${getString(R.string.ui_favorite)}"
            else getString(R.string.ui_favorite)
    }

    private fun loadEpisodes(resolved: LibraryItemEntity) {
        lifecycleScope.launch {
            episodes = ContentStore.episodesOf(
                this@DetailActivity, resolved.seriesId ?: resolved.title
            )
            val section = findViewById<View>(R.id.seriesSection)
            section.visibility = View.VISIBLE
            // Seasons are not carried by M3U data: a single season.
            val picker = findViewById<LinearLayout>(R.id.seasonPicker)
            picker.removeAllViews()
            val seasonBtn = Button(this@DetailActivity).apply {
                text = getString(R.string.ui_season, 1)
                setBackgroundResource(R.drawable.bg_chip_selected)
                setTextColor(UiTheme.darkTextInt)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    UiTheme.dp(this@DetailActivity, 48)
                )
            }
            picker.addView(seasonBtn)
            val list = findViewById<RecyclerView>(R.id.episodesList)
            list.layoutManager = LinearLayoutManager(this@DetailActivity)
            list.adapter = EpisodeAdapter(episodes) { episode, index ->
                openEpisode(episode, index)
            }
            list.isNestedScrollingEnabled = false
        }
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
            similarAdapter.submit(similar, null)
        }
    }

    private fun play() {
        val resolved = item ?: return
        if (isSeries) {
            val first = episodes.firstOrNull() ?: resolved
            openEpisode(first, 0)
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
