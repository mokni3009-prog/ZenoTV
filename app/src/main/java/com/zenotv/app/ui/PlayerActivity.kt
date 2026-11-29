package com.zenotv.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.zenotv.app.Prefs
import com.zenotv.app.R
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.LibraryItemEntity
import com.zenotv.app.feature.GestureHandler
import com.zenotv.app.player.EngineId
import com.zenotv.app.player.EngineState
import com.zenotv.app.player.PlaySource
import com.zenotv.app.service.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full player — UI_SPEC §3.8/§3.9: fullscreen (force landscape),
 * transparent HUD, controls hide after 5 s, focusable seek bar,
 * engine badge (not focusable), NO "Programme" button (EPG removed).
 *
 * COACH CORRECTION (2026-11-29): in the Live player, ↑ = next channel
 * and ↓ = previous channel (zapping by arrows — OSD 2 s, 300ms
 * debounce, hidden channels excluded). Arrows do NOT move focus
 * between player buttons (buttons are touch / tap; Tab moves focus
 * linearly). On the seek bar, ← → = ±10 s. No zapping in VOD.
 *
 * Lock: OK held 2 s unlocks; long Back unlocks + closes the player.
 * Remote silence for 30 s shows "Télécommande déconnectée" (video
 * keeps playing). Next episode auto-plays from the episode list.
 */
class PlayerActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_URI = "uri"
        const val EXTRA_IS_LIVE = "is_live"
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_EPISODE_IDS = "episode_ids"
        const val EXTRA_EPISODE_INDEX = "episode_index"

        private val SPEEDS = floatArrayOf(0.5f, 1f, 1.25f, 1.5f, 2f)
        private const val HUD_HIDE_MS = 5000L
        private const val ZAP_DEBOUNCE_MS = 300L
        private const val OSD_MS = 2000L
    }

    // FocusGuard is off here: the HUD manages its own focus (hidden
    // buttons must not be re-focused by the guard).
    override val focusGuardEnabled: Boolean = false

    private val controller get() = ZenoTvApp.controller
    private val handler = Handler(Looper.getMainLooper())
    private var locked = false
    private var hudVisible = true
    private var isLive = false
    private var currentItemId: String? = null
    private var currentSeriesId: String? = null
    private var seeking = false
    private var subtitlesOn = false
    private var lastVolumeBeforeMute = 1f

    private var episodeIds: List<String> = emptyList()
    private var episodeIndex = -1
    /** Numbered visible channels (plan §36) handed to the controller
     *  for zapping / CH PREV / digit entry. */
    private var channelSources: List<PlaySource> = emptyList()

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var lockOverlay: View
    private lateinit var seekBar: SeekBar
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var volumeRow: View
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnFav: ImageButton
    private lateinit var engineBadge: TextView
    private lateinit var playerTitle: TextView
    private lateinit var feedback: TextView
    private lateinit var zapOsd: TextView

    private val hideHud = Runnable { setHudVisible(false) }
    private val hideZapOsd = Runnable { zapOsd.visibility = View.GONE }

    private var lastKeyMs = System.currentTimeMillis()
    private var remoteWarned = false
    private val remoteWatch = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() - lastKeyMs > 30_000 && !remoteWarned) {
                remoteWarned = true
                Toast.makeText(
                    this@PlayerActivity,
                    R.string.ui_remote_disconnected, Toast.LENGTH_LONG
                ).show()
            }
            handler.postDelayed(this, 5000)
        }
    }

    private var unlockDownMs = 0L
    private val unlockRunnable = Runnable {
        if (locked) setLocked(false)
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val f = controller.currentVolumeFraction()
            volumeBar.progress = (f * 100).toInt()
            volumeLabel.text = "${(f * 100).toInt()}%"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        surfaceView = findViewById(R.id.surfaceView)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        lockOverlay = findViewById(R.id.lockOverlay)
        seekBar = findViewById(R.id.seekBar)
        volumeBar = findViewById(R.id.volumeBar)
        volumeLabel = findViewById(R.id.volumeLabel)
        volumeRow = findViewById(R.id.volumeRow)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnFav = findViewById(R.id.btnFav)
        engineBadge = findViewById(R.id.engineBadge)
        playerTitle = findViewById(R.id.playerTitle)
        feedback = findViewById(R.id.gestureFeedback)
        zapOsd = findViewById(R.id.zapOsd)

        isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, false)
        currentItemId = intent.getStringExtra(EXTRA_ITEM_ID)
        currentSeriesId = intent.getStringExtra(EXTRA_SERIES_ID)?.takeIf { it.isNotBlank() }
        episodeIds = intent.getStringArrayListExtra(EXTRA_EPISODE_IDS) ?: emptyList()
        episodeIndex = intent.getIntExtra(EXTRA_EPISODE_INDEX, -1)
        playerTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        playerTitle.isSelected = true

        // VOD: no zapping buttons.
        if (!isLive) {
            findViewById<View>(R.id.btnPrevChan).visibility = View.GONE
            findViewById<View>(R.id.btnZapMinus).visibility = View.GONE
            findViewById<View>(R.id.btnZapPlus).visibility = View.GONE
        }

        controller.attachSurface(surfaceView)
        PlaybackService.start(this)

        setupControls()
        setupGestures()
        observeState()
        observeEvents()
        scheduleHudHide()
        handler.postDelayed(remoteWatch, 5000)
        btnPlayPause.post { btnPlayPause.requestFocus() }

        if (isLive) {
            lifecycleScope.launch {
                val sources = withContext(Dispatchers.IO) {
                    ContentStore.channelPlaySources(this@PlayerActivity)
                }
                channelSources = sources
                controller.setChannelList(
                    sources,
                    sources.firstOrNull { it.id == currentItemId }
                )
                // Seed CH PREV from the session: this player opened
                // from the Live TV preview (play(), not zapTo()), so
                // the controller history starts empty without it.
                controller.setPreviousChannel(
                    UiSession.previousChannelId?.let { id ->
                        sources.firstOrNull { it.id == id }
                    }
                )
            }
            // Notification Previous / Next buttons zap channels in
            // Live (without these hooks they fall back to ±10 s).
            // Cleared in onDestroy so a dead player never zaps.
            ZenoTvApp.onNotificationPrevious = { zap(-1); true }
            ZenoTvApp.onNotificationNext = { zap(1); true }
        }
        refreshFavButton()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            )
        }
    }

    private fun setupControls() {
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnQuit).setOnClickListener { finish() }
        btnPlayPause.setOnClickListener {
            controller.togglePlayPause()
            scheduleHudHide()
        }
        findViewById<View>(R.id.btnBack10).setOnClickListener { controller.seekBy(-10_000) }
        findViewById<View>(R.id.btnFwd10).setOnClickListener { controller.seekBy(10_000) }
        findViewById<View>(R.id.btnSpeed).setOnClickListener { cycleSpeed() }
        findViewById<View>(R.id.btnSubtitles).setOnClickListener { showSubtitlesDialog() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showAudioDialog() }
        findViewById<View>(R.id.btnVol).setOnClickListener {
            volumeRow.visibility =
                if (volumeRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            scheduleHudHide()
        }
        findViewById<View>(R.id.btnQuality).setOnClickListener {
            Toast.makeText(this, R.string.ui_player_quality_best, Toast.LENGTH_SHORT).show()
        }
        btnFav.setOnClickListener { toggleFavorite() }
        findViewById<View>(R.id.btnLock).setOnClickListener { setLocked(true) }
        findViewById<View>(R.id.btnUnlock).setOnLongClickListener {
            setLocked(false)
            true
        }
        findViewById<View>(R.id.btnPrevChan).setOnClickListener { playPreviousChannel() }
        findViewById<View>(R.id.btnZapMinus).setOnClickListener { zap(-1) }
        findViewById<View>(R.id.btnZapPlus).setOnClickListener { zap(1) }
        findViewById<View>(R.id.gestureOverlay).setOnClickListener { toggleHud() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val duration = controller.uiState.value.durationMs
                    if (duration > 0) {
                        timeCurrent.text = formatTime(p.toLong() * duration / 1000)
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                val duration = controller.uiState.value.durationMs
                if (duration > 0) {
                    controller.seekTo((sb?.progress ?: 0).toLong() * duration / 1000)
                }
            }
        })

        volumeBar.max = 200
        volumeBar.progress = (controller.uiState.value.volume * 100).toInt()
        volumeLabel.text = "${volumeBar.progress}%"
        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    controller.setVolumeFraction(p / 100f)
                    volumeLabel.text = "$p%"
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun setupGestures() {
        val overlay = findViewById<View>(R.id.gestureOverlay)
        GestureHandler(overlay, object : GestureHandler.Callbacks {
            override fun onBrightnessChange(delta: Float) {
                val current = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                val next = GestureHandler.applyBrightness(window, current, delta)
                showFeedback("☀ ${(next * 100).toInt()}%")
            }

            override fun onVolumeChange(delta: Float) {
                val v = (controller.uiState.value.volume + delta * 2).coerceIn(0f, 2f)
                controller.setVolumeFraction(v)
                volumeBar.progress = (v * 100).toInt()
                volumeLabel.text = "${(v * 100).toInt()}%"
                showFeedback("♪ ${(v * 100).toInt()}%")
            }

            override fun onSeekPreview(positionMs: Long) {
                showFeedback(formatTime(positionMs))
            }

            override fun onSeekCommit(positionMs: Long) {
                controller.seekTo(positionMs)
                hideFeedback()
            }

            override fun onSeekBy(deltaMs: Long) {
                controller.seekBy(deltaMs)
                showFeedback(if (deltaMs > 0) "+10 s" else "−10 s")
            }

            override fun onTogglePlayPause() = controller.togglePlayPause()

            override fun onZoomCycle() {
                Toast.makeText(this@PlayerActivity, R.string.zoom, Toast.LENGTH_SHORT).show()
            }

            override fun currentPositionMs(): Long = controller.uiState.value.positionMs
            override fun durationMs(): Long = controller.uiState.value.durationMs
            override fun currentBrightness(): Float =
                window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
            override fun currentVolume(): Float = controller.uiState.value.volume
            override fun isLocked(): Boolean = locked
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            controller.uiState.collect { state ->
                val playing = state.engineState is EngineState.Playing
                btnPlayPause.setImageResource(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play
                )
                engineBadge.text = when (state.engine) {
                    EngineId.EXO -> "ExoPlayer"
                    EngineId.VLC -> "VLC"
                    EngineId.MPV -> "mpv"
                }
                if (!seeking && state.durationMs > 0) {
                    seekBar.progress = ((state.positionMs * 1000) / state.durationMs).toInt()
                }
                timeCurrent.text = formatTime(state.positionMs)
                timeTotal.text = formatTime(state.durationMs)
                if (state.engineState is EngineState.Ended) saveResume(0L)
                if (state.engineState is EngineState.Error) {
                    Toast.makeText(
                        this@PlayerActivity,
                        R.string.ui_player_impossible, Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun observeEvents() {
        controller.onRequestNextEpisode = { playNextEpisode() }
        lifecycleScope.launch {
            controller.events.collect { event ->
                when (event) {
                    is com.zenotv.app.player.PlayerController.UiEvent.Toast ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_SHORT).show()
                    is com.zenotv.app.player.PlayerController.UiEvent.Error ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_LONG).show()
                    is com.zenotv.app.player.PlayerController.UiEvent.SkipNotice ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_SHORT).show()
                    is com.zenotv.app.player.PlayerController.UiEvent.ChannelChanged ->
                        onChannelChanged(event.source)
                    else -> {}
                }
            }
        }
    }

    /**
     * A zap changed the channel (controller event, plan §36): sync
     * title, session history, 2 s OSD and the favourite button.
     */
    private fun onChannelChanged(source: PlaySource) {
        if (source.id != currentItemId) {
            UiSession.previousChannelId = currentItemId ?: UiSession.previousChannelId
        }
        UiSession.currentChannelId = source.id
        UiSession.currentChannelTitle = source.title
        currentItemId = source.id
        playerTitle.text = source.title
        playerTitle.isSelected = true
        zapOsd.text = source.title
        zapOsd.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapOsd)
        handler.postDelayed(hideZapOsd, OSD_MS)
        refreshFavButton()
    }

    // --- zapping (Live only, controller-owned — plan §36) -----------
    /** ↑ = next, ↓ = previous. 300ms debounce kept in the UI; the
     *  controller wraps around the list and emits ChannelChanged.
     *  (The old UI clamped at the ends — the controller wraps.) */
    private fun zap(direction: Int) {
        if (!isLive) return
        val now = System.currentTimeMillis()
        if (now - UiSession.lastZapMs < ZAP_DEBOUNCE_MS) return
        UiSession.lastZapMs = now
        if (direction > 0) controller.zapToNext() else controller.zapToPrevious()
    }

    /** Play a channel directly (session fallback for CH PREV, below). */
    private fun playChannelDirect(channel: LibraryItemEntity) {
        val source = channelSources.firstOrNull { it.id == channel.id }
            ?: ContentStore.playSourceOf(channel, isLive = true)
        // Keep the controller history in sync: this play bypasses
        // zapTo(), so the current channel becomes "previous" by hand.
        controller.setPreviousChannel(
            channelSources.firstOrNull { it.id == currentItemId }
        )
        controller.play(source)
        onChannelChanged(source)
    }

    /**
     * CH PREV: the controller owns the history once it is seeded (at
     * setup, from the session) and kept in sync by zapTo / Channel
     * Changed. The session history is only the fallback, for a
     * previous channel that is not in the current list.
     */
    private fun playPreviousChannel() {
        if (controller.playPreviousChannel()) return
        val sessionPrev = UiSession.previousChannelId
        if (sessionPrev != null && sessionPrev != currentItemId) {
            lifecycleScope.launch {
                val target = withContext(Dispatchers.IO) {
                    AppDatabase.get(this@PlayerActivity).libraryDao().byId(sessionPrev)
                }
                if (target == null) {
                    Toast.makeText(
                        this@PlayerActivity, R.string.ui_no_prev_channel,
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    playChannelDirect(target)
                }
            }
            return
        }
        // No previous channel anywhere: silent, as before.
    }

    // --- episodes --------------------------------------------------------
    private fun playNextEpisode() {
        if (episodeIds.isEmpty()) {
            // Fall back to the controller's series lookup (old path).
            playNextEpisodeFromDb()
            return
        }
        val nextIndex = episodeIndex + 1
        if (nextIndex >= episodeIds.size) {
            Toast.makeText(this, R.string.series_done, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val next = withContext(Dispatchers.IO) {
                dao.byId(episodeIds[nextIndex])
            } ?: return@launch
            episodeIndex = nextIndex
            currentItemId = next.id
            playerTitle.text = next.title
            controller.play(ContentStore.playSourceOf(next))
        }
    }

    private fun playNextEpisodeFromDb() {
        val seriesId = currentSeriesId ?: return
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val episodes = dao.byKind("EPISODE")
                .filter { it.seriesId == seriesId }
                .sortedBy { it.episode ?: 0 }
            val current = episodes.firstOrNull { it.id == currentItemId }
            val next = episodes.getOrNull(
                (episodes.indexOf(current) + 1).coerceAtLeast(0)
            )
            if (next != null) {
                controller.play(ContentStore.playSourceOf(next))
                currentItemId = next.id
                playerTitle.text = next.title
            } else {
                Toast.makeText(
                    this@PlayerActivity, R.string.series_done, Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun cycleSpeed() {
        val current = controller.uiState.value.speed
        val idx = SPEEDS.indexOfFirst { it == current }.let { if (it < 0) 1 else it }
        val next = SPEEDS[(idx + 1) % SPEEDS.size]
        controller.setSpeed(next)
        Toast.makeText(
            this,
            getString(R.string.speed_format, next.toString()),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showSubtitlesDialog() {
        val tracks = controller.uiState.value.subtitleTracks
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.no_subtitles, Toast.LENGTH_SHORT).show()
            return
        }
        val names = arrayOf(getString(R.string.subs_off)) +
            tracks.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.subtitles)
            .setItems(names) { _, which ->
                controller.selectSubtitleTrack(
                    if (which == 0) null else tracks[which - 1].id
                )
                subtitlesOn = which != 0
            }
            .show()
    }

    private fun showAudioDialog() {
        val tracks = controller.uiState.value.audioTracks
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.no_audio_tracks, Toast.LENGTH_SHORT).show()
            return
        }
        val names = tracks.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.audio)
            .setItems(names) { _, which ->
                controller.selectAudioTrack(tracks[which].id)
            }
            .show()
    }

    private fun toggleFavorite() {
        val id = currentItemId ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val item = dao.byId(id) ?: return@launch
            val added = ContentStore.toggleFavorite(this@PlayerActivity, item)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@PlayerActivity,
                    if (added) R.string.ui_added_fav else R.string.ui_removed_fav,
                    Toast.LENGTH_SHORT
                ).show()
                refreshFavButton()
            }
        }
    }

    private fun refreshFavButton() {
        val id = currentItemId ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val item = AppDatabase.get(this@PlayerActivity).libraryDao().byId(id)
            withContext(Dispatchers.Main) {
                btnFav.setColorFilter(
                    if (item?.favorite == true) UiTheme.goldInt else UiTheme.textInt
                )
            }
        }
    }

    private fun setLocked(value: Boolean) {
        locked = value
        lockOverlay.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            hudVisible = false
            handler.removeCallbacks(hideHud)
            Toast.makeText(this, R.string.ui_player_locked, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.ui_player_unlocked, Toast.LENGTH_SHORT).show()
            setHudVisible(true)
        }
    }

    private fun toggleHud() {
        if (locked) return
        setHudVisible(!hudVisible)
    }

    private fun setHudVisible(visible: Boolean) {
        hudVisible = visible
        topBar.visibility = if (visible) View.VISIBLE else View.GONE
        bottomBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            scheduleHudHide()
            // Rule 16: light flash on Play/Pause when controls appear.
            btnPlayPause.animate().alpha(0.6f).setDuration(120).withEndAction {
                btnPlayPause.animate().alpha(1f).setDuration(180).start()
            }.start()
        }
    }

    private fun scheduleHudHide() {
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, HUD_HIDE_MS)
    }

    private fun showFeedback(text: String) {
        feedback.text = text
        feedback.visibility = View.VISIBLE
        handler.removeCallbacks(::hideFeedback)
        handler.postDelayed(::hideFeedback, 1200)
    }

    private fun hideFeedback() {
        feedback.visibility = View.GONE
    }

    private fun saveResume(positionMs: Long) {
        val id = currentItemId ?: return
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val item = dao.byId(id) ?: return@launch
            dao.setResume(
                id, positionMs,
                positionMs > 0 && item.durationMs > 0 &&
                    positionMs >= item.durationMs * 0.95
            )
        }
    }

    // --- keys ------------------------------------------------------------
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        lastKeyMs = System.currentTimeMillis()
        remoteWarned = false
        if (event.action == KeyEvent.ACTION_DOWN) {
            // While locked, only OK (held 2 s) and Back do anything.
            if (locked && event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER &&
                event.keyCode != KeyEvent.KEYCODE_ENTER &&
                event.keyCode != KeyEvent.KEYCODE_BACK
            ) {
                return true
            }
            // Long Back (backLong): unlock + close the player.
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.isLongPress) {
                if (locked) setLocked(false)
                finish()
                return true
            }
            // OK held 2 s while locked: unlock.
            if (locked && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        event.keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                if (event.repeatCount == 0) {
                    unlockDownMs = System.currentTimeMillis()
                    handler.postDelayed(unlockRunnable, 2000)
                }
                return true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_B -> {
                    // B opens Setting after closing the player.
                    finish()
                    startActivity(Intent(this, SettingsActivity::class.java))
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (isLive) {
                        zap(1)
                        return true
                    }
                    setHudVisible(true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isLive) {
                        zap(-1)
                        return true
                    }
                    setHudVisible(true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // Arrows never move focus between player buttons.
                    if (currentFocus == seekBar) {
                        controller.seekBy(
                            if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 10_000 else -10_000
                        )
                    } else {
                        setHudVisible(true)
                    }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                    controller.togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_M -> {
                    val current = controller.currentVolumeFraction()
                    if (current > 0f) {
                        lastVolumeBeforeMute = current
                        controller.setVolumeFraction(0f)
                        Toast.makeText(this, R.string.ui_muted, Toast.LENGTH_SHORT).show()
                    } else {
                        controller.setVolumeFraction(lastVolumeBeforeMute)
                    }
                    return true
                }
                KeyEvent.KEYCODE_J -> {
                    if (!isLive) {
                        subtitlesOn = !subtitlesOn
                        controller.selectSubtitleTrack(
                            if (subtitlesOn) {
                                controller.uiState.value.subtitleTracks.firstOrNull()?.id
                            } else null
                        )
                        Toast.makeText(
                            this,
                            if (subtitlesOn) R.string.ui_subs_on else R.string.ui_subs_off,
                            Toast.LENGTH_SHORT
                        ).show()
                        return true
                    }
                }
                KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_V -> {
                    toggleFavorite()
                    return true
                }
                KeyEvent.KEYCODE_I -> {
                    Dialogs.showInfo(this, playerTitle.text.toString(), null)
                    return true
                }
                KeyEvent.KEYCODE_G -> return true // sans effet (EPG removed)
                KeyEvent.KEYCODE_COMMA -> {
                    zap(-1)
                    return true
                }
                KeyEvent.KEYCODE_PERIOD -> {
                    zap(1)
                    return true
                }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> {
                    val v = (controller.currentVolumeFraction() + 0.05f).coerceIn(0f, 2f)
                    controller.setVolumeFraction(v)
                    showFeedback("${(v * 100).toInt()}%")
                    return true
                }
                KeyEvent.KEYCODE_MINUS -> {
                    val v = (controller.currentVolumeFraction() - 0.05f).coerceIn(0f, 2f)
                    controller.setVolumeFraction(v)
                    showFeedback("${(v * 100).toInt()}%")
                    return true
                }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    if (isLive) {
                        // Digit buffer lives in the controller (plan
                        // §36): digits accumulate 1.5 s, then the
                        // buffered number zaps by channelNumber; no
                        // match = nothing (no error toast — the
                        // controller's design, not a playback failure).
                        controller.pressDigit(event.keyCode - KeyEvent.KEYCODE_0)
                        return true
                    }
                }
            }
        }
        if (event.action == KeyEvent.ACTION_UP) {
            if (locked && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        event.keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                handler.removeCallbacks(unlockRunnable)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Long-press Back (key): unlock + close. */
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (locked) setLocked(false)
            finish()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        saveResume(controller.currentSnapshot().positionMs)
        controller.updatePlaybackState()
    }

    override fun onDestroy() {
        ZenoTvApp.onNotificationPrevious = null
        ZenoTvApp.onNotificationNext = null
        handler.removeCallbacks(hideHud)
        handler.removeCallbacks(hideZapOsd)
        handler.removeCallbacks(remoteWatch)
        handler.removeCallbacks(unlockRunnable)
        try { unregisterReceiver(volumeReceiver) } catch (_: Exception) {}
        controller.attachSurface(null)
        super.onDestroy()
    }

    private fun formatTime(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec)
        else "%02d:%02d".format(m, sec)
    }
}
