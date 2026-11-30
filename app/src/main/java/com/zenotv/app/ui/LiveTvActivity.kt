package com.zenotv.app.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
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
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.player.EngineRouter
import com.zenotv.app.player.EngineState
import com.zenotv.app.player.PlayerController
import com.zenotv.app.player.PlaySource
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

    private var allChannels: List<LibraryItemEntity> = emptyList()
    /** Numbered visible channels (plan §36) handed to the controller
     *  so the full player can zap / CH PREV / digit-zap from them. */
    private var channelSources: List<PlaySource> = emptyList()
    private var packages: List<String> = emptyList()
    private var filteredPackages: List<String> = emptyList()
    private var packageChannels: List<LibraryItemEntity> = emptyList()
    private var filteredChannels: List<LibraryItemEntity> = emptyList()
    private var selectedPackage: String? = null
    private var selectedChannel: LibraryItemEntity? = null
    private var sourcesById: Map<String, PlaylistSourceEntity> = emptyMap()
    private var gridMode = false
    private var openingPlayer = false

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
        onClick = { item -> onChannelClick(item) },
        onStar = { item -> toggleFavorite(item) },
        onLongPress = { item -> openChannelManage(item) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live_tv)
        SideRail.bind(this, RailSection.LIVE, collapsed = false)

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
            sourcesById = withContext(Dispatchers.IO) {
                ContentStore.enabledSources(this@LiveTvActivity).associateBy { it.id }
            }
            allChannels = withContext(Dispatchers.IO) {
                ContentStore.channels(this@LiveTvActivity)
            }
            channelSources = withContext(Dispatchers.IO) {
                ContentStore.channelPlaySources(this@LiveTvActivity)
            }
            if (allChannels.isEmpty()) {
                // No content at all: back to Add list (or empty state).
                if (!ContentStore.hasAnySource(this@LiveTvActivity)) {
                    startActivity(Intent(this@LiveTvActivity, AddListActivity::class.java))
                    finish()
                    return@launch
                }
            }
            packages = ContentStore.packagesFor(this@LiveTvActivity, allChannels)
            filteredPackages = packages
            if (selectedPackage !in packages) selectedPackage = packages.firstOrNull()
            submitPackages()
            selectedPackage?.let { loadPackageChannels(it, keepSelection = true) }
                ?: run {
                    packageChannels = emptyList()
                    filteredChannels = emptyList()
                    submitChannels()
                }
        }
    }

    private fun submitPackages() {
        packageAdapter.updateMeta(
            ManageStore.hiddenPackages(this),
            ManageStore.lockedPackages(this)
        )
        packageAdapter.submit(filteredPackages, selectedPackage)
        findViewById<TextView>(R.id.packagesEmpty).visibility =
            if (filteredPackages.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun submitChannels() {
        channelAdapter.submit(
            filteredChannels,
            selectedChannel?.id,
            ManageStore.hiddenChannels(this)
        )
        findViewById<TextView>(R.id.channelsEmpty).visibility =
            if (filteredChannels.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun filterPackages(query: String) {
        filteredPackages = if (query.isBlank()) packages
        else packages.filter { it.contains(query, ignoreCase = true) }
        submitPackages()
    }

    private fun filterChannels(query: String) {
        filteredChannels = if (query.isBlank()) packageChannels
        else packageChannels.filter { it.title.contains(query, ignoreCase = true) }
        submitChannels()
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
        loadPackageChannels(name, keepSelection = false)
    }

    private fun loadPackageChannels(packageName: String, keepSelection: Boolean) {
        val items = ContentStore.itemsInPackage(this, allChannels, packageName)
        packageChannels = ContentStore.visibleFirstChannels(this, items)
        // Apply the user's channel order for this package.
        val order = ManageStore.channelOrder(this, packageName)
        if (order.isNotEmpty()) {
            val byId = packageChannels.associateBy { it.id }
            val ordered = order.mapNotNull { byId[it] }
            val rest = packageChannels.filter { it.id !in order }
            packageChannels = ordered + rest
        }
        filteredChannels = packageChannels
        submitChannels()
        val keep = if (keepSelection) {
            packageChannels.firstOrNull { it.id == selectedChannel?.id }
        } else null
        val target = keep ?: packageChannels.firstOrNull()
        if (target != null) selectChannel(target)
        else {
            selectedChannel = null
            previewName.text = ""
            setPreviewState(PreviewState.IDLE)
        }
    }

    private fun onChannelClick(item: LibraryItemEntity) {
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
            selectChannel(item)
        }
    }

    private fun selectChannel(item: LibraryItemEntity) {
        if (item.id != selectedChannel?.id) {
            UiSession.previousChannelId = selectedChannel?.id ?: UiSession.previousChannelId
            UiSession.currentChannelId = item.id
            UiSession.currentChannelTitle = item.title
        }
        selectedChannel = item
        submitChannels()
        previewName.text = item.title
        previewName.isSelected = true
        // The preview column NEVER shows the hue-art + initials
        // placeholder («DINO» / green «DI» circle): video, or a clean
        // text state. The art views stay GONE unconditionally.
        previewArt.visibility = View.GONE
        previewArtIni.visibility = View.GONE
        // Hand the controller the numbered channel list (plan §36):
        // the full player zaps / CH PREV / digits from this list.
        // This runs even for an unplayable channel: the list describes
        // browsing, not playback.
        if (channelSources.isNotEmpty()) {
            ZenoTvApp.controller.setChannelList(
                channelSources,
                channelSources.firstOrNull { it.id == item.id }
            )
            // Seed CH PREV: the preview plays through play(), not
            // zapTo(), so the controller history starts empty —
            // the session's previous channel fills it.
            ZenoTvApp.controller.setPreviousChannel(
                UiSession.previousChannelId?.let { id ->
                    channelSources.firstOrNull { it.id == id }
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
        // Preview playback in the small 16:9 window. Any synchronous
        // engine failure is caught here as a last net (the controller
        // already converts it to an error event); it must never kill
        // the activity.
        setPreviewState(PreviewState.LOADING)
        try {
            ZenoTvApp.controller.attachSurface(previewSurface)
            ZenoTvApp.controller.play(source)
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
        ManageDialog(
            this,
            ManageDialog.Mode.Package(
                name, packages,
                allChannels.count { it.category == name }
            )
        ) { load() }.show()
    }

    private fun openChannelManage(item: LibraryItemEntity) {
        ManageDialog(
            this,
            ManageDialog.Mode.Channel(
                item, selectedPackage ?: "", packageChannels, packages
            )
        ) { load() }.show()
    }

    private fun zap(direction: Int) {
        val now = System.currentTimeMillis()
        if (now - UiSession.lastZapMs < 300) return
        UiSession.lastZapMs = now
        val visible = packageChannels.filter { it.id !in ManageStore.hiddenChannels(this) }
        if (visible.isEmpty()) return
        val idx = visible.indexOfFirst { it.id == selectedChannel?.id }
        val next = (idx + direction).coerceIn(0, visible.size - 1)
        if (next == idx) return
        selectChannel(visible[next])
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
            val target = ContentStore.channelByNumber(this@LiveTvActivity, number)
            if (target == null) {
                Toast.makeText(
                    this@LiveTvActivity,
                    R.string.ui_channel_not_found, Toast.LENGTH_SHORT
                ).show()
            } else {
                val pkg = target.category ?: ""
                if (pkg.isNotBlank() && pkg != selectedPackage) doSelectPackage(pkg)
                selectChannel(target)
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
