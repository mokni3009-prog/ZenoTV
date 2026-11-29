package com.zenotv.app.ui

import android.content.Context
import android.content.Intent
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.player.PlaySource

/**
 * Read model for the UI layer: merged content of the ENABLED profiles
 * only (BUILD_SPEC §5 — disabled profiles contribute nothing), with
 * §41 overrides (hidden / moved / reordered) applied at display time.
 * Rows show the name only — no quality badges, no counters, no
 * "EN LECTURE", no "Masqué" tag (hidden = dimmed, at the bottom).
 */
object ContentStore {

    suspend fun sources(context: Context): List<PlaylistSourceEntity> =
        AppDatabase.get(context).libraryDao().sources()

    suspend fun enabledSources(context: Context): List<PlaylistSourceEntity> =
        sources(context).filter { it.enabled }

    suspend fun hasAnySource(context: Context): Boolean = sources(context).isNotEmpty()

    suspend fun hasEnabledSource(context: Context): Boolean =
        enabledSources(context).isNotEmpty()

    private suspend fun enabledItems(context: Context): List<LibraryItemEntity> {
        val dao = AppDatabase.get(context).libraryDao()
        val enabledIds = enabledSources(context).map { it.id }.toSet()
        if (enabledIds.isEmpty()) return emptyList()
        return dao.all().filter { it.sourceId in enabledIds }
    }

    suspend fun channels(context: Context): List<LibraryItemEntity> =
        enabledItems(context).filter { it.kind == ContentKind.CHANNEL.name }

    /** Visible channels: hidden ones are excluded (also from zapping). */
    suspend fun visibleChannels(context: Context): List<LibraryItemEntity> {
        val hidden = ManageStore.hiddenChannels(context)
        return channels(context).filter { it.id !in hidden }
    }

    suspend fun films(context: Context): List<LibraryItemEntity> =
        enabledItems(context).filter { it.kind == ContentKind.FILM.name }

    suspend fun series(context: Context): List<LibraryItemEntity> =
        enabledItems(context).filter {
            it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name
        }.groupBy { it.seriesId ?: it.title }
            .map { (key, eps) ->
                val first = eps.first()
                first.copy(
                    id = "series-$key", kind = ContentKind.SERIES.name,
                    title = key, seriesId = key
                )
            }

    suspend fun episodesOf(context: Context, seriesId: String): List<LibraryItemEntity> =
        enabledItems(context).filter {
            (it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name) &&
                (it.seriesId == seriesId || it.title == seriesId)
        }

    suspend fun favorites(context: Context): List<LibraryItemEntity> =
        AppDatabase.get(context).libraryDao().favorites()
            .filter { item ->
                val enabledIds = enabledSources(context).map { it.id }.toSet()
                item.sourceId == null || item.sourceId in enabledIds
            }

    suspend fun toggleFavorite(context: Context, item: LibraryItemEntity): Boolean {
        val next = !item.favorite
        AppDatabase.get(context).libraryDao().setFavorite(item.id, next)
        return next
    }

    /** Packages of one kind ("Toutes" first), user order applied,
     *  hidden packages at the bottom (dimmed), user packages included. */
    fun packagesFor(
        context: Context,
        items: List<LibraryItemEntity>,
        includeHiddenAtBottom: Boolean = true
    ): List<String> {
        val moves = ManageStore.channelMoves(context)
        val names = items.map { moves[it.id] ?: (it.category ?: "") }
            .filter { it.isNotBlank() }.distinct().toMutableList()
        names += ManageStore.userPackages(context).filter { it !in names }
        val order = ManageStore.packageOrder(context)
        val ordered = names.sortedWith(compareBy { order.indexOf(it).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE })
        val hidden = ManageStore.hiddenPackages(context)
        return if (!includeHiddenAtBottom) ordered.filter { it !in hidden }
        else ordered.sortedBy { it in hidden }
    }

    fun itemsInPackage(
        context: Context,
        items: List<LibraryItemEntity>,
        packageName: String
    ): List<LibraryItemEntity> {
        val moves = ManageStore.channelMoves(context)
        return items.filter { (moves[it.id] ?: (it.category ?: "")) == packageName }
    }

    /** Channels of a package, visible first (hidden at the bottom, dimmed). */
    fun visibleFirstChannels(context: Context, items: List<LibraryItemEntity>): List<LibraryItemEntity> {
        val hidden = ManageStore.hiddenChannels(context)
        return items.sortedBy { it.id in hidden }
    }

    /** [channelNumber] is the 1-based number in the visible channel
     *  list (plan §36) — the number the remote digits zap to. */
    fun playSourceOf(
        item: LibraryItemEntity,
        isLive: Boolean = false,
        channelNumber: Int? = null
    ): PlaySource =
        PlaySource(
            id = item.id, uri = item.uri, title = item.title,
            isLive = isLive || item.kind == ContentKind.CHANNEL.name,
            seriesId = item.seriesId, season = item.season,
            episodeIndex = item.episode ?: -1,
            channelNumber = channelNumber
        )

    /** Visible channels as numbered play sources (1-based, same order
     *  as [channelByNumber]) for the controller's zap / digit list. */
    suspend fun channelPlaySources(context: Context): List<PlaySource> =
        visibleChannels(context).mapIndexed { index, channel ->
            playSourceOf(channel, isLive = true, channelNumber = index + 1)
        }

    /** Start playback, then open the full player. */
    fun openPlayer(context: Context, item: LibraryItemEntity, isLive: Boolean = false) {
        if (!UiSession.heavyActionAllowed()) return
        UiSession.previousChannelId = UiSession.currentChannelId?.takeIf { it != item.id }
        UiSession.currentChannelId = item.id
        UiSession.currentChannelTitle = item.title
        ZenoTvApp.controller.play(playSourceOf(item, isLive))
        context.startActivity(Intent(context, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, item.id)
            putExtra(PlayerActivity.EXTRA_TITLE, item.title)
            putExtra(PlayerActivity.EXTRA_URI, item.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, playSourceOf(item, isLive).isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, item.seriesId ?: "")
        })
    }

    /** Channel number entry (OSD): 1-based position in the visible list. */
    suspend fun channelByNumber(context: Context, number: Int): LibraryItemEntity? =
        visibleChannels(context).getOrNull(number - 1)
}
