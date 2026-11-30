package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.player.EngineRouter
import com.zenotv.app.player.EngineState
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
    private lateinit var previewArt: ImageView
    private lateinit var previewArtIni: TextView
    private lateinit var previewName: TextView

    private var favChannels: List<LibraryItemEntity> = emptyList()
    private var selectedChannel: LibraryItemEntity? = null
    private var openingPlayer = false
    /** T10: the three empty sections only show AFTER the first
     *  successful read (their XML defaults are already gone). */
    private var favLoaded = false

    private val channelsAdapter = ChannelRowAdapter(
        emptyList(), null,
        onClick = { item, _ -> onChannelClick(item) },
        onStar = { item -> removeFavorite(item) },
        onLongPress = { item -> openChannelMenu(item) }
    )
    // Prototype .fav-posters: poster grids (88px), not text rows.
    private val filmsAdapter = FavPosterAdapter(
        emptyList(),
        onClick = { item -> openDetail(item, isSeries = false) }
    )
    private val seriesAdapter = FavPosterAdapter(
        emptyList(),
        onClick = { item -> openDetail(item, isSeries = true) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_favorites)
        SideRail.bind(this, RailSection.FAVORITES, collapsed = true)

        favChannelsList = findViewById(R.id.favChannelsList)
        favFilmsList = findViewById(R.id.favFilmsList)
        favSeriesList = findViewById(R.id.favSeriesList)
        previewSurface = findViewById(R.id.favPreviewSurface)
        previewArt = findViewById(R.id.favPreviewArt)
        previewArtIni = findViewById(R.id.favPreviewArtIni)
        previewName = findViewById(R.id.favPreviewName)

        favChannelsList.layoutManager = LinearLayoutManager(this)
        favChannelsList.adapter = channelsAdapter
        // Poster grids: 88px posters, 4 per row in a ~370dp column.
        favFilmsList.layoutManager = GridLayoutManager(this, 4)
        favFilmsList.adapter = filmsAdapter
        favSeriesList.layoutManager = GridLayoutManager(this, 4)
        favSeriesList.adapter = seriesAdapter
        // Preview art covers the idle surface; hidden while Playing.
        lifecycleScope.launch {
            ZenoTvApp.controller.uiState.collect { state ->
                val playing = state.engineState is EngineState.Playing
                previewArt.visibility = if (playing) View.GONE else View.VISIBLE
                previewArtIni.visibility = if (playing) View.GONE else View.VISIBLE
            }
        }

        previewSurface.setOnClickListener {
            selectedChannel?.let {
                if (isPlayableChannel(it)) ContentStore.openPlayer(this, it, isLive = true)
                else noStreamToast()
            }
        }
        findViewById<View>(R.id.btnGoLive).setOnClickListener { goTo(LiveTvActivity::class.java) }
        findViewById<View>(R.id.btnGoMovies).setOnClickListener {
            startActivity(Intent(this, VodActivity::class.java).apply {
                putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_MOVIES)
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            })
        }
        findViewById<View>(R.id.btnGoSeries).setOnClickListener {
            startActivity(Intent(this, VodActivity::class.java).apply {
                putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_SERIES)
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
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
            // Favorites are user stars only — small by nature, but
            // capped at 500 (ContentStore.FAVORITE_CAP) so a corrupt
            // favorites table can never OOM this screen.
            val favs = try {
                withContext(Dispatchers.IO) {
                    ContentStore.favorites(this@FavoritesActivity)
                }
            } catch (t: Throwable) {
                // A read failure leaves the (already visible) empty
                // sections instead of killing the screen. Log only
                // the exception TYPE (never the message — it can
                // embed SQL).
                Log.e("Favorites", "read failed: ${t.javaClass.simpleName}")
                return@launch
            }
            favChannels = favs.filter { it.kind == ContentKind.CHANNEL.name }
            val films = favs.filter { it.kind == ContentKind.FILM.name }
            val series = favs.filter {
                it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name
            }
            favLoaded = true
            channelsAdapter.submit(favChannels, selectedChannel?.id)
            filmsAdapter.submit(films)
            seriesAdapter.submit(series)
            // Prototype .badge-cnt: count badges at the end of each head.
            findViewById<TextView>(R.id.favChannelsCount).text = favChannels.size.toString()
            findViewById<TextView>(R.id.favFilmsCount).text = films.size.toString()
            findViewById<TextView>(R.id.favSeriesCount).text = series.size.toString()
            findViewById<View>(R.id.favChannelsEmpty).visibility =
                if (favLoaded && favChannels.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.favFilmsEmpty).visibility =
                if (favLoaded && films.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.favSeriesEmpty).visibility =
                if (favLoaded && series.isEmpty()) View.VISIBLE else View.GONE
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
            // Second click: full player — but NEVER for a channel
            // with no stream (v1.0.4: the same phantom row that
            // crashed Live TV in v1.0.1 crashed from Favorites too,
            // which had no guard at all).
            if (!isPlayableChannel(item)) {
                noStreamToast()
                return
            }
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
        val hue = PosterArt.hueFor(item.title, item.category)
        previewArt.setImageDrawable(PosterArt.artDrawable(this, hue, 480, 208))
        previewArtIni.text = PosterArt.initialsFor(item.title, item.category)
        previewArt.visibility = View.VISIBLE
        previewArtIni.visibility = View.VISIBLE
        // Same guard as Live TV (v1.0.1 crash fix): never hand an
        // unplayable URI to an engine, and never let an engine
        // failure kill this activity.
        if (!isPlayableChannel(item)) {
            try { ZenoTvApp.controller.stop() } catch (_: Throwable) { }
            return
        }
        try {
            ZenoTvApp.controller.attachSurface(previewSurface)
            // T-28: a preview plays with the minimal buffer profile.
            ZenoTvApp.controller.play(
                ContentStore.playSourceOf(item, isLive = true), preview = true
            )
        } catch (t: Throwable) {
            try { ZenoTvApp.controller.stop() } catch (_: Throwable) { }
        }
    }

    /** True when the channel carries a stream address an engine may
     *  be handed (see EngineRouter.isPlayableUri). */
    private fun isPlayableChannel(item: LibraryItemEntity): Boolean =
        EngineRouter.isPlayableUri(item.uri)

    private fun noStreamToast() {
        Toast.makeText(this, R.string.error_play, Toast.LENGTH_SHORT).show()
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
                    if (!isPlayableChannel(item)) {
                        noStreamToast()
                        return@to
                    }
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
