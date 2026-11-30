package com.zenotv.app.ui

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ImageView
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full player — prototype .fs-scene: top bar (44px gradient channel
 * logo + channel name + gold programme name + «EN DIRECT» + quality
 * badge + serif clock, NO back button — exit via Quitter only),
 * center 64px circular play button (cyan border), bottom: progress
 * labels (start / programme title centered / end) + gradient
 * progress + white knob + «Suivant» line, labelled text buttons in
 * 3 groups + zapping row («Chaîne précédente», «− Chaîne»,
 * «Chaîne +», «Vitesse · 1×»), engine badge bottom-right in the
 * zapping row. Toast pill at top 15%. Lock = floating 🔒 button,
 * unlock by holding OK 2 s. Volume = button + OSD (no sliding row).
 * HUD hides after 5 s. Scene art (rings + initials + «ZENO TV»
 * watermark) shows while idle, hidden while Playing.
 *
 * COACH CORRECTION (2026-11-29): in the Live player, ↑ = next channel
 * and ↓ = previous channel (zapping by arrows — OSD 2 s, 300ms
 * debounce, hidden channels excluded). Arrows do NOT move focus
 * between player buttons (buttons are touch / tap; Tab moves focus
 * linearly). ← → = ±10 s. No zapping in VOD.
 *
 * Lock: OK held 2 s unlocks; long Back unlocks + closes the player.
 * Remote silence for 30 s shows "Télécommande déconnectée" (video
 * keeps playing). Next episode auto-plays from the episode list.
 *
 * Honest limits: no EPG data exists, so the gold programme name and
 * the «Suivant» programme line stay empty (never invented). In VOD,
 * «Suivant» shows the next episode title (real data). No quality or
 * FPS is ever claimed: a playlist carries no such fact, so the badge
 * hides instead of inventing one.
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

        private val SPEEDS = floatArrayOf(0.25f, 0.5f, 1f, 1.25f, 1.5f, 2f, 4f)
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
    private var currentTitle: String = ""
    private var currentCategory: String? = null
    private var seeking = false
    private var subtitlesOn = false
    private var lastVolumeBeforeMute = 1f

    private var episodeIds: List<String> = emptyList()
    private var episodeIndex = -1
    /** Numbered visible channels (plan §36) handed to the controller
     *  for zapping / CH PREV / digit entry. */
    private var channelSources: List<PlaySource> = emptyList()
    /** T-103: the catalog signature [channelSources] was built under
     *  (null until the first build). */
    private var channelListSignature: String? = null

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var lockOverlay: View
    private lateinit var fsArt: ImageView
    private lateinit var fsArtIni: TextView
    private lateinit var fsVignette: View
    private lateinit var fsWatermark: TextView
    private lateinit var playerLogoArt: ImageView
    private lateinit var playerLogoIni: TextView
    private lateinit var playerProgramme: TextView
    private lateinit var liveBadge: TextView
    private lateinit var qualityBadge: TextView
    private lateinit var fsClock: TextView
    private lateinit var btnBigPlay: Button
    private lateinit var progressTrack: View
    private lateinit var progressFill: View
    private lateinit var progressKnob: View
    private lateinit var playerProgrammeCenter: TextView
    private lateinit var playerNext: TextView
    private lateinit var volumeOsd: TextView
    private lateinit var chanNumOsd: TextView
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var btnFav: Button
    private lateinit var btnSpeed: Button
    private lateinit var engineBadge: TextView
    private lateinit var playerTitle: TextView
    private lateinit var feedback: TextView
    private lateinit var zapOsd: TextView

    private val hideHud = Runnable { setHudVisible(false) }
    private val hideZapOsd = Runnable { zapOsd.visibility = View.GONE }
    private val hideVolumeOsd = Runnable { volumeOsd.visibility = View.GONE }
    private val hideChanNumOsd = Runnable { chanNumOsd.visibility = View.GONE }
    private val clockTick = object : Runnable {
        override fun run() {
            if (::fsClock.isInitialized) {
                fsClock.text = SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(Date())
            }
            handler.postDelayed(this, 1000)
        }
    }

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
            showVolumeOsd((f * 100).toInt())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        surfaceView = findViewById(R.id.surfaceView)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        lockOverlay = findViewById(R.id.lockOverlay)
        fsArt = findViewById(R.id.fsArt)
        fsArtIni = findViewById(R.id.fsArtIni)
        fsVignette = findViewById(R.id.fsVignette)
        fsWatermark = findViewById(R.id.fsWatermark)
        playerLogoArt = findViewById(R.id.playerLogoArt)
        playerLogoIni = findViewById(R.id.playerLogoIni)
        playerProgramme = findViewById(R.id.playerProgramme)
        liveBadge = findViewById(R.id.liveBadge)
        qualityBadge = findViewById(R.id.qualityBadge)
        fsClock = findViewById(R.id.fsClock)
        btnBigPlay = findViewById(R.id.btnBigPlay)
        progressTrack = findViewById(R.id.progressTrack)
        progressFill = findViewById(R.id.progressFill)
        progressKnob = findViewById(R.id.progressKnob)
        playerProgrammeCenter = findViewById(R.id.playerProgrammeCenter)
        playerNext = findViewById(R.id.playerNext)
        volumeOsd = findViewById(R.id.volumeOsd)
        chanNumOsd = findViewById(R.id.chanNumOsd)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnFav = findViewById(R.id.btnFav)
        btnSpeed = findViewById(R.id.btnSpeed)
        engineBadge = findViewById(R.id.engineBadge)
        playerTitle = findViewById(R.id.playerTitle)
        feedback = findViewById(R.id.gestureFeedback)
        zapOsd = findViewById(R.id.zapOsd)

        isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, false)
        currentItemId = intent.getStringExtra(EXTRA_ITEM_ID)
        currentSeriesId = intent.getStringExtra(EXTRA_SERIES_ID)?.takeIf { it.isNotBlank() }
        episodeIds = intent.getStringArrayListExtra(EXTRA_EPISODE_IDS) ?: emptyList()
        episodeIndex = intent.getIntExtra(EXTRA_EPISODE_INDEX, -1)
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        playerTitle.text = currentTitle
        playerTitle.isSelected = true
        playerProgrammeCenter.text = currentTitle
        liveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
        // No EPG: the gold programme name stays empty (never invented).
        playerProgramme.text = ""
        setSceneArt(currentTitle, null)
        updateQualityBadge()

        // VOD: no zapping buttons (the engine badge stays — it lives
        // in the zap row, and the prototype shows it in VOD too).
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
        handler.post(clockTick)
        btnPlayPause.post { btnPlayPause.requestFocus() }

        if (isLive) {
            lifecycleScope.launch {
                val sources = withContext(Dispatchers.IO) {
                    ContentStore.channelPlaySources(this@PlayerActivity)
                }
                channelSources = sources
                // T-103: stamp the zap list with the catalog
                // signature it was built under.
                channelListSignature = withContext(Dispatchers.IO) {
                    ContentStore.catalogSignature(this@PlayerActivity)
                }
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
                // Channel category (package) for the logo art + quality.
                val item = withContext(Dispatchers.IO) {
                    AppDatabase.get(this@PlayerActivity).libraryDao()
                        .byId(currentItemId ?: "")
                }
                item?.let {
                    currentCategory = it.category
                    withContext(Dispatchers.Main) {
                        setSceneArt(currentTitle, it.category)
                        updateQualityBadge()
                    }
                }
            }
            // Notification Previous / Next buttons zap channels in
            // Live (without these hooks they fall back to ±10 s).
            // Cleared in onDestroy so a dead player never zaps.
            ZenoTvApp.onNotificationPrevious = { zap(-1); true }
            ZenoTvApp.onNotificationNext = { zap(1); true }
        } else {
            // VOD: category + next-episode line from the DB.
            lifecycleScope.launch {
                val item = withContext(Dispatchers.IO) {
                    AppDatabase.get(this@PlayerActivity).libraryDao()
                        .byId(currentItemId ?: "")
                }
                item?.let {
                    currentCategory = it.category
                    withContext(Dispatchers.Main) {
                        setSceneArt(currentTitle, it.category)
                        updateQualityBadge()
                    }
                }
                updateNextEpisodeLine()
            }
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

    /** Scene + logo art: hue gradient + initials, per title/package. */
    private fun setSceneArt(title: String, category: String?) {
        val hue = PosterArt.hueFor(title, category)
        fsArt.setImageDrawable(PosterArt.artDrawable(this, hue, 1280, 800))
        fsArtIni.text = PosterArt.initialsFor(title, category)
        playerLogoArt.setImageDrawable(PosterArt.artDrawable(this, hue, 88, 88))
        playerLogoIni.text = PosterArt.initialsFor(title, category)
    }

    /**
     * Quality badge: shown only when a quality is actually known.
     * Playlist items carry no quality fact, so the badge hides
     * instead of inventing one — and the "• 60 FPS" suffix was
     * invented for every live channel, so it is gone (v1.0.4).
     * The player always gives the highest quality the stream offers.
     */
    private fun updateQualityBadge() {
        val quality = PosterArt.qualityFor(currentTitle, currentCategory)
        if (quality == null) {
            qualityBadge.visibility = View.GONE
        } else {
            qualityBadge.visibility = View.VISIBLE
            qualityBadge.text = quality
        }
    }

    private fun setupControls() {
        findViewById<View>(R.id.btnQuit).setOnClickListener { finish() }
        val togglePlay: (View) -> Unit = {
            controller.togglePlayPause()
            scheduleHudHide()
        }
        btnPlayPause.setOnClickListener(togglePlay)
        btnBigPlay.setOnClickListener(togglePlay)
        findViewById<View>(R.id.btnBack10).setOnClickListener { controller.seekBy(-10_000) }
        findViewById<View>(R.id.btnFwd10).setOnClickListener { controller.seekBy(10_000) }
        btnSpeed.setOnClickListener { cycleSpeed() }
        findViewById<View>(R.id.btnSubtitles).setOnClickListener { showSubtitlesDialog() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showAudioDialog() }
        findViewById<View>(R.id.btnVol).setOnClickListener {
            showVolumeOsd((controller.currentVolumeFraction() * 100).toInt())
            scheduleHudHide()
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

        // Custom progress: touch anywhere on the track to seek.
        progressTrack.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN ||
                event.action == MotionEvent.ACTION_MOVE
            ) {
                val duration = controller.uiState.value.durationMs
                if (duration > 0) {
                    val fraction = (event.x / progressTrack.width).coerceIn(0f, 1f)
                    seeking = true
                    updateProgressUi((fraction * duration).toLong(), duration)
                }
                true
            } else if (event.action == MotionEvent.ACTION_UP ||
                event.action == MotionEvent.ACTION_CANCEL
            ) {
                val duration = controller.uiState.value.durationMs
                if (duration > 0) {
                    val fraction = (event.x / progressTrack.width).coerceIn(0f, 1f)
                    controller.seekTo((fraction * duration).toLong())
                }
                seeking = false
                true
            } else {
                false
            }
        }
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
                // Scene art covers the idle surface; hidden while Playing.
                val artVisible = if (playing) View.GONE else View.VISIBLE
                fsArt.visibility = artVisible
                fsArtIni.visibility = artVisible
                fsVignette.visibility = artVisible
                fsWatermark.visibility = artVisible
                val playText = if (playing) "❚❚" else "▶"
                btnPlayPause.text = playText
                btnBigPlay.text = playText
                btnSpeed.text = speedLabel(state.speed)
                engineBadge.text = when (state.engine) {
                    EngineId.EXO -> "ExoPlayer"
                    EngineId.VLC -> "VLC"
                    EngineId.MPV -> "mpv"
                }
                if (!seeking && state.durationMs > 0) {
                    updateProgressUi(state.positionMs, state.durationMs)
                }
                timeCurrent.text = formatTime(state.positionMs)
                timeTotal.text = formatTime(state.durationMs)
                // T6: the controller corrects Live/VOD at runtime
                // from the real duration — reflect it in the
                // badge and the zap buttons.
                if (state.isLive != isLive) applyLiveMode(state.isLive)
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

    /** Fill width + knob position for the custom progress bar. */
    private fun updateProgressUi(positionMs: Long, durationMs: Long) {
        if (durationMs <= 0) return
        val fraction = (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
        progressTrack.post {
            val trackWidth = progressTrack.width
            if (trackWidth <= 0) return@post
            progressFill.layoutParams = progressFill.layoutParams.apply {
                width = (trackWidth * fraction).toInt()
            }
            progressFill.requestLayout()
            progressKnob.translationX = trackWidth * fraction - progressKnob.width / 2f
        }
        timeCurrent.text = formatTime(positionMs)
    }

    private fun speedLabel(speed: Float): String {
        val s = if (speed == speed.toInt().toFloat()) speed.toInt().toString()
        else speed.toString()
        return "Vitesse · ${s}×"
    }

    private fun showVolumeOsd(percent: Int) {
        volumeOsd.text = "Volume $percent%"
        volumeOsd.visibility = View.VISIBLE
        handler.removeCallbacks(hideVolumeOsd)
        handler.postDelayed(hideVolumeOsd, OSD_MS)
    }

    private fun showChanNumOsd(digit: Int) {
        chanNumOsd.text = digit.toString()
        chanNumOsd.visibility = View.VISIBLE
        handler.removeCallbacks(hideChanNumOsd)
        handler.postDelayed(hideChanNumOsd, 1500)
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
        currentTitle = source.title
        playerTitle.text = source.title
        playerTitle.isSelected = true
        playerProgrammeCenter.text = source.title
        zapOsd.text = source.title
        zapOsd.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapOsd)
        handler.postDelayed(hideZapOsd, OSD_MS)
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) {
                AppDatabase.get(this@PlayerActivity).libraryDao().byId(source.id)
            }
            item?.let {
                currentCategory = it.category
                withContext(Dispatchers.Main) {
                    setSceneArt(source.title, it.category)
                    updateQualityBadge()
                }
            }
        }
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
            currentTitle = next.title
            playerTitle.text = next.title
            playerProgrammeCenter.text = next.title
            setSceneArt(next.title, currentCategory)
            controller.play(ContentStore.playSourceOf(next))
            updateNextEpisodeLine()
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
                currentTitle = next.title
                playerTitle.text = next.title
                playerProgrammeCenter.text = next.title
                setSceneArt(next.title, currentCategory)
                updateNextEpisodeLine()
            } else {
                Toast.makeText(
                    this@PlayerActivity, R.string.series_done, Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /**
     * T6 — runtime Live/VOD correction: the controller flips
     * `isLive` to false once a declared-live item reports a
     * finite duration under 10 h. Reflect it here: the LIVE
     * badge and the zap buttons go away, and the next-episode
     * line becomes relevant again. Only ever flips live→VOD
     * (a VOD source starts false and stays false).
     */
    private fun applyLiveMode(live: Boolean) {
        isLive = live
        liveBadge.visibility = if (live) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnPrevChan).visibility =
            if (live) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnZapMinus).visibility =
            if (live) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnZapPlus).visibility =
            if (live) View.VISIBLE else View.GONE
        updateNextEpisodeLine()
    }

    /** VOD only: «Suivant: <next episode title>» (real data). Live:
     *  hidden — there is no EPG, and the next channel is not a
     *  programme. */
    private fun updateNextEpisodeLine() {
        if (isLive) {
            playerNext.visibility = View.GONE
            return
        }
        lifecycleScope.launch {
            val nextId = episodeIds.getOrNull(episodeIndex + 1)
            val nextTitle = if (nextId != null) {
                withContext(Dispatchers.IO) {
                    AppDatabase.get(this@PlayerActivity).libraryDao()
                        .byId(nextId)?.title
                }
            } else null
            withContext(Dispatchers.Main) {
                if (nextTitle != null) {
                    playerNext.text = getString(R.string.ui_player_next, nextTitle)
                    playerNext.visibility = View.VISIBLE
                } else {
                    playerNext.visibility = View.GONE
                }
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
                btnFav.text = if (item?.favorite == true) {
                    "★ ${getString(R.string.ui_favorite)}"
                } else {
                    "☆ ${getString(R.string.ui_favorite)}"
                }
            }
        }
    }

    private fun setLocked(value: Boolean) {
        locked = value
        lockOverlay.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            btnBigPlay.visibility = View.GONE
            hudVisible = false
            handler.removeCallbacks(hideHud)
            Toast.makeText(this, R.string.ui_player_locked, Toast.LENGTH_SHORT).show()
        } else {
            btnBigPlay.visibility = View.VISIBLE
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
        btnBigPlay.visibility = if (visible) View.VISIBLE else View.GONE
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
                    // Arrows never move focus between player buttons;
                    // ← → = ±10 s (the old focusable SeekBar is gone —
                    // the custom progress bar is touch-only).
                    controller.seekBy(
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 10_000 else -10_000
                    )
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
                        val digit = event.keyCode - KeyEvent.KEYCODE_0
                        controller.pressDigit(digit)
                        showChanNumOsd(digit)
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

    /** T-103: the zap list is a cached catalog snapshot — if the
     *  profile set changed while another screen was on top
     *  (Settings → Profiles → disable), rebuild it before any zap
     *  can use the stale list. The stream already playing is left
     *  alone (only the list is stale, not the playback). Live only:
     *  VOD has no zap list. */
    override fun onResume() {
        super.onResume()
        if (!isLive) return
        lifecycleScope.launch {
            val sig = withContext(Dispatchers.IO) {
                ContentStore.catalogSignature(this@PlayerActivity)
            }
            if (sig == channelListSignature) return@launch
            val sources = withContext(Dispatchers.IO) {
                ContentStore.channelPlaySources(this@PlayerActivity)
            }
            channelSources = sources
            channelListSignature = sig
            controller.setChannelList(
                sources,
                sources.firstOrNull { it.id == currentItemId }
            )
            controller.setPreviousChannel(
                UiSession.previousChannelId?.let { id ->
                    sources.firstOrNull { it.id == id }
                }
            )
        }
    }

    override fun onPause() {
        super.onPause()
        saveResume(controller.currentSnapshot().positionMs)
        controller.updatePlaybackState()
    }

    /**
     * T-023 — Picture-in-Picture: pressing Home (or switching apps)
     * while a video is playing drops the player into a PiP window
     * instead of leaving it behind. Gated on [Prefs.pipAuto]
     * (default on) + the device actually supporting PiP (phones /
     * tablets; Android TV reports no PiP feature, so nothing
     * happens there) + a video actually playing. API 26+.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!Prefs.pipAuto) return
        if (isFinishing) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (controller.uiState.value.engineState !is EngineState.Playing) return
        try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().build())
        } catch (_: Exception) {
            // PiP refused (e.g. an activity above us) — the player
            // just keeps playing behind the launcher instead.
        }
    }

    /**
     * T-023 — in PiP the app's own HUD (top/bottom bars, big play
     * button, OSDs) is hidden: the window is tiny and the system
     * supplies its own PiP controls. Leaving PiP restores the HUD
     * (which auto-hides again after the usual delay).
     */
    @Deprecated("Deprecated in Java")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (isInPictureInPictureMode) {
            handler.removeCallbacks(hideHud)
            setHudVisible(false)
        } else {
            setHudVisible(true)
        }
    }

    /**
     * T-024 — background play: when [Prefs.backgroundPlay] is off,
     * leaving the player (Home / another app / Back) pauses the
     * audio instead of letting the foreground service keep it
     * playing — the service's own 5 s idle grace then removes the
     * notification. PiP is exempt (the point of PiP is to keep
     * playing while the activity is stopped). When background play
     * is on (default), nothing happens here: the service owns it.
     */
    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) return
        if (!Prefs.backgroundPlay) {
            controller.pause()
        }
    }

    override fun onDestroy() {
        ZenoTvApp.onNotificationPrevious = null
        ZenoTvApp.onNotificationNext = null
        handler.removeCallbacks(hideHud)
        handler.removeCallbacks(hideZapOsd)
        handler.removeCallbacks(hideVolumeOsd)
        handler.removeCallbacks(hideChanNumOsd)
        handler.removeCallbacks(remoteWatch)
        handler.removeCallbacks(unlockRunnable)
        handler.removeCallbacks(clockTick)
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
