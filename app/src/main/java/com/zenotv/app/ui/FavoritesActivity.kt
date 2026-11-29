package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.LibraryItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Favori — UI_SPEC §3.10: 3 separate columns — favourite channels
 * (with preview) / favourite films / favourite series. Star removes
 * instantly. Empty section: "Aucun favori" + button to its screen.
 * First focus: first favourite channel (or its go-to button).
 * Preview: rings + channel initials + name only (no programme line —
 * EPG removed). Rail collapsed to 62dp.
 */
class FavoritesActivity : FullScreenActivity() {

    private lateinit var favChannelsList: RecyclerView
    private lateinit var favFilmsList: RecyclerView
    private lateinit var favSeriesList: RecyclerView
    private lateinit var previewSurface: SurfaceView
    private lateinit var previewName: TextView

    private var favChannels: List<LibraryItemEntity> = emptyList()
    private var selectedChannel: LibraryItemEntity? = null
    private var openingPlayer = false

    private val channelsAdapter = ChannelRowAdapter(
        emptyList(), null,
        onClick = { item -> onChannelClick(item) },
        onStar = { item -> removeFavorite(item) },
        onLongPress = { item -> openChannelMenu(item) }
    )
    private val filmsAdapter = ChannelRowAdapter(
        emptyList(), null,
        onClick = { item -> openDetail(item, isSeries = false) },
        onStar = { item -> removeFavorite(item) }
    )
    private val seriesAdapter = ChannelRowAdapter(
        emptyList(), null,
        onClick = { item -> openDetail(item, isSeries = true) },
        onStar = { item -> removeFavorite(item) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_favorites)
        SideRail.bind(this, RailSection.FAVORITES, collapsed = true)

        favChannelsList = findViewById(R.id.favChannelsList)
        favFilmsList = findViewById(R.id.favFilmsList)
        favSeriesList = findViewById(R.id.favSeriesList)
        previewSurface = findViewById(R.id.favPreviewSurface)
        previewName = findViewById(R.id.favPreviewName)

        favChannelsList.layoutManager = LinearLayoutManager(this)
        favChannelsList.adapter = channelsAdapter
        favFilmsList.layoutManager = LinearLayoutManager(this)
        favFilmsList.adapter = filmsAdapter
        favSeriesList.layoutManager = LinearLayoutManager(this)
        favSeriesList.adapter = seriesAdapter

        previewSurface.setOnClickListener {
            selectedChannel?.let { ContentStore.openPlayer(this, it, isLive = true) }
        }
        findViewById<View>(R.id.btnGoLive).setOnClickListener { goTo(LiveTvActivity::class.java) }
        findViewById<View>(R.id.btnGoMovies).setOnClickListener {
            startActivity(Intent(this, VodActivity::class.java).apply {
                putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_MOVIES)
            })
        }
        findViewById<View>(R.id.btnGoSeries).setOnClickListener {
            startActivity(Intent(this, VodActivity::class.java).apply {
                putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_SERIES)
            })
        }
        installDoubleBackExit()
        load()
    }

    override fun firstFocusableView(): View = favChannelsList

    override fun onResume() {
        super.onResume()
        openingPlayer = false
        load()
        favChannelsList.post {
            val target = favChannelsList.layoutManager?.findViewByPosition(0)
                ?: findViewById<View>(R.id.btnGoLive)
            target?.requestFocus()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!openingPlayer) {
            try { ZenoTvApp.controller.pause() } catch (_: Exception) {}
        }
    }

    private fun goTo(target: Class<*>) {
        startActivity(Intent(this, target).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        })
    }

    private fun load() {
        lifecycleScope.launch {
            val favs = withContext(Dispatchers.IO) {
                ContentStore.favorites(this@FavoritesActivity)
            }
            favChannels = favs.filter { it.kind == ContentKind.CHANNEL.name }
            val films = favs.filter { it.kind == ContentKind.FILM.name }
            val series = favs.filter {
                it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name
            }
            channelsAdapter.submit(favChannels, selectedChannel?.id)
            filmsAdapter.submit(films, null)
            seriesAdapter.submit(series, null)
            findViewById<View>(R.id.favChannelsEmpty).visibility =
                if (favChannels.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.favFilmsEmpty).visibility =
                if (films.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.favSeriesEmpty).visibility =
                if (series.isEmpty()) View.VISIBLE else View.GONE
            if (selectedChannel?.id !in favChannels.map { it.id }) {
                selectedChannel = favChannels.firstOrNull()
            }
            selectedChannel?.let { previewChannel(it) }
                ?: run {
                    previewName.text = ""
                }
        }
    }

    private fun onChannelClick(item: LibraryItemEntity) {
        if (item.id == selectedChannel?.id) {
            openingPlayer = true
            ContentStore.openPlayer(this, item, isLive = true)
        } else {
            previewChannel(item)
        }
    }

    private fun previewChannel(item: LibraryItemEntity) {
        selectedChannel = item
        channelsAdapter.submit(favChannels, item.id)
        previewName.text = item.title
        previewName.isSelected = true
        ZenoTvApp.controller.attachSurface(previewSurface)
        ZenoTvApp.controller.play(ContentStore.playSourceOf(item, isLive = true))
    }

    private fun removeFavorite(item: LibraryItemEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            ContentStore.toggleFavorite(this@FavoritesActivity, item)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@FavoritesActivity,
                    R.string.ui_removed_fav, Toast.LENGTH_SHORT
                ).show()
                load()
            }
        }
    }

    private fun openDetail(item: LibraryItemEntity, isSeries: Boolean) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_ITEM_ID, item.id)
            putExtra(DetailActivity.EXTRA_IS_SERIES, isSeries)
        })
    }

    private fun openChannelMenu(item: LibraryItemEntity) {
        Dialogs.showContextMenu(
            this, item.title,
            listOf(
                getString(R.string.ui_ctx_read) to {
                    openingPlayer = true
                    ContentStore.openPlayer(this, item, isLive = true)
                },
                getString(R.string.ui_ctx_info) to {
                    Dialogs.showInfo(this, item.title, null)
                },
                getString(R.string.ui_ctx_favorite) to { removeFavorite(item) }
            )
        )
    }
}
