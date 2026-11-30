package com.zenotv.app.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.data.PackageKind
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.data.SearchHistoryEntity
import com.zenotv.app.player.EngineRouter
import com.zenotv.app.player.EngineState
import com.zenotv.app.player.PlayerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live TV — UI_SPEC §3.3 + §0 correction: 3 columns — packages
 * (search) | channels (search) | preview = small 16:9 video window +
 * channel name BELOW it. First click on a channel = select + preview;
 * second click = full player (no time limit). Star = favourite.
 * Long-press 500ms = manage sheet (§41). J = list ⇄ grid.
 * Page↑/↓ = zapping. 0-9 = channel number (OSD, 2 s). C = search.
 * F / R / V = favourite. I = info sheet. G = no effect.
 * First focus: first package. Root screen: double-Back exit.
 *
 * v1.0.5 — paged reads: packages come from PackageEntity
 * ([ContentStore.uiPackages]), channels from a [PagedWindow] of
 * 200-row pages (never the whole library); counts from COUNT;
 * zapping / digit-zap walk indexed pages. The full channel list is
 * never built here — the full player rebuilds it itself
 * (PlayerActivity). «Toutes» (first row) pages over all enabled
 * profiles. When the database holds no content at all, the screen
 * shows an explicit empty state («Aucun profil actif» /
 * «Aucun contenu disponible.», tap = add a list) instead of
 * silent empty columns (v1.0.4 follow-up).
 */
class LiveTvActivity : FullScreenActivity() {

    private lateinit var packagesList: RecyclerView
    private lateinit var channelsList: RecyclerView
    private lateinit var previewSurface: SurfaceView
    private lateinit var previewArt: ImageView
    private lateinit var previewArtIni: TextView
    private lateinit var previewName: TextView
    private lateinit var channelOsd: TextView

    /** Clean loading / error text over the 16:9 preview window.
     *  Created in code (the layout file belongs to the UI team).
     *  The preview column NEVER shows the PosterArt initials
     *  placeholder («DINO» / «DI») as a video substitute — video,
     *  or this text state, nothing else. */
    private lateinit var previewStatus: TextView
    /** What the preview column shows right now. NO_STREAM sticks:
     *  no engine state may overwrite it with a loading spinner. */
    private enum class PreviewState { IDLE, LOADING, NO_STREAM, ERROR }
    private var previewState = PreviewState.IDLE

    /** Packages of the channel kind («Toutes» first). */
    private var uiPackages: List<ContentStore.UiPackage> = emptyList()
    private var packages: List<String> = emptyList()
    /** Package names without «Toutes» — manage dialogs must never
     *  offer to hide / reorder / lock the pseudo-package. */
    private var realPackageNames: List<String> = emptyList()
    private var filteredPackages: List<String> = emptyList()
    /** Sliding window over the selected package (null until loaded). */
    private var channelWindow: PagedWindow<LibraryItemEntity>? = null
    private val loadingChannelPages = mutableSetOf<Int>()
    /** Search mode: the list shows capped search results instead
     *  of the window (see [filterChannels]). */
    private var searchMode = false
    private var searchResults: List<LibraryItemEntity> = emptyList()
    private var selectedPackage: String? = null
    private var selectedUiPackage: ContentStore.UiPackage? = null
    private var selectedChannel: LibraryItemEntity? = null
    /** Absolute position of the selection in the window (kept
     *  across reloads; zapping moves from here). */
    private var selectedPosition: Int = 0
    private var sourcesById: Map<String, PlaylistSourceEntity> = emptyMap()
    private var gridMode = false
    private var openingPlayer = false
    /** Global empty state: 0 = content exists, 1 = profiles exist
     *  but none enabled, 2 = enabled profiles but zero rows. */
    private var globallyEmpty: Boolean = false
    private var globalEmptyKind: Int = 0
    /** Recency guard for package loads: onResume + onNewIntent +
     *  a tap can start three loads at once — only the newest may
     *  render, older ones abort after each IO await (a stale load
     *  used to overwrite the fresh window with an old selection). */
    private var packageLoadSeq = 0
    /** Last window build / page-0 load failed: [submitChannels]
     *  keeps the error text instead of the empty text until a
     *  later build succeeds. */
    private var loadError = false
    /** T10: the empty views only show AFTER the first successful
     *  load — never before the first read (a null window before
     *  the first build used to show a false "no channel"). */
    private var listsLoaded = false

    /** Log only the exception TYPE (never the message — it can
     *  embed SQL or a URL). */
    private fun logLoadFailure(t: Throwable) {
        Log.e("LiveTv", "read failed: ${t.javaClass.simpleName}")
    }

    private var osdDigits = ""
    private val osdHandler = Handler(Looper.getMainLooper())
    private val confirmOsd = Runnable { confirmOsdNumber() }

    private val packageAdapter = PackageAdapter(
        emptyList(), null,
        onClick = { name -> selectPackage(name) },
        onLongPress = { name -> openPackageManage(name) }
    )
    private val channelAdapter = ChannelRowAdapter(
        emptyList(), null,
        onClick = { item, position -> onChannelClick(item, position) },
        onStar = { item -> toggleFavorite(item) },
        onLongPress = { item -> openChannelManage(item) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live_tv)
        SideRail.bind(this, RailSection.LIVE, collapsed = true)

        packagesList = findViewById(R.id.packagesList)
        channelsList = findViewById(R.id.channelsList)
        previewSurface = findViewById(R.id.previewSurface)
        previewArt = findViewById(R.id.previewArt)
        previewArtIni = findViewById(R.id.previewArtIni)
        previewName = findViewById(R.id.previewChannelName)
        channelOsd = findViewById(R.id.channelOsd)

        packagesList.layoutManager = LinearLayoutManager(this)
        packagesList.adapter = packageAdapter
        channelsList.layoutManager = LinearLayoutManager(this)
        channelsList.adapter = channelAdapter
        // Prefetch the next page when scrolling near the end of
        // the loaded window (bind-triggered loads cover the rest).
        channelsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val last = lm.findLastVisibleItemPosition()
                if (last >= 0) ensureChannelPage(last / ContentStore.PAGE_SIZE + 1)
            }
        })

        // Prototype search boxes carry a 🔍 icon.
        val searchHint = "🔍 " + getString(R.string.ui_search_hint)
        findViewById<EditText>(R.id.searchPackages).hint = searchHint
        findViewById<EditText>(R.id.searchChannels).hint = searchHint

        findViewById<EditText>(R.id.searchPackages).addTextChangedListener(simpleWatcher {
            filterPackages(it)
        })
        findViewById<EditText>(R.id.searchChannels).addTextChangedListener(simpleWatcher {
            filterChannels(it)
        })
        // Empty state is tappable: it opens the add-list screen.
        val goAddList = {
            if (globallyEmpty) {
                startActivity(Intent(this, AddListActivity::class.java))
            }
        }
        findViewById<TextView>(R.id.packagesEmpty).setOnClickListener { goAddList() }
        findViewById<TextView>(R.id.channelsEmpty).setOnClickListener { goAddList() }
        // Preview status text (created in code — the layout file
        // belongs to the UI team). It sits exactly over the 16:9
        // surface and is the ONLY non-video content ever shown in
        // the preview column: the hue-art + initials placeholder is
        // never shown here (it used to stay up as «DINO» / «DI»
        // while the engine died behind it).
        previewArt.visibility = View.GONE
        previewArtIni.visibility = View.GONE
        previewStatus = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 15f
            setTextColor(Color.parseColor("#93a7c9"))
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        (previewSurface.parent as? ConstraintLayout)?.addView(
            previewStatus,
            ConstraintLayout.LayoutParams(0, 0).apply {
                dimensionRatio = "H,16:9"
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            }
        )
        // Engine state drives the status: Playing hides it (the
        // video is visible), Preparing/Buffering shows
        // « Chargement… », an engine Error shows
        // « Lecture impossible ». GiveUp ends in Idle, so the error
        // ALSO arrives via the events flow below.
        lifecycleScope.launch {
            ZenoTvApp.controller.uiState.collect { state ->
                if (previewState == PreviewState.NO_STREAM) return@collect
                when (state.engineState) {
                    is EngineState.Playing -> setPreviewState(PreviewState.IDLE)
                    is EngineState.Error -> setPreviewState(PreviewState.ERROR)
                    is EngineState.Preparing, is EngineState.Buffering ->
                        if (previewState == PreviewState.IDLE) {
                            setPreviewState(PreviewState.LOADING)
                        }
                    else -> Unit
                }
            }
        }
        lifecycleScope.launch {
            ZenoTvApp.controller.events.collect { ev ->
                if (ev is PlayerController.UiEvent.Error) {
                    if (previewState != PreviewState.NO_STREAM) {
                        setPreviewState(PreviewState.ERROR)
                    }
                }
            }
        }
        previewSurface.setOnClickListener {
            val item = selectedChannel ?: return@setOnClickListener
            if (!isPlayableChannel(item)) {
                showNoStream()
                return@setOnClickListener
            }
            ContentStore.openPlayer(this, item, isLive = true)
        }
        installDoubleBackExit()
        load()
    }

    override fun firstFocusableView(): View = packagesList

    override fun onResume() {
        super.onResume()
        openingPlayer = false
        load()
        packagesList.post {
            packagesList.layoutManager?.findViewByPosition(0)?.requestFocus()
        }
    }

    override fun onStop() {
        super.onStop()
        // Preview audio must not leak into other screens — except when
        // the full player takes over the same stream.
        if (!openingPlayer) {
            try { ZenoTvApp.controller.pause() } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        osdHandler.removeCallbacks(confirmOsd)
        super.onDestroy()
    }

    private fun simpleWatcher(onText: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
            onText(s?.toString().orEmpty())
        }

        override fun afterTextChanged(s: Editable?) {}
    }

    private fun load() {
        lifecycleScope.launch {
            try {
                loadNow()
            } catch (t: Throwable) {
                // A read failure must never kill the screen or leave
                // it silently empty: say so, and let the next resume
                // retry (load() runs on every onResume).
                logLoadFailure(t)
                showLoadError()
            }
        }
    }

    private suspend fun loadNow() {
    sourcesById = withContext(Dispatchers.IO) {
        ContentStore.enabledSources(this@LiveTvActivity).associateBy { it.id }
    }
        if (!ContentStore.hasAnySource(this@LiveTvActivity)) {
            // No list at all: back to Add list.
            startActivity(Intent(this@LiveTvActivity, AddListActivity::class.java))
            finish()
            return
        }
        val pkgs = withContext(Dispatchers.IO) {
            ContentStore.uiPackages(this@LiveTvActivity, PackageKind.CHANNEL)
        }
        uiPackages = pkgs
        packages = pkgs.map { it.name }
        realPackageNames = pkgs.filter { !it.isAll }.map { it.name }
        filteredPackages = packages
        val totalAll = withContext(Dispatchers.IO) {
            ContentStore.countAll(this@LiveTvActivity, PackageKind.CHANNEL)
        }
        globallyEmpty = totalAll == 0
        globalEmptyKind = when {
            sourcesById.isEmpty() -> 1
            totalAll == 0 -> 2
            else -> 0
        }
        // T10: the data has arrived — the empty views may now
        // speak (both branches below are post-load states).
        listsLoaded = true
        if (selectedPackage !in packages) selectedPackage = packages.firstOrNull()
        if (globallyEmpty) {
            // Lists exist on paper but hold zero rows (an import
            // that died, a disabled profile): say so clearly,
            // never show silent empty columns.
            filteredPackages = emptyList()
            submitPackages()
            showGlobalEmpty()
            return
        }
        submitPackages()
        selectedPackage?.let { loadPackageChannelsNow(it, keepSelection = true) }
            ?: run {
                channelWindow = null
                submitChannels()
            }
    }

    /** Explicit empty state for a database with no content. */
    private fun showGlobalEmpty() {
        channelWindow = null
        searchMode = false
        searchResults = emptyList()
        loadError = false
        channelAdapter.submit(emptyList(), null, emptySet())
        selectedChannel = null
        previewName.text = ""
        setPreviewState(PreviewState.IDLE)
        findViewById<TextView>(R.id.packagesEmpty).apply {
            visibility = View.VISIBLE
            text = getString(
                if (globalEmptyKind == 1) R.string.ui_no_active_profile
                else R.string.ui_no_package_found
            )
        }
        findViewById<TextView>(R.id.channelsEmpty).apply {
            visibility = View.VISIBLE
            text = getString(
                if (globalEmptyKind == 1) R.string.ui_no_active_profile_desc
                else R.string.ui_no_content
            )
        }
    }

    /** Read failure (DB error, not empty data): explicit message
     *  in the channels column instead of a crash or a silent
     *  empty screen. Re-selecting the package or returning to
     *  this screen retries (load() runs on every onResume). */
    private fun showLoadError() {
        channelWindow = null
        searchMode = false
        searchResults = emptyList()
        loadError = true
        channelAdapter.submit(emptyList(), null, emptySet())
        selectedChannel = null
        previewName.text = ""
        setPreviewState(PreviewState.IDLE)
        findViewById<TextView>(R.id.channelsEmpty).apply {
            visibility = View.VISIBLE
            text = getString(R.string.ui_error_incomplete)
        }
    }

    private fun submitPackages() {
        packageAdapter.updateMeta(
            ManageStore.hiddenPackages(this),
            ManageStore.lockedPackages(this)
        )
        packageAdapter.submit(filteredPackages, selectedPackage)
        findViewById<TextView>(R.id.packagesEmpty).visibility =
            if (listsLoaded && filteredPackages.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun submitChannels() {
        if (searchMode) {
            channelAdapter.submit(
                searchResults,
                selectedChannel?.id,
                ManageStore.hiddenChannels(this)
            )
        } else {
            val w = channelWindow
            if (w != null) {
                channelAdapter.submitPaged(
                    w, selectedChannel?.id,
                    ManageStore.hiddenChannels(this), ::ensureChannelPage
                )
            } else {
                channelAdapter.submit(emptyList(), null, emptySet())
            }
        }
        val emptyView = findViewById<TextView>(R.id.channelsEmpty)
        when {
            searchMode -> {
                if (searchResults.isEmpty()) {
                    emptyView.text = getString(R.string.search_no_result)
                    emptyView.visibility = View.VISIBLE
                } else {
                    emptyView.visibility = View.GONE
                }
            }
            // A failed read keeps its error text until a later
            // build succeeds (see loadError).
            loadError -> emptyView.visibility = View.VISIBLE
            globallyEmpty -> emptyView.visibility = View.VISIBLE
            else -> {
                val total = channelWindow?.totalCount ?: 0
                // T10: a null window before the first build must
                // not show "no channel in this category".
                if (total == 0 && listsLoaded) {
                    emptyView.text = getString(R.string.ui_no_channel_in_category)
                    emptyView.visibility = View.VISIBLE
                } else {
                    emptyView.visibility = View.GONE
                }
            }
        }
    }

    /** Load one window page (deduped); rebind its rows when done.
     *  Called from the adapter (placeholder bind) and from the
     *  scroll listener (prefetch). */
    private fun ensureChannelPage(page: Int) {
        val w = channelWindow ?: return
        if (searchMode) return
        if (page < 0 || page * ContentStore.PAGE_SIZE >= w.totalCount) return
        if (w.isPageLoaded(page)) return
        if (!loadingChannelPages.add(page)) return
        lifecycleScope.launch {
            try {
                val before = w.totalCount
                val rows = withContext(Dispatchers.IO) { w.loadPage(page) }
                if (w.totalCount != before) {
                    channelAdapter.notifyDataSetChanged()
                } else if (rows.isNotEmpty()) {
                    channelAdapter.notifyItemRangeChanged(
                        page * ContentStore.PAGE_SIZE, rows.size
                    )
                }
            } catch (t: Throwable) {
                // A failed page must not kill the screen: the
                // placeholder stays and retries on the next bind /
                // scroll. Page 0 failing means nothing can show.
                logLoadFailure(t)
                if (page == 0) showLoadError()
            } finally {
                loadingChannelPages.remove(page)
            }
        }
    }

    private fun filterPackages(query: String) {
        filteredPackages = if (query.isBlank()) packages
        else packages.filter { it.contains(query, ignoreCase = true) }
        submitPackages()
    }

    /** Channel search: global, capped at 200 rows
     *  ([ContentStore.searchChannels]). The preview selection is
     *  untouched — filtering never restarts playback (v1.0.4). */
    private fun filterChannels(query: String) {
        if (query.isBlank()) {
            searchMode = false
            searchResults = emptyList()
            submitChannels()
            return
        }
        searchMode = true
        lifecycleScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    ContentStore.searchChannels(this@LiveTvActivity, query)
                }
                // Stale keystroke: a newer query already replaced this one.
                if (findViewById<EditText>(R.id.searchChannels).text.toString() != query) {
                    return@launch
                }
                searchResults = results
                submitChannels()
            } catch (t: Throwable) {
                // A failed search falls back to the package window
                // instead of stranding the list in search mode.
                logLoadFailure(t)
                searchMode = false
                searchResults = emptyList()
                submitChannels()
            }
        }
    }

    private fun selectPackage(name: String) {
        if (name in ManageStore.lockedPackages(this)) {
            if (UiPrefs.parentalEnabled) {
                Dialogs.requirePin(this) { doSelectPackage(name) }
                return
            }
        }
        doSelectPackage(name)
    }

    private fun doSelectPackage(name: String) {
        selectedPackage = name
        submitPackages()
        lifecycleScope.launch { loadPackageChannelsNow(name, keepSelection = false) }
    }

    /** Build the window for one package and select its first row
     *  (or keep the previous selection by position). Suspends —
     *  callers run it in a coroutine. Only the newest call may
     *  render ([packageLoadSeq]); older ones abort silently after
     *  each IO await. A build failure shows the load-error state
     *  instead of crashing or leaving a silent empty list. */
    private suspend fun loadPackageChannelsNow(packageName: String, keepSelection: Boolean) {
        val seq = ++packageLoadSeq
        searchMode = false
        searchResults = emptyList()
        selectedPackage = packageName
        selectedUiPackage = uiPackages.firstOrNull { it.name == packageName }
        val pkg = selectedUiPackage
        if (pkg == null) {
            channelWindow = null
            submitChannels()
            selectedChannel = null
            previewName.text = ""
            setPreviewState(PreviewState.IDLE)
            return
        }
        loadingChannelPages.clear()
        val w = try {
            withContext(Dispatchers.IO) {
                ContentStore.itemWindow(this@LiveTvActivity, pkg, applyUserOrder = true)
            }
        } catch (t: Throwable) {
            if (seq == packageLoadSeq) {
                logLoadFailure(t)
                showLoadError()
            }
            return
        }
        if (seq != packageLoadSeq) return
        channelWindow = w
        if (w.totalCount > 0) {
            try {
                withContext(Dispatchers.IO) { w.loadPage(0) }
            } catch (t: Throwable) {
                if (seq == packageLoadSeq) {
                    logLoadFailure(t)
                    showLoadError()
                }
                return
            }
            if (seq != packageLoadSeq) return
        }
        loadError = false
        submitChannels()
        val target: LibraryItemEntity?
        val targetPos: Int
        if (keepSelection && selectedChannel != null && w.totalCount > 0) {
            val pos = selectedPosition.coerceIn(0, w.totalCount - 1)
            val atPos = withContext(Dispatchers.IO) { w.itemAt(pos) }
            if (atPos != null && atPos.id == selectedChannel?.id) {
                target = atPos
                targetPos = pos
            } else {
                target = withContext(Dispatchers.IO) { w.itemAt(0) }
                targetPos = 0
            }
        } else {
            target = if (w.totalCount > 0) {
                withContext(Dispatchers.IO) { w.itemAt(0) }
            } else null
            targetPos = 0
        }
        if (seq != packageLoadSeq) return
        if (target != null) selectChannel(target, targetPos)
        else {
            selectedChannel = null
            previewName.text = ""
            setPreviewState(PreviewState.IDLE)
        }
    }

    private fun onChannelClick(item: LibraryItemEntity, position: Int) {
        if (item.id == selectedChannel?.id) {
            // Second click on the same channel: full player, no time limit.
            // Never open the player for a channel with no stream
            // (the phantom «dino» row): it used to crash in the full
            // player through the same unguarded play() path.
            if (!isPlayableChannel(item)) {
                showNoStream()
                return
            }
            openingPlayer = true
            ContentStore.openPlayer(this, item, isLive = true)
        } else {
            selectChannel(item, position)
        }
    }

    private fun selectChannel(item: LibraryItemEntity, position: Int = -1) {
        // T-134: a tap on a search result records the query in the
        // search history (one row per query, newest first, cap 50).
        // Recorded on selection, not per keystroke — keystrokes
        // would flood the table with prefixes ("b", "be", "bei").
        // The history dropdown (re-run + clear) is a UI addition
        // and waits for a coach decision; the data is here.
        if (searchMode) {
            val q = findViewById<EditText>(R.id.searchChannels).text.toString().trim()
            if (q.isNotEmpty()) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        try {
                            AppDatabase.get(this@LiveTvActivity)
                                .searchHistoryDao()
                                .upsert(SearchHistoryEntity(query = q))
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        if (item.id != selectedChannel?.id) {
            UiSession.previousChannelId = selectedChannel?.id ?: UiSession.previousChannelId
            UiSession.currentChannelId = item.id
            UiSession.currentChannelTitle = item.title
        }
        selectedChannel = item
        if (position >= 0) selectedPosition = position
        channelAdapter.updateSelection(item.id)
        previewName.text = item.title
        previewName.isSelected = true
        // The preview column NEVER shows the hue-art + initials
        // placeholder («DINO» / green «DI» circle): video, or a clean
        // text state. The art views stay GONE unconditionally.
        previewArt.visibility = View.GONE
        previewArtIni.visibility = View.GONE
        // Hand the controller the LOADED window only, numbered by
        // absolute package position (plan §36). The full player
        // rebuilds the full list itself (PlayerActivity), so the
        // window here only seeds preview zapping / CH PREV.
        val entries = channelWindow?.cachedEntries() ?: emptyList()
        if (entries.isNotEmpty()) {
            val sources = entries.map { (pos, ch) ->
                ContentStore.playSourceOf(ch, isLive = true, channelNumber = pos + 1)
            }
            ZenoTvApp.controller.setChannelList(
                sources,
                sources.firstOrNull { it.id == item.id }
            )
            // Seed CH PREV: the preview plays through play(), not
            // zapTo(), so the controller history starts empty —
            // the session's previous channel fills it.
            ZenoTvApp.controller.setPreviousChannel(
                UiSession.previousChannelId?.let { id ->
                    sources.firstOrNull { it.id == id }
                }
            )
        }
        val source = ContentStore.playSourceOf(item, isLive = true)
        if (!EngineRouter.isPlayable(source)) {
            // Phantom row (playlist name stored as a channel, empty /
            // scheme-less URI): show « Aucun flux » and stop any
            // previous preview — NEVER hand the URI to an engine.
            showNoStream()
            return
        }
        // Preview playback in the small 16:9 window (T-28: the
        // minimal buffer profile — the first frame arrives fast).
        // Any synchronous engine failure is caught here as a last
        // net (the controller already converts it to an error
        // event); it must never kill the activity.
        setPreviewState(PreviewState.LOADING)
        try {
            ZenoTvApp.controller.attachSurface(previewSurface)
            ZenoTvApp.controller.play(source, preview = true)
            // Neighbour preload for the selected channel (manifest
            // + first segments) — fast zapping from the preview.
            val selIndex = (channelWindow?.cachedEntries() ?: emptyList())
                .indexOfFirst { it.second.id == item.id }
            if (selIndex >= 0) ZenoTvApp.controller.preloadForSelection(selIndex)
        } catch (t: Throwable) {
            setPreviewState(PreviewState.ERROR)
            try { ZenoTvApp.controller.stop() } catch (_: Throwable) { }
        }
    }

    /** True when the channel carries a stream address an engine may
     *  be handed (see EngineRouter.isPlayableUri). */
    private fun isPlayableChannel(item: LibraryItemEntity): Boolean =
        EngineRouter.isPlayableUri(item.uri)

    /** Show the « no stream » state and stop any previous preview
     *  playback safely (audio must not leak from a dead channel). */
    private fun showNoStream() {
        try { ZenoTvApp.controller.stop() } catch (_: Throwable) { }
        setPreviewState(PreviewState.NO_STREAM)
    }

    private fun setPreviewState(state: PreviewState) {
        previewState = state
        // The initials placeholder is never a video substitute.
        previewArt.visibility = View.GONE
        previewArtIni.visibility = View.GONE
        previewStatus.text = when (state) {
            PreviewState.LOADING -> getString(R.string.ui_preview_loading)
            PreviewState.NO_STREAM -> getString(R.string.ui_preview_no_stream)
            PreviewState.ERROR -> getString(R.string.error_play)
            PreviewState.IDLE -> ""
        }
        previewStatus.visibility =
            if (state == PreviewState.IDLE) View.GONE else View.VISIBLE
    }

    private fun toggleFavorite(item: LibraryItemEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            val added = ContentStore.toggleFavorite(this@LiveTvActivity, item)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@LiveTvActivity,
                    if (added) R.string.ui_added_fav else R.string.ui_removed_fav,
                    Toast.LENGTH_SHORT
                ).show()
                load()
            }
        }
    }

    private fun openPackageManage(name: String) {
        lifecycleScope.launch {
            val pkg = uiPackages.firstOrNull { it.name == name }
            val count = if (pkg != null) withContext(Dispatchers.IO) {
                ContentStore.countPackageItems(this@LiveTvActivity, pkg)
            } else 0
            ManageDialog(
                this@LiveTvActivity,
                ManageDialog.Mode.Package(
                    name, realPackageNames, count
                )
            ) { load() }.show()
        }
    }

    private fun openChannelManage(item: LibraryItemEntity) {
        ManageDialog(
            this,
            ManageDialog.Mode.Channel(
                item, selectedPackage ?: "",
                // §41 dialogs operate on the LOADED window (≤600
                // rows) — a giant package's manage panels cannot
                // list rows that were never loaded (see report).
                channelWindow?.snapshot() ?: emptyList(),
                realPackageNames
            )
        ) { load() }.show()
    }

    /** Zapping inside the current package (v1.0.4 semantics):
     *  next / previous VISIBLE channel, clamped at the ends (no
     *  wrap — the controller wraps, the list does not). Pages load
     *  on demand; hidden rows are skipped. */
    private fun zap(direction: Int) {
        val now = System.currentTimeMillis()
        if (now - UiSession.lastZapMs < 300) return
        UiSession.lastZapMs = now
        val w = channelWindow ?: return
        if (w.totalCount == 0) return
        lifecycleScope.launch {
            val hidden = ManageStore.hiddenChannels(this@LiveTvActivity)
            var pos = selectedPosition + direction
            // Safety cap: a huge run of hidden rows stops the zap
            // instead of scanning the whole package.
            var hops = 0
            while (pos in 0 until w.totalCount && hops <= 500) {
                val item = try {
                    withContext(Dispatchers.IO) { w.itemAt(pos) }
                } catch (t: Throwable) {
                    logLoadFailure(t)
                    return@launch
                }
                if (item == null) return@launch
                if (item.id !in hidden) {
                    selectChannel(item, pos)
                    return@launch
                }
                pos += direction
                hops++
            }
        }
    }

    /** Absolute position of a channel id in the current window, or
     *  -1. Scans cached pages, then loads further pages (max 50) —
     *  a digit-zap target deep in a giant package may stay unfound,
     *  in which case the selection keeps its last position. */
    private suspend fun findChannelPosition(id: String): Int {
        val w = channelWindow ?: return -1
        val cached = w.cachedPositionOf(id) { it.id }
        if (cached >= 0) return cached
        val maxPage = minOf(
            50, (w.totalCount + ContentStore.PAGE_SIZE - 1) / ContentStore.PAGE_SIZE
        )
        for (page in 0 until maxPage) {
            if (w.isPageLoaded(page)) continue
            val rows = try {
                withContext(Dispatchers.IO) { w.loadPage(page) }
            } catch (t: Throwable) {
                logLoadFailure(t)
                return w.cachedPositionOf(id) { it.id }
            }
            val idx = rows.indexOfFirst { it.id == id }
            if (idx >= 0) return page * ContentStore.PAGE_SIZE + idx
            if (rows.size < ContentStore.PAGE_SIZE) break
        }
        return w.cachedPositionOf(id) { it.id }
    }

    // --- channel-number OSD (0-9, confirm after 2 s or Enter) ---
    private fun osdDigit(digit: Int) {
        if (osdDigits.length >= 4) return
        osdDigits += digit.toString()
        channelOsd.text = osdDigits
        channelOsd.visibility = View.VISIBLE
        osdHandler.removeCallbacks(confirmOsd)
        osdHandler.postDelayed(confirmOsd, 2000)
    }

    private fun confirmOsdNumber() {
        val number = osdDigits.toIntOrNull()
        osdDigits = ""
        channelOsd.visibility = View.GONE
        if (number == null) return
        lifecycleScope.launch {
            val target = try {
                withContext(Dispatchers.IO) {
                    ContentStore.channelByNumber(this@LiveTvActivity, number)
                }
            } catch (t: Throwable) {
                logLoadFailure(t)
                Toast.makeText(
                    this@LiveTvActivity,
                    R.string.ui_error_incomplete, Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            if (target == null) {
                Toast.makeText(
                    this@LiveTvActivity,
                    R.string.ui_channel_not_found, Toast.LENGTH_SHORT
                ).show()
            } else {
                val pkg = target.category ?: ""
                if (pkg.isNotBlank() && pkg != selectedPackage) {
                    loadPackageChannelsNow(pkg, keepSelection = false)
                    val pos = findChannelPosition(target.id)
                    val item = if (pos >= 0) {
                        channelWindow?.cachedAt(pos) ?: target
                    } else target
                    selectChannel(item, pos)
                } else {
                    val pos = channelWindow?.cachedPositionOf(target.id) { it.id } ?: -1
                    selectChannel(target, pos)
                }
            }
        }
    }

    private fun cancelOsd() {
        osdDigits = ""
        channelOsd.visibility = View.GONE
        osdHandler.removeCallbacks(confirmOsd)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focused = currentFocus
            val inSearch = focused is EditText
            when (event.keyCode) {
                KeyEvent.KEYCODE_PAGE_UP -> {
                    zap(-1)
                    return true
                }
                KeyEvent.KEYCODE_PAGE_DOWN -> {
                    zap(1)
                    return true
                }
                KeyEvent.KEYCODE_J -> {
                    toggleChannelView()
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    if (!inSearch) {
                        findViewById<EditText>(R.id.searchPackages).requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_V -> {
                    selectedChannel?.let { toggleFavorite(it) }
                    return true
                }
                KeyEvent.KEYCODE_I -> {
                    selectedChannel?.let {
                        Dialogs.showInfo(
                            this, it.title, sourcesById[it.sourceId]?.name
                        )
                    }
                    return true
                }
                KeyEvent.KEYCODE_G -> return true // sans effet (EPG removed)
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (osdDigits.isNotEmpty()) {
                        cancelOsd()
                        return true
                    }
                }
                KeyEvent.KEYCODE_ENTER -> {
                    if (osdDigits.isNotEmpty()) {
                        confirmOsdNumber()
                        return true
                    }
                }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    if (!inSearch) {
                        osdDigit(event.keyCode - KeyEvent.KEYCODE_0)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toggleChannelView() {
        gridMode = !gridMode
        channelsList.layoutManager = if (gridMode) {
            GridLayoutManager(this, 3)
        } else {
            LinearLayoutManager(this)
        }
        submitChannels()
    }
}
