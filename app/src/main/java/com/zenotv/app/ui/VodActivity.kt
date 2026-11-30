package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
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
import com.zenotv.app.data.PlaylistSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Movies / Séries — UI_SPEC §3.4/§3.5: packages list (left, the only
 * list) + big detail panel (top) + horizontal poster strip (bottom,
 * 2:3 posters, .9rem gap, rating badge, title cut with "..").
 * One tap on a poster opens the detail screen. J = strip ⇄ grid.
 * Long-press on a VOD package = manage sheet (§41, 4 options).
 * First focus: first package. Rail collapsed to 62dp.
 */
class VodActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_MOVIES = "movies"
        const val MODE_SERIES = "series"
    }

    private var isSeries = false
    private lateinit var packagesList: RecyclerView
    private lateinit var posterStrip: RecyclerView

    private var allItems: List<LibraryItemEntity> = emptyList()
    private var packages: List<String> = emptyList()
    private var filteredPackages: List<String> = emptyList()
    private var stripItems: List<LibraryItemEntity> = emptyList()
    private var selectedPackage: String? = null
    private var selectedItem: LibraryItemEntity? = null
    private var gridMode = false
    private var sourcesById: Map<String, PlaylistSourceEntity> = emptyMap()

    private val packageAdapter = PackageAdapter(
        emptyList(), null,
        onClick = { name -> selectPackage(name) },
        onLongPress = { name -> openVodPackageManage(name) }
    )
    private val posterAdapter = PosterAdapter(
        emptyList(), null,
        onClick = { item -> openDetail(item) },
        onLongPress = { item -> openItemMenu(item) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isSeries = intent.getStringExtra(EXTRA_MODE) == MODE_SERIES
        setContentView(R.layout.activity_vod)
        SideRail.bind(
            this,
            if (isSeries) RailSection.SERIES else RailSection.MOVIES,
            collapsed = true
        )

        packagesList = findViewById(R.id.packagesList)
        posterStrip = findViewById(R.id.posterStrip)

        packagesList.layoutManager = LinearLayoutManager(this)
        packagesList.adapter = packageAdapter
        posterStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        posterStrip.adapter = posterAdapter
        posterStrip.addItemDecoration(PosterGapDecoration(this, 14))

        // Prototype search box carries a 🔍 icon.
        findViewById<EditText>(R.id.searchPackages).hint =
            "🔍 " + getString(R.string.ui_search_hint)
        // Prototype action buttons carry their icon.
        findViewById<TextView>(R.id.btnFavorite).text =
            "☆ " + getString(R.string.ui_favorite)

        findViewById<EditText>(R.id.searchPackages).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                val q = s?.toString().orEmpty()
                filteredPackages = if (q.isBlank()) packages
                else packages.filter { it.contains(q, ignoreCase = true) }
                submitPackages()
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<View>(R.id.btnPlay).setOnClickListener { playSelected() }
        findViewById<View>(R.id.btnFavorite).setOnClickListener {
            selectedItem?.let { toggleFavorite(it) }
        }
        findViewById<View>(R.id.btnDetails).setOnClickListener {
            selectedItem?.let { openDetail(it) }
        }
        installDoubleBackExit()
        load()
    }

    override fun firstFocusableView(): View = packagesList

    /**
     * Movies and Séries share this activity, and the rail brings the
     * existing instance forward with FLAG_ACTIVITY_REORDER_TO_FRONT
     * — WITHOUT onNewIntent the tap did nothing at all: the old
     * Movies instance came forward with its old mode, so from the
     * user's point of view "Séries never opens" (v1.0.3, coach's
     * phone 2026-11-30). A new intent now switches the mode, resets
     * the selection, repaints the rail highlight and reloads.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newIsSeries = intent.getStringExtra(EXTRA_MODE) == MODE_SERIES
        if (newIsSeries != isSeries) {
            isSeries = newIsSeries
            selectedPackage = null
            selectedItem = null
            // The poster strip always re-opens in list mode: a grid
            // chosen in Movies must not leak into Séries (v1.0.4).
            gridMode = false
            posterStrip.layoutManager =
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            SideRail.refreshActive(
                this,
                if (isSeries) RailSection.SERIES else RailSection.MOVIES
            )
        }
        load()
    }

    override fun onResume() {
        super.onResume()
        load()
        packagesList.post {
            packagesList.layoutManager?.findViewByPosition(0)?.requestFocus()
        }
    }

    private fun load() {
        lifecycleScope.launch {
            sourcesById = withContext(Dispatchers.IO) {
                ContentStore.enabledSources(this@VodActivity).associateBy { it.id }
            }
            allItems = withContext(Dispatchers.IO) {
                if (isSeries) ContentStore.series(this@VodActivity)
                else ContentStore.films(this@VodActivity)
            }
            packages = ContentStore.packagesFor(this@VodActivity, allItems)
            filteredPackages = packages
            if (selectedPackage !in packages) selectedPackage = packages.firstOrNull()
            submitPackages()
            selectedPackage?.let { loadPackage(it, keepSelection = true) }
        }
    }

    private fun submitPackages() {
        packageAdapter.updateMeta(
            ManageStore.hiddenPackages(this),
            ManageStore.lockedPackages(this)
        )
        packageAdapter.submit(filteredPackages, selectedPackage)
    }

    private fun selectPackage(name: String) {
        if (name in ManageStore.lockedPackages(this) && UiPrefs.parentalEnabled) {
            Dialogs.requirePin(this) { doSelectPackage(name) }
            return
        }
        doSelectPackage(name)
    }

    private fun doSelectPackage(name: String) {
        selectedPackage = name
        submitPackages()
        loadPackage(name, keepSelection = false)
    }

    private fun loadPackage(packageName: String, keepSelection: Boolean) {
        val items = ContentStore.itemsInPackage(this, allItems, packageName)
        stripItems = items
        posterAdapter.submit(stripItems, selectedItem?.id)
        val keep = if (keepSelection) {
            stripItems.firstOrNull { it.id == selectedItem?.id }
        } else null
        val target = keep ?: stripItems.firstOrNull()
        if (target != null) selectItem(target) else updateDetailPanel(null)
    }

    private fun selectItem(item: LibraryItemEntity) {
        selectedItem = item
        posterAdapter.submit(stripItems, item.id)
        updateDetailPanel(item)
    }

    private fun updateDetailPanel(item: LibraryItemEntity?) {
        val title = findViewById<TextView>(R.id.detailTitle)
        val meta = findViewById<TextView>(R.id.detailMeta)
        val cast = findViewById<TextView>(R.id.detailCast)
        val director = findViewById<TextView>(R.id.detailDirector)
        val rating = findViewById<TextView>(R.id.detailRating)
        val quality = findViewById<TextView>(R.id.detailQuality)
        val synopsis = findViewById<TextView>(R.id.detailSynopsis)
        val position = findViewById<TextView>(R.id.detailPosition)
        val backdrop = findViewById<ImageView>(R.id.detailBackdrop)
        val backdropIni = findViewById<TextView>(R.id.detailBackdropIni)
        val profChip = findViewById<TextView>(R.id.detailProfChip)
        val playBtn = findViewById<TextView>(R.id.btnPlay)
        if (item == null) {
            title.text = ""
            meta.text = ""
            cast.visibility = View.GONE
            director.visibility = View.GONE
            rating.visibility = View.GONE
            quality.visibility = View.GONE
            synopsis.text = ""
            position.text = ""
            profChip.visibility = View.GONE
            backdropIni.text = ""
            return
        }
        title.text = item.title
        title.isSelected = true
        val idx = stripItems.indexOfFirst { it.id == item.id }
        position.text = getString(R.string.ui_position, idx + 1, stripItems.size)
        // Prototype backdrop: hue art + big serif initials + profile chip.
        val hue = PosterArt.hueFor(item.title, item.category)
        backdrop.setImageDrawable(PosterArt.artDrawable(this, hue, 640, 288))
        backdropIni.text = PosterArt.initialsFor(item.title, item.category)
        val profileName = sourcesById[item.sourceId]?.name
        if (profileName.isNullOrBlank()) profChip.visibility = View.GONE
        else {
            profChip.visibility = View.VISIBLE
            profChip.text = profileName
        }
        quality.visibility = View.GONE
        PosterArt.qualityFor(item.title, item.category)?.let { q ->
            quality.visibility = View.VISIBLE
            quality.text = q
        }
        playBtn.text = if (isSeries) {
            getString(R.string.ui_play_episode, 1)
        } else {
            "▶ " + getString(R.string.ui_play_film)
        }
        val metaParts = mutableListOf<String>()
        item.year?.let { metaParts += it.toString() }
        if (item.durationMs > 0) {
            metaParts += formatDurationHm(item.durationMs)
        }
        // Genre comes from the rich entity when available.
        val genreFromMeta = PosterArt.metaFor(item.title)?.genre
        if (genreFromMeta != null) metaParts += genreFromMeta
        if (isSeries) {
            lifecycleScope.launch {
                val eps = ContentStore.episodesOf(this@VodActivity, item.seriesId ?: item.title)
                withContext(Dispatchers.Main) {
                    if (selectedItem?.id == item.id) {
                        meta.text = (metaParts + getString(R.string.ui_episodes_count, eps.size))
                            .joinToString(" · ")
                    }
                }
            }
        }
        meta.text = metaParts.joinToString(" · ")
        synopsis.text = item.synopsis ?: ""
        // Rich credits (rating / director / cast) live in the new-model
        // entities, not in the legacy projection: read them directly.
        // Real M3U items have none — hide the lines, never invent.
        rating.visibility = View.GONE
        director.visibility = View.GONE
        cast.visibility = View.GONE
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.get(this@VodActivity)
            val richMovie = if (isSeries) null else db.catalogDao().movieById(item.id)
            val richSeries = if (isSeries) db.catalogDao().seriesById(item.id) else null
            val ratingVal = richMovie?.rating ?: richSeries?.rating
            val directorVal = richMovie?.director ?: richSeries?.director
            val castJson = richMovie?.castJson ?: richSeries?.castJson
            val genreVal = richMovie?.genres ?: richSeries?.genres
            withContext(Dispatchers.Main) {
                if (selectedItem?.id != item.id) return@withContext
                if (ratingVal != null) {
                    rating.visibility = View.VISIBLE
                    rating.text = String.format(Locale.getDefault(), "★ %.1f", ratingVal)
                }
                if (genreVal != null && genreFromMeta == null) {
                    meta.text = (metaParts + genreVal).joinToString(" · ")
                }
                if (!directorVal.isNullOrBlank()) {
                    director.visibility = View.VISIBLE
                    director.text = "${getString(R.string.ui_director)} : $directorVal"
                }
                val names = parseCastNames(castJson)
                if (names.isNotEmpty()) {
                    cast.visibility = View.VISIBLE
                    cast.text = "${getString(R.string.ui_cast)} : ${names.joinToString(", ")}"
                }
            }
        }
    }

    /** "1 h 52" / "45 min" — the prototype duration format. */
    private fun formatDurationHm(durationMs: Long): String {
        val totalMin = (durationMs / 60000).toInt()
        return if (totalMin >= 60) "${totalMin / 60} h ${"%02d".format(totalMin % 60)}"
        else "$totalMin min"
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

    private fun playSelected() {
        val item = selectedItem ?: return
        if (isSeries) {
            lifecycleScope.launch {
                val eps = ContentStore.episodesOf(
                    this@VodActivity, item.seriesId ?: item.title
                )
                val first = eps.firstOrNull() ?: item
                openEpisode(first, eps)
            }
        } else {
            ContentStore.openPlayer(this, item, isLive = false)
        }
    }

    private fun openEpisode(episode: LibraryItemEntity, episodes: List<LibraryItemEntity>) {
        val ids = ArrayList(episodes.map { it.id })
        val index = episodes.indexOfFirst { it.id == episode.id }.coerceAtLeast(0)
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

    private fun openDetail(item: LibraryItemEntity) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_ITEM_ID, item.id)
            putExtra(DetailActivity.EXTRA_IS_SERIES, isSeries)
        })
    }

    private fun toggleFavorite(item: LibraryItemEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            val added = ContentStore.toggleFavorite(this@VodActivity, item)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@VodActivity,
                    if (added) R.string.ui_added_fav else R.string.ui_removed_fav,
                    Toast.LENGTH_SHORT
                ).show()
                load()
            }
        }
    }

    private fun openItemMenu(item: LibraryItemEntity) {
        selectItem(item)
        Dialogs.showContextMenu(
            this, item.title,
            listOf(
                getString(R.string.ui_ctx_play) to { playSelected() },
                getString(R.string.ui_ctx_info) to {
                    Dialogs.showInfo(this, item.title, selectedPackage)
                },
                getString(R.string.ui_ctx_favorite) to { toggleFavorite(item) },
                getString(R.string.ui_ctx_mark_seen) to { markSeen(item) }
            )
        )
    }

    private fun markSeen(item: LibraryItemEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            com.zenotv.app.data.AppDatabase.get(this@VodActivity).libraryDao()
                .setResume(item.id, item.durationMs, true)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@VodActivity, R.string.ui_marked_seen, Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun openVodPackageManage(name: String) {
        ManageDialog(
            this,
            ManageDialog.Mode.VodPackage(
                name, packages,
                allItems.count { it.category == name }
            )
        ) { load() }.show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_J -> {
                    togglePosterView()
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    val focused = currentFocus
                    if (focused !is EditText) {
                        findViewById<EditText>(R.id.searchPackages).requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_G -> return true // sans effet
                KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_V -> {
                    selectedItem?.let { toggleFavorite(it) }
                    return true
                }
                KeyEvent.KEYCODE_I -> {
                    selectedItem?.let {
                        Dialogs.showInfo(this, it.title, selectedPackage)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun togglePosterView() {
        gridMode = !gridMode
        posterStrip.layoutManager = if (gridMode) {
            GridLayoutManager(this, 3)
        } else {
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        }
        posterAdapter.submit(stripItems, selectedItem?.id)
    }
}

/** 14dp (.9rem) gap between posters + .5rem side padding (UI_SPEC §3.4). */
class PosterGapDecoration(context: android.content.Context, gapDp: Int) :
    RecyclerView.ItemDecoration() {
    private val gap = UiTheme.dp(context, gapDp)
    private val side = UiTheme.dp(context, 8)

    override fun getItemOffsets(
        outRect: android.graphics.Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val pos = parent.getChildAdapterPosition(view)
        outRect.left = if (pos == 0) side else gap / 2
        outRect.right = gap / 2
    }
}
