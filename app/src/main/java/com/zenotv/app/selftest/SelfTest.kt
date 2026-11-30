package com.zenotv.app.selftest

import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.R
import com.zenotv.app.VlcUserAgent
import com.zenotv.app.data.SourceImporter
import com.zenotv.app.player.QualityPolicy
import com.zenotv.app.ui.AddListActivity
import com.zenotv.app.ui.DetailActivity
import com.zenotv.app.ui.FavoritesActivity
import com.zenotv.app.ui.LiveTvActivity
import com.zenotv.app.ui.ManageStore
import com.zenotv.app.ui.PlayerActivity
import com.zenotv.app.ui.ProfilesActivity
import com.zenotv.app.ui.SettingsActivity
import com.zenotv.app.ui.UiMonitor
import com.zenotv.app.ui.VodActivity
import com.zenotv.app.update.UpdateChecker
import androidx.constraintlayout.widget.ConstraintLayout
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Build
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.DeviceStorage
import com.zenotv.app.data.M3uParser
import com.zenotv.app.feature.AudioFxManager
import com.zenotv.app.feature.GestureHandler
import com.zenotv.app.player.EngineId
import com.zenotv.app.player.EngineRouter
import com.zenotv.app.player.ExoEngine
import com.zenotv.app.player.IPlayerEngine
import com.zenotv.app.player.MpvEngine
import com.zenotv.app.player.PlaySource
import com.zenotv.app.player.PlaybackError
import com.zenotv.app.player.PlayerBudget
import com.zenotv.app.player.ProviderLessons
import com.zenotv.app.player.StabilityCoordinator
import com.zenotv.app.player.StabilityManager
import com.zenotv.app.player.ThroughputTracker
import com.zenotv.app.player.VlcEngine
import com.zenotv.app.report.CrashScrubber
import com.zenotv.app.service.PlaybackService
import com.zenotv.app.ui.tv.TvRemote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Self-test (plan §20, from v1.0.0; scope BUILD_SPEC §9): tests
 * everything in the app — the 7 prototype checks (engines, DNS,
 * stream connection, audio track, subtitles, remote & focus, local
 * storage) PLUS the checks the spec mandates beyond the 7: the
 * coverage matrix (§25-a), the four engine modes including the
 * «Lecture impossible» message with NO switch in every single-engine
 * mode, engine coexistence, the stability fault-injection scenarios,
 * the UI layouts (buttons present), the gestures, the volume boost
 * and the crash-report scrubbing.
 *
 * Every check returns PASS / FAIL / SKIP with a detail line, and the
 * screen shows what works and what doesn't. Checks are REAL: engine
 * constructors run, the coordinator is driven through fault
 * injection, layouts are inflated, the DNS is resolved over HTTPS,
 * the network is really hit. Anything not implemented is reported
 * FAIL — never faked green. (The prototype's self-test was a
 * simulation, always 7/7 — this one is not.)
 *
 * v1.0.2 (coach's order 2026-11-30): extended from 25 to 34
 * checks — the UI monitor, the engine / coordinator / UI report
 * types, list loading (m3u / m3u8 master / local file), max
 * quality, the 16:9 preview, navigation, search + favorites +
 * §41 store, settings + parental code, and the in-app update.
 * v1.0.6 adds check 35 (coordinator T-02/03/04/06/21/24/25/30).
 * Checks 26-35 test ALL app functions the plan requires, not
 * just the first 25.
 *
 * No user data is ever used here: stream probes hit example.com and
 * the GitHub API only; the M3U sample below is synthetic test data.
 *
 * The self-test is TEMPORARY — it is removed from the app when the
 * coach asks for it (same rule as Zeno Play).
 */
object SelfTest {

    enum class Status { PASS, FAIL, SKIP }

    data class Check(val id: String, val name: String, val status: Status, val detail: String)

    data class Result(val checks: List<Check>) {
        val passed: Int get() = checks.count { it.status == Status.PASS }
        val failed: Int get() = checks.count { it.status == Status.FAIL }
        val skipped: Int get() = checks.count { it.status == Status.SKIP }
    }

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun run(context: Context): Result = withContext(Dispatchers.IO) {
        val checks = mutableListOf<Check>()

        // Network state, shared by the network checks below.
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetworkInfo
        val online = net?.isConnected == true

        // --------------------------------------------------------------
        // 1-3 — Prototype check 1: the three playback engines.
        // catch Throwable: a missing native library throws
        // UnsatisfiedLinkError (an Error, not an Exception).
        // --------------------------------------------------------------
        checks += try {
            val eng = ExoEngine(context)
            eng.release()
            Check("eng-exo", "Moteur ExoPlayer", Status.PASS, "Initialisé")
        } catch (t: Throwable) {
            Check("eng-exo", "Moteur ExoPlayer", Status.FAIL, t.message ?: t.javaClass.simpleName)
        }

        checks += try {
            val eng = VlcEngine(context)
            eng.release()
            Check("eng-vlc", "Moteur VLC", Status.PASS, "Initialisé")
        } catch (t: Throwable) {
            Check("eng-vlc", "Moteur VLC", Status.FAIL, t.message ?: t.javaClass.simpleName)
        }

        checks += try {
            val eng = MpvEngine(context)
            eng.release()
            Check("eng-mpv", "Moteur mpv", Status.PASS, "Initialisé")
        } catch (t: Throwable) {
            Check("eng-mpv", "Moteur mpv", Status.FAIL, t.message ?: t.javaClass.simpleName)
        }

        // --------------------------------------------------------------
        // 4 — The four engine modes (BUILD_SPEC §6): router first pick
        // per mode + the AUTO decision table + the full chain.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val hls = PlaySource(id = "t1", title = "T", uri = "https://example.com/live.m3u8", isLive = true)
            val rtsp = PlaySource(id = "t2", title = "T", uri = "rtsp://example.com/stream")
            val ass = PlaySource(
                id = "t3", title = "T", uri = "https://example.com/film.mp4",
                subtitleUri = "https://example.com/subs.ass"
            )
            val drm = PlaySource(
                id = "t4", title = "T", uri = "https://example.com/film.mpd",
                drmLicenseUrl = "https://example.com/license"
            )
            expect(
                EngineRouter.firstEngine(hls, EngineRouter.Mode.AUTO, EngineId.EXO) == EngineId.EXO,
                "AUTO HLS -> EXO"
            )
            expect(
                EngineRouter.firstEngine(rtsp, EngineRouter.Mode.AUTO, EngineId.EXO) == EngineId.VLC,
                "AUTO RTSP -> VLC"
            )
            expect(
                EngineRouter.firstEngine(ass, EngineRouter.Mode.AUTO, EngineId.EXO) == EngineId.MPV,
                "AUTO ASS -> MPV"
            )
            expect(
                EngineRouter.firstEngine(drm, EngineRouter.Mode.AUTO, EngineId.EXO) == EngineId.EXO,
                "AUTO DRM -> EXO"
            )
            expect(
                EngineRouter.firstEngine(hls, EngineRouter.Mode.EXO_ONLY, EngineId.VLC) == EngineId.EXO,
                "EXO_ONLY -> EXO"
            )
            expect(
                EngineRouter.firstEngine(hls, EngineRouter.Mode.VLC_ONLY, EngineId.EXO) == EngineId.VLC,
                "VLC_ONLY -> VLC"
            )
            expect(
                EngineRouter.firstEngine(hls, EngineRouter.Mode.MPV_ONLY, EngineId.EXO) == EngineId.MPV,
                "MPV_ONLY -> MPV"
            )
            expect(
                EngineRouter.nextEngine(EngineId.EXO) == EngineId.VLC &&
                    EngineRouter.nextEngine(EngineId.VLC) == EngineId.MPV &&
                    EngineRouter.nextEngine(EngineId.MPV) == null,
                "chaîne EXO -> VLC -> MPV -> fin"
            )
            expect(
                EngineRouter.FALLBACK_CHAIN ==
                    listOf(EngineId.EXO, EngineId.VLC, EngineId.MPV),
                "FALLBACK_CHAIN = EXO, VLC, MPV"
            )
            if (failures.isEmpty()) {
                Check("modes-router", "Modes moteur (4)", Status.PASS, "AUTO + EXO/VLC/MPV seuls, chaîne complète")
            } else {
                Check("modes-router", "Modes moteur (4)", Status.FAIL, failures.joinToString("; "))
            }
        } catch (t: Throwable) {
            Check("modes-router", "Modes moteur (4)", Status.FAIL, t.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 5 — Single-engine mode (BUILD_SPEC §6, STRICT): NO automatic
        // switch in any single mode — not even to the next engine.
        // Retries on the same engine are allowed; a switch is not.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            for (engine in EngineId.values()) {
                val problem = singleModeNoSwitch(engine)
                if (problem != null) failures += "${engine.name}: $problem"
            }
            // Control: AUTO still switches (EXO -> VLC after retries).
            val auto = StabilityCoordinator()
            val live = PlaySource(id = "auto1", title = "T", uri = "https://example.com/live.m3u8", isLive = true)
            auto.start(live, EngineId.EXO)
            var last: StabilityCoordinator.Action? = null
            repeat(4) {
                val a = auto.onSignal(
                    StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")
                )
                last = a
                if (a is StabilityCoordinator.Action.RetrySameEngine ||
                    a is StabilityCoordinator.Action.SwitchEngine
                ) {
                    auto.resolveAction(a.token)
                }
            }
            if (last !is StabilityCoordinator.Action.SwitchEngine ||
                (last as StabilityCoordinator.Action.SwitchEngine).next != EngineId.VLC
            ) {
                failures += "AUTO: pas de bascule EXO -> VLC (dernier: ${last?.describe()})"
            }
            if (failures.isEmpty()) {
                Check(
                    "modes-single", "Mode seul : aucune bascule", Status.PASS,
                    "EXO/VLC/MPV seuls -> abandon, AUTO -> bascule"
                )
            } else {
                Check("modes-single", "Mode seul : aucune bascule", Status.FAIL, failures.joinToString("; "))
            }
        } catch (t: Throwable) {
            Check("modes-single", "Mode seul : aucune bascule", Status.FAIL, t.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 6 — The single-mode failure message must be exactly
        // «Lecture impossible» (BUILD_SPEC §6).
        // --------------------------------------------------------------
        checks += run {
            val text = try {
                context.getString(R.string.error_play)
            } catch (_: Exception) {
                ""
            }
            if (text.contains("Lecture impossible")) {
                Check("msg-fail", "Message « Lecture impossible »", Status.PASS, text)
            } else {
                Check(
                    "msg-fail", "Message « Lecture impossible »", Status.FAIL,
                    "texte actuel : «$text»"
                )
            }
        }

        // --------------------------------------------------------------
        // 7 — Prototype check 2: DNS resolution (plan 12-ج), over
        // HTTPS to the selected provider, never the system DNS.
        // --------------------------------------------------------------
        checks += if (!online) {
            Check("dns", "DNS", Status.SKIP, "Hors ligne — DNS non testé")
        } else try {
            val provider = DnsConfig.selectedProvider()
            val addresses = DnsConfig.currentDns.lookup("example.com")
            val answered = DnsConfig.lastAnsweringProvider
            Check(
                "dns", "DNS (${provider.label})", Status.PASS,
                "${addresses.size} adresse(s) — répondu par ${answered?.label ?: provider.label}"
            )
        } catch (e: Exception) {
            Check("dns", "DNS", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 8 — Prototype check 3: stream connection (real HTTPS hit on
        // example.com — connectivity only, no user content).
        // --------------------------------------------------------------
        checks += if (!online) {
            Check("stream", "Connexion au flux", Status.SKIP, "Hors ligne — flux non testé")
        } else try {
            val req = Request.Builder().url("https://example.com/").build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    Check("stream", "Connexion au flux", Status.PASS, "HTTP ${resp.code}")
                } else {
                    Check("stream", "Connexion au flux", Status.FAIL, "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            Check("stream", "Connexion au flux", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 9 — Prototype check 4: audio track — AudioManager + the
        // track-selection API on the unified contract and all engines.
        // --------------------------------------------------------------
        checks += try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val failures = mutableListOf<String>()
            if (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) <= 0) {
                failures += "STREAM_MUSIC indisponible"
            }
            val engines = listOf(
                ExoEngine::class.java, VlcEngine::class.java, MpvEngine::class.java
            )
            for (cls in engines) {
                val hasMethod = try {
                    cls.getMethod("selectAudioTrack", String::class.java)
                    true
                } catch (_: NoSuchMethodException) {
                    false
                }
                if (!hasMethod) failures += "${cls.simpleName}: selectAudioTrack absent"
                if (!IPlayerEngine::class.java.isAssignableFrom(cls)) {
                    failures += "${cls.simpleName}: pas un IPlayerEngine"
                }
            }
            try {
                ExoEngine::class.java.getMethod("audioSessionId")
            } catch (_: NoSuchMethodException) {
                failures += "ExoEngine: audioSessionId absent (EQ)"
            }
            if (failures.isEmpty()) {
                Check("audio", "Piste audio", Status.PASS, "AudioManager + sélection sur 3 moteurs")
            } else {
                Check("audio", "Piste audio", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("audio", "Piste audio", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 10 — Prototype check 5: subtitles — selection API on all
        // three engines.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            val engines = listOf(
                ExoEngine::class.java, VlcEngine::class.java, MpvEngine::class.java
            )
            for (cls in engines) {
                val hasMethod = try {
                    cls.getMethod("selectSubtitleTrack", String::class.java)
                    true
                } catch (_: NoSuchMethodException) {
                    false
                }
                if (!hasMethod) failures += "${cls.simpleName}: selectSubtitleTrack absent"
            }
            if (failures.isEmpty()) {
                Check("subs", "Sous-titres", Status.PASS, "Sélection sur 3 moteurs")
            } else {
                Check("subs", "Sous-titres", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("subs", "Sous-titres", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 11 — Prototype check 6: remote & focus — TvRemote key
        // routing, back layers and focus memory (pure logic).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)
            expect(
                TvRemote.routeKey(KeyEvent.KEYCODE_DPAD_UP, down) == TvRemote.KeyResult.NOT_HANDLED,
                "DPAD_UP -> écran"
            )
            expect(
                TvRemote.routeKey(KeyEvent.KEYCODE_DPAD_CENTER, down) == TvRemote.KeyResult.NOT_HANDLED,
                "DPAD_CENTER -> écran"
            )
            expect(
                TvRemote.routeKey(KeyEvent.KEYCODE_BACK, down) == TvRemote.KeyResult.EXIT_SCREEN,
                "BACK -> EXIT_SCREEN"
            )
            expect(
                TvRemote.routeKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, down) == TvRemote.KeyResult.HANDLED,
                "MEDIA_PLAY_PAUSE -> contrôleur"
            )
            expect(
                TvRemote.routeKey(KeyEvent.KEYCODE_MEDIA_NEXT, down) == TvRemote.KeyResult.HANDLED,
                "MEDIA_NEXT -> contrôleur"
            )
            expect(TvRemote.backLayer(true, true) == TvRemote.BackLayer.SHEET, "back: feuille d'abord")
            expect(TvRemote.backLayer(false, true) == TvRemote.BackLayer.PLAYER, "back: lecteur ensuite")
            expect(TvRemote.backLayer(false, false) == TvRemote.BackLayer.SCREEN, "back: écran enfin")
            val memory = TvRemote.FocusMemory()
            memory.remember("live", 12345)
            expect(memory.lastFocusedViewId("live") == 12345, "mémoire focus: aller-retour")
            memory.clear("live")
            expect(memory.lastFocusedViewId("live") == null, "mémoire focus: effacée")
            if (failures.isEmpty()) {
                Check("remote", "Télécommande & focus", Status.PASS, "Routage + back + mémoire focus")
            } else {
                Check("remote", "Télécommande & focus", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("remote", "Télécommande & focus", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 12 — UI layouts: every screen inflates and its key buttons
        // exist (real check of button placement, BUILD_SPEC §9).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            val inflater = LayoutInflater.from(context)
            val layouts = listOf(
                Triple(
                    "principale", R.layout.activity_main,
                    listOf(R.id.btnAdd, R.id.btnSettings, R.id.posterGrid)
                ),
                Triple(
                    "lecteur", R.layout.activity_player,
                    listOf(R.id.surfaceView, R.id.gestureOverlay, R.id.btnPlayPause, R.id.seekBar)
                ),
                Triple(
                    "réglages", R.layout.activity_settings,
                    listOf(R.id.btnCheckUpdate, R.id.btnSelfTest, R.id.spinnerEngine, R.id.spinnerDns, R.id.switchErrorReporting)
                ),
                Triple(
                    "autotest", R.layout.activity_self_test,
                    listOf(R.id.btnRunTest, R.id.summaryText, R.id.resultsText, R.id.btnSendReport)
                ),
                // v1.0.2 (coach's order 2026-11-30): every screen, not
                // just the first four — the check must catch a button
                // that exists in the plan but not in the layout.
                Triple(
                    "live-tv", R.layout.activity_live_tv,
                    listOf(
                        R.id.sideRail, R.id.searchPackages, R.id.searchChannels,
                        R.id.packagesList, R.id.channelsList,
                        R.id.previewSurface, R.id.previewArt
                    )
                ),
                Triple(
                    "vod", R.layout.activity_vod,
                    listOf(
                        R.id.packagesList, R.id.searchPackages,
                        R.id.btnPlay, R.id.btnDetails, R.id.btnFavorite
                    )
                ),
                Triple(
                    "ajout-liste", R.layout.activity_add_list,
                    listOf(
                        R.id.btnAddList, R.id.btnChooseFile, R.id.btnPaste,
                        R.id.editUrl, R.id.editName, R.id.loginOverlay,
                        R.id.overlayProgress
                    )
                ),
                Triple(
                    "détail", R.layout.activity_detail,
                    listOf(R.id.btnPlay, R.id.btnFavorite, R.id.btnBack, R.id.btnMyList)
                ),
                Triple(
                    "favoris", R.layout.activity_favorites,
                    listOf(
                        R.id.btnGoLive, R.id.btnGoMovies, R.id.btnGoSeries,
                        R.id.favChannelsList, R.id.favFilmsList
                    )
                ),
                Triple(
                    "profils", R.layout.activity_profiles,
                    listOf(R.id.profilesList, R.id.btnAddProfile)
                ),
                Triple(
                    "gestion-§41", R.layout.dialog_manage,
                    listOf(
                        R.id.btnManageOk, R.id.btnManageCancel, R.id.btnManageClose,
                        R.id.btnManageUp, R.id.btnManageDown,
                        R.id.manageOptions, R.id.manageBody
                    )
                )
            )
            for ((name, layoutId, viewIds) in layouts) {
                try {
                    val root = inflater.inflate(layoutId, null)
                    for (id in viewIds) {
                        if (root.findViewById<View>(id) == null) {
                            failures += "$name: vue $id absente"
                        }
                    }
                } catch (t: Throwable) {
                    failures += "$name: gonflage échoué (${t.message})"
                }
            }
            if (failures.isEmpty()) {
                Check("ui-layouts", "Interfaces (boutons)", Status.PASS, "${layouts.size} écrans gonflés, boutons présents")
            } else {
                Check("ui-layouts", "Interfaces (boutons)", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("ui-layouts", "Interfaces (boutons)", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 13 — Prototype check 7: local storage (rule 12-d).
        // --------------------------------------------------------------
        checks += try {
            val root = DeviceStorage.ensureFolders(context)
            val backup = DeviceStorage.backupDatabase(context)
            val where = if (DeviceStorage.hasAllFilesAccess(context)) {
                "dossier partagé"
            } else {
                "dossier de l'application"
            }
            val ok = root.exists() && root.isDirectory &&
                File(root, "Backups").exists() &&
                backup != null && backup.exists()
            Check(
                "storage", "Stockage local",
                if (ok) Status.PASS else Status.FAIL,
                "${root.absolutePath} ($where)"
            )
        } catch (e: Exception) {
            Check("storage", "Stockage local", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 14 — Room database opens.
        // v1.0.5 (R-06): the old check called libraryDao().all(),
        // which materialised the whole library (150k rows) and OOM'd
        // on a weak device. A COUNT probe proves the DB opens and
        // reads with O(1) memory.
        // --------------------------------------------------------------
        checks += try {
            val db = AppDatabase.get(context)
            val catalog = db.catalogDao()
            var total = 0
            for (p in db.profileDao().all()) {
                total += catalog.countChannelsByProfile(p.id)
                total += catalog.countMoviesByProfile(p.id)
                total += catalog.countSeriesByProfile(p.id)
            }
            Check("db", "Base de données", Status.PASS, "Ouverte ($total éléments)")
        } catch (e: Exception) {
            Check("db", "Base de données", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 15 — M3U parser + classifier + NO-DROP rule (synthetic data).
        // --------------------------------------------------------------
        checks += try {
            val sample = """
                #EXTINF:-1 tvg-logo="x" group-title="Cinéma",Film Test
                http://example.com/film.mkv
                #EXTINF:-1 group-title="Séries",Série S01E01
                http://example.com/s01e01.mkv
                #EXTINF:-1 group-title="Infos",Chaîne Test
                http://example.com/live.m3u8
                #EXTINF:-1 group-title="Cinéma",Film Test
                http://example.com/film2.mkv
                #EXTINF:-1 group-title="Infos",Chaîne Test 2
                http://example.com/live.m3u8
                http://example.com/autre-film.mp4
                #EXTINF:-1 group-title="Infos",Sans URL
            """.trimIndent()
            val result = M3uParser.parse(sample.reader().buffered())
            val entries = result.entries
            val cls = M3uParser.classify(entries)
            if (entries.size == 6 && cls.films.size == 3 &&
                cls.series.size == 1 && cls.channels.size == 2 &&
                result.malformedLines == 1
            ) {
                Check("m3u", "Analyseur M3U", Status.PASS, "6 entrées, 0 perdue")
            } else {
                Check(
                    "m3u", "Analyseur M3U", Status.FAIL,
                    "entrées=${entries.size} films=${cls.films.size} " +
                        "séries=${cls.series.size} chaînes=${cls.channels.size} " +
                        "malformées=${result.malformedLines}"
                )
            }
        } catch (e: Exception) {
            Check("m3u", "Analyseur M3U", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 16 — Network available.
        // --------------------------------------------------------------
        checks += if (online) {
            Check("network", "Réseau", Status.PASS, net?.typeName ?: "Connecté")
        } else {
            Check("network", "Réseau", Status.SKIP, "Hors ligne — flux réseau non testés")
        }

        // --------------------------------------------------------------
        // 17 — Update endpoint reachable (GitHub API).
        // --------------------------------------------------------------
        checks += if (!online) {
            Check("update", "Serveur de mise à jour", Status.SKIP, "Hors ligne — non testé")
        } else try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/mokni3009-prog/ZenoTV/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful || resp.code == 404) {
                    Check("update", "Serveur de mise à jour", Status.PASS, "HTTP ${resp.code}")
                } else {
                    Check("update", "Serveur de mise à jour", Status.FAIL, "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            Check("update", "Serveur de mise à jour", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 18 — Error reporter endpoint reachable. Any HTTP response
        // proves the endpoint is up; no key, no user data is sent.
        // --------------------------------------------------------------
        checks += if (!online) {
            Check("reporter", "Rapports d'erreurs", Status.SKIP, "Hors ligne — non testé")
        } else try {
            val req = Request.Builder()
                .url("https://zeno-crash-reporter.streammaster.workers.dev/report")
                .build()
            http.newCall(req).execute().use { resp ->
                Check("reporter", "Rapports d'erreurs", Status.PASS, "HTTP ${resp.code}")
            }
        } catch (e: Exception) {
            Check("reporter", "Rapports d'erreurs", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 19 — User-Agent = VLC (plan 12-b).
        // --------------------------------------------------------------
        checks += run {
            val ua = VlcUserAgent.value
            val ok = ua.matches(Regex("VLC/\\d+\\.\\d+\\.\\d+ LibVLC/\\d+\\.\\d+\\.\\d+"))
            Check(
                "ua", "User-Agent VLC",
                if (ok) Status.PASS else Status.FAIL, ua
            )
        }

        // --------------------------------------------------------------
        // 20 — Crash-report scrubbing (BUILD_SPEC §10, strict): a
        // report full of user data must come out clean — and a dirty
        // report must be detectable before sending.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val dirtyUrl = "ExoPlayer: https://playlist.example.net:8080/get.php?" +
                "username=abc&password=def — /storage/emulated/0/Zeno TV/ma-liste.m3u"
            val cleanUrl = CrashScrubber.scrub(dirtyUrl)
            expect(CrashScrubber.containsUserData(dirtyUrl), "détecte l'URL sale")
            expect(CrashScrubber.isClean(cleanUrl), "URL nettoyée")
            expect(!cleanUrl.contains("playlist") && !cleanUrl.contains("username") &&
                !cleanUrl.contains(".m3u"), "rien ne subsiste de l'URL")
            val dirtyIds = "MAC 00:1A:2B:3C:4D:5E depuis 192.168.1.10 " +
                "et 2001:0db8:85a3:0000:0000:8a2e:0370:7334"
            val cleanIds = CrashScrubber.scrub(dirtyIds)
            expect(CrashScrubber.isClean(cleanIds), "MAC/IP/IPv6 nettoyés")
            expect(!cleanIds.contains("00:1A") && !cleanIds.contains("192.168") &&
                !cleanIds.contains("2001:0db8"), "rien ne subsiste des identifiants")
            expect(!CrashScrubber.containsUserData("plain crash message"), "message propre accepté")
            val report = CrashScrubber.scrubReport(
                "ExoPlayer: https://evil.example/x.m3u8",
                "at com.zenotv.app.player.ExoEngine.prepare(ExoEngine.kt:275)",
                mapOf("engine" to "EXO")
            )
            expect(report != null, "rapport nettoyable accepté")
            if (report != null) {
                expect(!report.first.contains("evil"), "message nettoyé")
                expect(report.second.contains("com.zenotv.app"), "trace lisible (paquet gardé)")
                expect(CrashScrubber.isClean(report.first + report.second), "rapport final propre")
            }
            if (failures.isEmpty()) {
                Check("scrub", "Nettoyage des rapports", Status.PASS, "URL/MAC/IP/chemins effacés, paquet gardé")
            } else {
                Check("scrub", "Nettoyage des rapports", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("scrub", "Nettoyage des rapports", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 21 — Gestures (BUILD_SPEC rule 26): 10 dp threshold,
        // horizontal drag = ±10 s per 10 dp step.
        // --------------------------------------------------------------
        checks += try {
            val density = context.resources.displayMetrics.density
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            expect(GestureHandler.DRAG_THRESHOLD_DP == 10f, "seuil = 10 dp")
            expect(GestureHandler.horizontalSeekMs(10f * density, density) == 10_000L, "10 dp -> +10 s")
            expect(GestureHandler.horizontalSeekMs(-10f * density, density) == -10_000L, "-10 dp -> -10 s")
            expect(GestureHandler.horizontalSeekMs(25f * density, density) == 20_000L, "25 dp -> +20 s")
            expect(GestureHandler.horizontalSeekMs(5f * density, density) == 0L, "5 dp -> 0 (sous le seuil)")
            if (failures.isEmpty()) {
                Check("gestures", "Gestes (±10 s / 10 dp)", Status.PASS, "Seuil 10 dp, ±10 s par pas")
            } else {
                Check("gestures", "Gestes (±10 s / 10 dp)", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("gestures", "Gestes (±10 s / 10 dp)", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 22 — Audio FX: 10-band EQ (clamped, persisted) + volume
        // boost to 200% with a soft knee (true +6 dB at 200%).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val fx = AudioFxManager()
            expect(AudioFxManager.boostedGain(0.5f) == 0.5f, "gain 50 % linéaire")
            expect(AudioFxManager.boostedGain(0.9f) == 0.9f, "gain 90 % = genou")
            expect(AudioFxManager.boostedGain(2.0f) == 2.0f, "gain 200 % = +6 dB réels")
            var prev = 0f
            var monotonic = true
            var f = 0f
            while (f <= 2.001f) {
                val g = AudioFxManager.boostedGain(f)
                if (g < prev - 0.0001f) monotonic = false
                prev = g
                f += 0.1f
            }
            expect(monotonic, "courbe monotone 0 -> 200 %")
            val saved = com.zenotv.app.Prefs.eqBands.copyOf()
            try {
                fx.setBand(0, 99f)
                expect(fx.bandLevels[0] == 15f, "bande clampée à +15 dB")
                fx.setBand(10, 5f) // out of range: ignored, no crash
                expect(fx.bandLevels.size == 10, "10 bandes")
                for (preset in AudioFxManager.EqPreset.values()) {
                    if (preset.levels.size != 10) failures += "preset ${preset.name}: pas 10 bandes"
                }
            } finally {
                com.zenotv.app.Prefs.eqBands = saved
            }
            if (failures.isEmpty()) {
                Check("audiofx", "Égaliseur + volume 200 %", Status.PASS, "10 bandes, genou, +6 dB à 200 %")
            } else {
                Check("audiofx", "Égaliseur + volume 200 %", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("audiofx", "Égaliseur + volume 200 %", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 23 — Playback notification: the foreground service is
        // declared in the manifest (real check via PackageManager).
        // --------------------------------------------------------------
        checks += try {
            context.packageManager.getServiceInfo(
                ComponentName(context, PlaybackService::class.java), 0
            )
            val channelState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
                val channel = nm.getNotificationChannel(PlaybackService.CHANNEL_ID)
                if (channel != null) "canal créé" else "canal créé au démarrage du service"
            } else {
                "pas de canaux avant Android 8"
            }
            Check("notif", "Notifications", Status.PASS, "Service déclaré ; $channelState")
        } catch (e: PackageManager.NameNotFoundException) {
            Check("notif", "Notifications", Status.FAIL, "PlaybackService non déclaré")
        } catch (e: Exception) {
            Check("notif", "Notifications", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 24 — Coverage matrix (BUILD_SPEC §25-a): every technique on
        // every engine in every mode — spot-check the tables the
        // matrix is built from, plus the 3-engine chain termination.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LIVE,
                    StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "live-edge actif en LIVE"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.VOD,
                    StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "pas de live-edge en VOD"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL,
                    StabilityCoordinator.Mechanism.SILENT_RETRY
                ),
                "pas de retry réseau en LOCAL"
            )
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL,
                    StabilityCoordinator.Mechanism.RESUME_POSITION
                ),
                "reprise en LOCAL"
            )
            val live = PlaySource(id = "m1", title = "T", uri = "https://example.com/live.m3u8", isLive = true)
            val local = PlaySource(id = "m2", title = "T", uri = "file:///sdcard/film.mp4")
            val vod = PlaySource(id = "m3", title = "T", uri = "https://example.com/film.mp4")
            expect(StabilityCoordinator.modeFor(live) == StabilityCoordinator.PlaybackMode.LIVE, "mode LIVE")
            expect(StabilityCoordinator.modeFor(local) == StabilityCoordinator.PlaybackMode.LOCAL, "mode LOCAL")
            expect(StabilityCoordinator.modeFor(vod) == StabilityCoordinator.PlaybackMode.VOD, "mode VOD")
            // The chain terminates: at most two switches, then GiveUp.
            var steps = 0
            var next: EngineId? = EngineId.EXO
            while (next != null && steps < 5) {
                next = EngineRouter.nextEngine(next)
                steps++
            }
            expect(next == null && steps == 3, "chaîne se termine (3 moteurs)")
            if (failures.isEmpty()) {
                Check("matrix", "Matrice de couverture", Status.PASS, "LIVE/VOD/LOCAL + chaîne 3 moteurs")
            } else {
                Check("matrix", "Matrice de couverture", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("matrix", "Matrice de couverture", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 25 — Coexistence: combined fault injection at the coordinator
        // (plan §34). Pure logic, no playback: drives the single
        // arbitration owner through multi-fault scenarios and asserts
        // the exact action sequence — retry budget, coalescing of the
        // same failure arriving twice, switch chain EXO -> VLC -> MPV,
        // offline defer, user-wins, and the per-mode activation table.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            // --- A: LIVE escalation — retry x3, switch VLC, switch MPV, give up.
            val cA = StabilityCoordinator()
            val live = PlaySource(
                id = "live1", title = "Live",
                uri = "http://example.com/live.m3u8", isLive = true
            )
            cA.start(live, EngineId.EXO)
            val a1 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a1 is StabilityCoordinator.Action.RetrySameEngine && a1.backoffMs == 1000L && a1.atLiveEdge,
                "A1 retry#1 1000ms live-edge"
            )
            expect(
                cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")) is StabilityCoordinator.Action.None,
                "A2 duplicate error coalesced"
            )
            expect(cA.onSignal(StabilityCoordinator.Signal.Freeze) is StabilityCoordinator.Action.None, "A3 freeze coalesced")
            cA.resolveAction(a1.token)
            val a2 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a2 is StabilityCoordinator.Action.RetrySameEngine && a2.backoffMs == 2000L,
                "A4 retry#2 2000ms"
            )
            cA.resolveAction(a2.token)
            val a3 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a3 is StabilityCoordinator.Action.RetrySameEngine && a3.backoffMs == 4000L,
                "A5 retry#3 4000ms"
            )
            cA.resolveAction(a3.token)
            val a4 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a4 is StabilityCoordinator.Action.SwitchEngine && a4.next == EngineId.VLC,
                "A6 switch->VLC"
            )
            expect(
                cA.onSignal(StabilityCoordinator.Signal.PrepareTimeout) is StabilityCoordinator.Action.None,
                "A7 timeout ignored during switch"
            )
            cA.resolveAction(a4.token)
            val a5 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a5 is StabilityCoordinator.Action.SwitchEngine && a5.next == EngineId.MPV,
                "A8 switch->MPV"
            )
            cA.resolveAction(a5.token)
            expect(
                cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")) is StabilityCoordinator.Action.GiveUp,
                "A9 give-up after all three engines"
            )
            val cA2 = StabilityCoordinator()
            cA2.start(live, EngineId.EXO)
            expect(
                cA2.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.DRM, "x")) is StabilityCoordinator.Action.GiveUp,
                "A10 DRM give-up"
            )

            // --- B: LOCAL — no network retry, straight through the chain.
            val cB = StabilityCoordinator()
            val local = PlaySource(
                id = "loc1", title = "Local", uri = "file:///sdcard/film.mp4"
            )
            cB.start(local, EngineId.EXO)
            val b1 = cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(b1 is StabilityCoordinator.Action.SwitchEngine, "B1 local skips retry")
            cB.resolveAction((b1 as StabilityCoordinator.Action.SwitchEngine).token)
            val b2 = cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.CORRUPT_FILE, "x"))
            expect(
                b2 is StabilityCoordinator.Action.SwitchEngine &&
                    (b2 as StabilityCoordinator.Action.SwitchEngine).next == EngineId.MPV,
                "B2 switch->MPV"
            )
            cB.resolveAction((b2 as StabilityCoordinator.Action.SwitchEngine).token)
            expect(
                cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.CORRUPT_FILE, "x")) is StabilityCoordinator.Action.GiveUp,
                "B3 give-up on MPV"
            )

            // --- C: OFFLINE defer, retry fires when network returns.
            val cC = StabilityCoordinator()
            val vod = PlaySource(
                id = "vod1", title = "VOD", uri = "https://example.com/film.mp4"
            )
            cC.start(vod, EngineId.EXO)
            expect(
                cC.onSignal(
                    StabilityCoordinator.Signal.NetworkClassChanged(
                        StabilityManager.NetworkClass.OFFLINE
                    )
                ) is StabilityCoordinator.Action.None,
                "C0 offline noted"
            )
            val c1 = cC.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(c1 is StabilityCoordinator.Action.DeferUntilNetwork, "C1 deferred while offline")
            expect(cC.silentRetryCount() == 0, "C2 budget not burned")
            expect(cC.onSignal(StabilityCoordinator.Signal.Freeze) is StabilityCoordinator.Action.None, "C3 freeze coalesced while deferred")
            val c2 = cC.onSignal(
                StabilityCoordinator.Signal.NetworkClassChanged(
                    StabilityManager.NetworkClass.FAST
                )
            )
            expect(
                c2 is StabilityCoordinator.Action.RetrySameEngine && !(c2 as StabilityCoordinator.Action.RetrySameEngine).atLiveEdge &&
                    c2.backoffMs == 1000L,
                "C4 deferred retry fires on return"
            )

            // --- D: user action cancels a pending retry.
            val cD = StabilityCoordinator()
            cD.start(vod, EngineId.EXO)
            val d1 = cD.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(d1 is StabilityCoordinator.Action.RetrySameEngine, "D1 retry decided")
            expect(cD.onSignal(StabilityCoordinator.Signal.UserSeek) is StabilityCoordinator.Action.None, "D2 user seek noted")
            expect(
                !cD.isCurrent((d1 as StabilityCoordinator.Action.RetrySameEngine).token),
                "D3 retry token dead"
            )

            // --- E: per-mode activation table + mode detection.
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LIVE, StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "E1 live edge in LIVE"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.VOD, StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "E2 no live edge in VOD"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL, StabilityCoordinator.Mechanism.SILENT_RETRY
                ),
                "E3 no silent retry in LOCAL"
            )
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL, StabilityCoordinator.Mechanism.RESUME_POSITION
                ),
                "E4 resume in LOCAL"
            )
            expect(StabilityCoordinator.modeFor(live) == StabilityCoordinator.PlaybackMode.LIVE, "E5 mode LIVE")
            expect(StabilityCoordinator.modeFor(local) == StabilityCoordinator.PlaybackMode.LOCAL, "E6 mode LOCAL")
            expect(StabilityCoordinator.modeFor(vod) == StabilityCoordinator.PlaybackMode.VOD, "E7 mode VOD")

            if (failures.isEmpty()) {
                Check(
                    "coexist", "Stabilité combinée", Status.PASS,
                    "5 scénarios, 28 assertions"
                )
            } else {
                Check(
                    "coexist", "Stabilité combinée", Status.FAIL,
                    failures.joinToString("; ")
                )
            }
        } catch (e: Exception) {
            Check("coexist", "Stabilité combinée", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 26 — Continuous UI monitor (v1.0.2): UiMonitor started, and
        // the last rail / button verifications it recorded. FAIL when
        // a recorded check found a fault; SKIP when no screen has
        // been verified yet (the test ran before any resume).
        // --------------------------------------------------------------
        checks += run {
            val rail = UiMonitor.lastRailCheck
            val buttons = UiMonitor.lastButtonCheck
            when {
                !UiMonitor.started -> Check(
                    "ui-monitor", "Surveillance de l'interface",
                    Status.FAIL, "UiMonitor non démarré"
                )
                rail == null && buttons == null -> Check(
                    "ui-monitor", "Surveillance de l'interface",
                    Status.SKIP, "aucun écran vérifié encore"
                )
                else -> {
                    val faults = mutableListOf<String>()
                    if (rail != null && !rail.ok) {
                        faults += "rail ${rail.activity}: attendu ${rail.expectedDp}dp, " +
                            "mesuré ${rail.actualDp}dp, labels=${rail.labelsVisible}"
                    }
                    if (buttons != null && buttons.faults.isNotEmpty()) {
                        faults += "boutons ${buttons.activity}: ${buttons.faults.joinToString(", ")}"
                    }
                    if (faults.isEmpty()) {
                        Check(
                            "ui-monitor", "Surveillance de l'interface", Status.PASS,
                            "rail ${rail?.activity ?: "?"} OK, " +
                                "${buttons?.checked ?: 0} bouton(s) vérifié(s)"
                        )
                    } else {
                        Check(
                            "ui-monitor", "Surveillance de l'interface",
                            Status.FAIL, faults.joinToString("; ")
                        )
                    }
                }
            }
        }

        // --------------------------------------------------------------
        // 27 — Engine / coordinator / UI reports scrub clean (v1.0.2):
        // sample payloads of the new report types must pass
        // CrashScrubber — and a dirty payload must still be redacted.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val samples = listOf(
                Triple(
                    "engine-error EXO NETWORK attempt=1 chain=exo:NETWORK>vlc:UNKNOWN live=true",
                    "at com.zenotv.app.player.ExoEngine.prepare(ExoEngine.kt:275)",
                    mapOf("engine" to "EXO", "type" to "engine-error")
                ),
                Triple(
                    "coord-switch-failed from=EXO to=VLC action=SwitchEngine",
                    "at com.zenotv.app.player.PlayerController.executeStabilityAction(PlayerController.kt:1)",
                    mapOf("type" to "coord-switch-failed")
                ),
                Triple(
                    "ui-rail LiveTvActivity expected=62 actual=168 labels=true",
                    "at com.zenotv.app.ui.UiMonitor.checkRail(UiMonitor.kt:1)",
                    mapOf("type" to "ui-rail")
                ),
                Triple(
                    "ui-button SettingsActivity btnSelfTest:no-handler",
                    "at com.zenotv.app.ui.UiMonitor.checkButtons(UiMonitor.kt:1)",
                    mapOf("type" to "ui-button")
                )
            )
            for ((msg, trace, extras) in samples) {
                val report = CrashScrubber.scrubReport(msg, trace, extras)
                expect(report != null, "rapport accepté : $msg")
                if (report != null) {
                    expect(
                        CrashScrubber.isClean(report.first + report.second),
                        "rapport propre : ${extras["type"]}"
                    )
                }
            }
            val dirty = CrashScrubber.scrubReport(
                "engine-error https://evil.example/x.m3u8",
                "at com.zenotv.app.player.ExoEngine.prepare(ExoEngine.kt:275)",
                mapOf("engine" to "EXO")
            )
            expect(dirty != null && !dirty.first.contains("evil"), "URL sale effacée")
            if (failures.isEmpty()) {
                Check("report-types", "Rapports moteur / coordinateur / interface", Status.PASS, "4 types nettoyés, URL sale effacée")
            } else {
                Check("report-types", "Rapports moteur / coordinateur / interface", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("report-types", "Rapports moteur / coordinateur / interface", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 28 — List loading (v1.0.2): discovery counts arithmetic,
        // m3u8 master-manifest detection, local-file parse, and the
        // no-drop invariant (entries == films + series + channels).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val counts = SourceImporter.SourceCounts(channels = 3, films = 1, series = 2, packages = 5)
            expect(counts.total == 11, "total = 3+1+2+5 = 11 (reçu ${counts.total})")
            expect(counts.itemsTotal == 6, "itemsTotal = 3+1+2 = 6 (reçu ${counts.itemsTotal})")
            val master = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
                https://example.com/low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
                https://example.com/mid.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
                https://example.com/high.m3u8
            """.trimIndent()
            val masterResult = M3uParser.parse(master.reader().buffered())
            expect(masterResult.mediaPlaylist, "manifeste maître détecté")
            expect(masterResult.entries.size == 3, "3 renditions lues (reçu ${masterResult.entries.size})")
            expect(
                masterResult.entries.all { it.url.endsWith(".m3u8") },
                "renditions = URLs .m3u8"
            )
            val tmp = File(context.cacheDir, "selftest-list.m3u")
            try {
                tmp.writeText(
                    """
                    #EXTINF:-1 tvg-logo="x" group-title="Cinéma",Film Test
                    http://example.com/film.mkv
                    #EXTINF:-1 group-title="Séries",Série S01E01
                    http://example.com/s01e01.mkv
                    #EXTINF:-1 group-title="Infos",Chaîne Test
                    http://example.com/live.m3u8
                    #EXTINF:-1 group-title="Cinéma",Film Test
                    http://example.com/film2.mkv
                    #EXTINF:-1 group-title="Infos",Chaîne Test 2
                    http://example.com/live.m3u8
                    http://example.com/autre-film.mp4
                    #EXTINF:-1 group-title="Infos",Sans URL
                    """.trimIndent()
                )
                val fileResult = M3uParser.parse(tmp.bufferedReader())
                val cls = M3uParser.classify(fileResult.entries)
                expect(fileResult.entries.size == 6, "fichier local : 6 entrées (reçu ${fileResult.entries.size})")
                expect(
                    cls.films.size == 3 && cls.series.size == 1 && cls.channels.size == 2,
                    "fichier local : 3 films / 1 série / 2 chaînes"
                )
                expect(fileResult.malformedLines == 1, "fichier local : 1 ligne malformée")
                expect(
                    fileResult.entries.size == cls.films.size + cls.series.size + cls.channels.size,
                    "aucune entrée perdue (6 = 3+1+2)"
                )
            } finally {
                tmp.delete()
            }
            if (failures.isEmpty()) {
                Check("list-loading", "Chargement des listes", Status.PASS, "compteurs + maître m3u8 + fichier local, 0 perdu")
            } else {
                Check("list-loading", "Chargement des listes", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("list-loading", "Chargement des listes", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 29 — Max quality (v1.0.2): QualityPolicy defaults = highest
        // rendition always (no ABR downshift, no caps, hardware
        // decoding) + the isPlayableUri guard accepts real streams
        // and rejects only invalid URIs.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val policy = QualityPolicy()
            expect(!policy.allowAbrDownshift, "pas de descente ABR")
            expect(
                policy.maxWidth == Int.MAX_VALUE &&
                    policy.maxHeight == Int.MAX_VALUE &&
                    policy.maxBitrate == Long.MAX_VALUE,
                "aucun plafond de résolution / débit"
            )
            expect(policy.preferHardwareDecoding, "décodage matériel")
            expect(EngineRouter.isPlayableUri("https://example.com/live.m3u8"), "https HLS accepté")
            expect(EngineRouter.isPlayableUri("http://example.com/list.m3u"), "http accepté")
            expect(EngineRouter.isPlayableUri("rtsp://example.com/s"), "rtsp accepté")
            expect(EngineRouter.isPlayableUri("file:///sdcard/film.mp4"), "fichier local accepté")
            expect(!EngineRouter.isPlayableUri(null), "null rejeté")
            expect(!EngineRouter.isPlayableUri(""), "vide rejeté")
            expect(!EngineRouter.isPlayableUri("   "), "espaces rejetés")
            expect(!EngineRouter.isPlayableUri("notaurl"), "mot nu rejeté")
            expect(!EngineRouter.isPlayableUri("ftp://example.com/x"), "ftp rejeté")
            expect(!EngineRouter.isPlayableUri("relative/path.m3u8"), "chemin relatif rejeté")
            if (failures.isEmpty()) {
                Check("max-quality", "Qualité maximale + garde URI", Status.PASS, "ABR désactivé, 4 URI valides / 6 invalides")
            } else {
                Check("max-quality", "Qualité maximale + garde URI", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("max-quality", "Qualité maximale + garde URI", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 30 — Preview 16:9 (v1.0.2): the Live TV preview surface and
        // its art both carry dimensionRatio "H,16:9".
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            val inflater = LayoutInflater.from(context)
            val root = inflater.inflate(R.layout.activity_live_tv, null)
            for (id in listOf(R.id.previewSurface, R.id.previewArt)) {
                val view = root.findViewById<View>(id)
                if (view == null) {
                    failures += "vue $id absente"
                    continue
                }
                val params = view.layoutParams as? ConstraintLayout.LayoutParams
                if (params == null) {
                    failures += "vue $id : pas de ConstraintLayout.LayoutParams"
                } else if (params.dimensionRatio != "H,16:9") {
                    failures += "vue $id : ratio «${params.dimensionRatio}» (attendu H,16:9)"
                }
            }
            if (failures.isEmpty()) {
                Check("preview-169", "Aperçu 16:9", Status.PASS, "surface + art en H,16:9")
            } else {
                Check("preview-169", "Aperçu 16:9", Status.FAIL, failures.joinToString("; "))
            }
        } catch (t: Throwable) {
            Check("preview-169", "Aperçu 16:9", Status.FAIL, t.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 31 — Navigation (v1.0.2): every screen is declared in the
        // manifest, and the VOD modes are the two expected values.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            val activities = listOf(
                LiveTvActivity::class.java, VodActivity::class.java,
                FavoritesActivity::class.java, SettingsActivity::class.java,
                ProfilesActivity::class.java, PlayerActivity::class.java,
                DetailActivity::class.java, AddListActivity::class.java
            )
            for (cls in activities) {
                try {
                    context.packageManager.getActivityInfo(
                        ComponentName(context, cls), 0
                    )
                } catch (_: PackageManager.NameNotFoundException) {
                    failures += "${cls.simpleName} non déclaré"
                }
            }
            if (VodActivity.MODE_MOVIES != "movies") failures += "MODE_MOVIES != movies"
            if (VodActivity.MODE_SERIES != "series") failures += "MODE_SERIES != series"
            if (failures.isEmpty()) {
                Check("navigation", "Navigation (8 écrans)", Status.PASS, "8 activités déclarées, modes movies/series")
            } else {
                Check("navigation", "Navigation (8 écrans)", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("navigation", "Navigation (8 écrans)", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 32 — Search + favorites + §41 store (v1.0.2, read-only on
        // user data): nonsense queries return empty without crashing,
        // a favorite toggle on a nonexistent id touches nothing, and
        // the §41 manage store round-trips a test package (cleaned
        // up afterwards).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val db = AppDatabase.get(context)
            val catalog = db.catalogDao()
            expect(catalog.searchChannels("zzz-no-such-channel").isEmpty(), "recherche absente -> vide")
            catalog.searchChannels("%") // no crash on a wildcard
            catalog.searchMovies("zzz-no-such-film")
            catalog.searchSeries("zzz-no-such-series")
            catalog.searchEpisodes("zzz-no-such-episode")
            val library = db.libraryDao()
            val before = library.favorites().map { it.id }
            expect("selftest-absent" !in before, "id de test absent des favoris")
            library.setFavorite("selftest-absent", true)
            library.setFavorite("selftest-absent", false)
            expect(
                "selftest-absent" !in library.favorites().map { it.id },
                "id de test toujours absent après bascule"
            )
            try {
                ManageStore.addUserPackage(context, "selftest-tmp")
                expect(
                    "selftest-tmp" in ManageStore.userPackages(context),
                    "paquet de test enregistré"
                )
            } finally {
                ManageStore.removeUserPackage(context, "selftest-tmp")
            }
            expect(
                "selftest-tmp" !in ManageStore.userPackages(context),
                "paquet de test supprimé"
            )
            if (failures.isEmpty()) {
                Check("search-fav-manage", "Recherche / favoris / gestion §41", Status.PASS, "recherche vide, favoris intacts, paquet §41 aller-retour")
            } else {
                Check("search-fav-manage", "Recherche / favoris / gestion §41", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("search-fav-manage", "Recherche / favoris / gestion §41", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 33 — Settings + parental lock (v1.0.2): Prefs round-trip
        // (saved values come back, restored afterwards) and the
        // parental code rules (4 digits, exact match only).
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val savedEngine = Prefs.defaultEngine
            val savedLang = Prefs.language
            val savedDns = Prefs.dnsProvider
            val savedReporting = Prefs.errorReporting
            val savedCodeRaw = Prefs.snapshotParentalStored()
            try {
                Prefs.defaultEngine = "vlc"
                expect(Prefs.defaultEngine == "vlc", "moteur vlc persisté")
                Prefs.defaultEngine = "auto"
                expect(Prefs.defaultEngine == "auto", "moteur auto persisté")
                Prefs.language = "ar"
                expect(Prefs.language == "ar", "langue ar persistée")
                Prefs.dnsProvider = "google"
                expect(Prefs.dnsProvider == "google", "DNS google persisté")
                Prefs.errorReporting = !savedReporting
                expect(Prefs.errorReporting == !savedReporting, "rapports basculés")
                // T3: salted hash — the stored value is never the
                // code itself, and two hashes of the same code
                // differ (random salt) yet both verify.
                expect(Prefs.setParentalCode("1234"), "code 1234 accepté")
                expect(Prefs.isParentalCodeSet(), "code 1234 reconnu")
                expect(Prefs.checkParentalCode("1234"), "code 1234 accepté")
                expect(!Prefs.checkParentalCode("0000"), "code 0000 refusé")
                expect(Prefs.snapshotParentalStored().contains(":"), "code stocké haché (sel:hash)")
                expect(!Prefs.setParentalCode("12"), "code 12 refusé (trop court)")
                expect(Prefs.isParentalCodeSet(), "code 1234 toujours là après refus")
                expect(Prefs.setParentalCode(""), "code effacé")
                expect(!Prefs.isParentalCodeSet(), "code vide refusé")
                expect(!Prefs.checkParentalCode("1234"), "aucun code -> refus")
                // Legacy migration: a plain 4-digit value stored
                // by an old version is hashed in place on read.
                Prefs.restoreParentalStored("5678")
                expect(Prefs.isParentalCodeSet(), "ancien code reconnu")
                expect(Prefs.checkParentalCode("5678"), "ancien code accepté après migration")
                expect(!Prefs.checkParentalCode("1234"), "ancien code : 1234 refusé")
                expect(Prefs.snapshotParentalStored().contains(":"), "ancien code migré en haché")
            } finally {
                Prefs.defaultEngine = savedEngine
                Prefs.language = savedLang
                Prefs.dnsProvider = savedDns
                Prefs.errorReporting = savedReporting
                Prefs.restoreParentalStored(savedCodeRaw)
            }
            if (failures.isEmpty()) {
                Check("settings-parental", "Réglages + code parental", Status.PASS, "aller-retour Prefs, code 4 chiffres")
            } else {
                Check("settings-parental", "Réglages + code parental", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("settings-parental", "Réglages + code parental", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 34 — In-app update (v1.0.2): version comparison is correct
        // (including 1.0.10 > 1.0.9) and the current version reads.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            expect(UpdateChecker.compareVersions("1.0.2", "1.0.1") > 0, "1.0.2 > 1.0.1")
            expect(UpdateChecker.compareVersions("1.0.10", "1.0.9") > 0, "1.0.10 > 1.0.9")
            expect(UpdateChecker.compareVersions("1.0.2", "1.0.2") == 0, "1.0.2 == 1.0.2")
            expect(UpdateChecker.compareVersions("1.0.1", "1.0.2") < 0, "1.0.1 < 1.0.2")
            val current = UpdateChecker.currentVersion(context)
            expect(current.isNotBlank(), "version actuelle lisible")
            if (failures.isEmpty()) {
                Check("update-check", "Mise à jour interne", Status.PASS, "comparaison correcte, version actuelle $current")
            } else {
                Check("update-check", "Mise à jour interne", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("update-check", "Mise à jour interne", Status.FAIL, e.message ?: "Erreur")
        }

        // --------------------------------------------------------------
        // 35 — Stability v1.0.6 (Worker E): the coordinator's new
        // behaviours, driven with fake clocks (no waiting, no
        // network): the 30 s tune budget, the freeze ladder, the
        // 429 Retry-After honour + the 458 session wait, the
        // provider lessons (60 s path / 5 min host), the
        // throughput smoothing, the RAM buffer tiers, and the
        // healthy reset. Check 25 (fault injection) still runs
        // unchanged above — this one only ADDS scenarios.
        // --------------------------------------------------------------
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            val live = PlaySource(
                id = "st35", title = "T",
                uri = "https://example.com/live.m3u8", isLive = true
            )
            fun err(
                c: StabilityCoordinator, error: PlaybackError = PlaybackError.NETWORK,
                httpStatus: Int? = null, retryAfterSec: Long? = null
            ): StabilityCoordinator.Action {
                val a = c.onSignal(
                    StabilityCoordinator.Signal.EngineError(
                        error, "x", httpStatus = httpStatus,
                        retryAfterSec = retryAfterSec
                    )
                )
                return a
            }

            // T-04: the tune budget (30 s, fake clock) — an error
            // after the deadline gives up with displayKey
            // tune_timeout instead of retrying forever.
            var now = 1_000L
            val tune = StabilityCoordinator(nowMs = { now })
            tune.start(live, EngineId.EXO)
            now = 1_000L + StabilityCoordinator.TUNE_BUDGET_MS + 1L
            val expired = err(tune)
            expect(
                expired is StabilityCoordinator.Action.GiveUp &&
                    (expired as StabilityCoordinator.Action.GiveUp)
                        .displayKey == StabilityCoordinator.DISPLAY_TUNE_TIMEOUT,
                "budget 30 s dépassé -> give-up tune_timeout"
            )

            // T-06: the freeze ladder — retry, rebuild, switch.
            val frz = StabilityCoordinator()
            frz.start(live, EngineId.EXO)
            val f1 = frz.onSignal(StabilityCoordinator.Signal.Freeze)
            expect(f1 is StabilityCoordinator.Action.RetrySameEngine, "freeze 1 -> retry")
            frz.resolveAction(f1.token)
            val f2 = frz.onSignal(StabilityCoordinator.Signal.Freeze)
            expect(
                f2 is StabilityCoordinator.Action.RebuildDecoderSurface,
                "freeze 2 -> rebuild"
            )
            frz.resolveAction(f2.token)
            val f3 = frz.onSignal(StabilityCoordinator.Signal.Freeze)
            expect(f3 is StabilityCoordinator.Action.SwitchEngine, "freeze 3 -> switch")

            // T-02: 429 + Retry-After 30 s -> retry with a 30 s
            // backoff (the server's delay is honoured).
            val r429 = StabilityCoordinator()
            r429.start(live, EngineId.EXO)
            val a429 = err(r429, httpStatus = 429, retryAfterSec = 30L)
            expect(
                a429 is StabilityCoordinator.Action.RetrySameEngine &&
                    (a429 as StabilityCoordinator.Action.RetrySameEngine)
                        .backoffMs == 30_000L,
                "429 + Retry-After 30 -> retry 30 s"
            )

            // T-03: 458 -> one retry after a 2 s session wait.
            val r458 = StabilityCoordinator()
            r458.start(live, EngineId.EXO)
            val a458 = err(r458, httpStatus = 458)
            expect(
                a458 is StabilityCoordinator.Action.RetrySameEngine &&
                    (a458 as StabilityCoordinator.Action.RetrySameEngine)
                        .backoffMs == StabilityCoordinator.SESSION_RELEASE_WAIT_MS,
                "458 -> retry après 2 s"
            )

            // T-24: provider lessons — path excluded 60 s, host
            // 5 min (fake clock).
            var lessonNow = 0L
            val lessons = ProviderLessons(clock = { lessonNow })
            val url = "https://cdn.example.com/live/ch1.m3u8"
            lessons.rememberFailedPath(url)
            expect(lessons.isExcluded(url), "chemin exclu juste après échec")
            lessonNow = 61_000L
            expect(!lessons.isExcluded(url), "chemin libéré après 60 s")
            lessons.rememberFailedHost(url)
            expect(lessons.isExcluded(url), "hôte exclu juste après échec")
            lessonNow = 61_000L + 60_000L
            expect(lessons.isExcluded(url), "hôte toujours exclu à 2 min")
            // L'hôte a été mémorisé à 61 000 -> expiré à 361 000.
            lessonNow = 362_000L
            expect(!lessons.isExcluded(url), "hôte libéré après 5 min")

            // T-25: throughput smoothing 0.5/0.5 — 1 000 000 bps
            // then 500 000 bps smooths to exactly 750 000 bps.
            val tracker = ThroughputTracker()
            tracker.sample(0L, nowMs = 0L)
            tracker.sample(125_000L, nowMs = 1_000L)
            expect(tracker.smoothedBps == 1_000_000.0, "débit lissé 1 000 000 bps")
            tracker.sample(312_500L, nowMs = 3_000L)
            // 187 500 bytes in 2 s = 750 000 bps instant, smoothed
            // 0.5*750k + 0.5*1M = 875 000 bps.
            expect(tracker.smoothedBps == 875_000.0, "débit lissé 875 000 bps")

            // T-21: RAM tiers — 2 GB -> 48 MiB / 10 s / 30 s,
            // 8 GB live -> 256 MiB with readahead == cache == 8 s.
            val low = PlayerBudget.mpvBudget(2L * 1024 * 1024 * 1024, false, 8)
            expect(
                low.demuxerMaxBytes == 48L * 1024 * 1024 &&
                    low.readaheadSecs == 10 && low.cacheSecs == 30,
                "palier <3 Go: 48 Mio / 10 s / 30 s"
            )
            val highLive = PlayerBudget.mpvBudget(
                8L * 1024 * 1024 * 1024, true, 8
            )
            expect(
                highLive.demuxerMaxBytes == 256L * 1024 * 1024 &&
                    highLive.readaheadSecs == 8 && highLive.cacheSecs == 8,
                "live >=6 Go: 256 Mio, readahead == cache == 8 s"
            )
            expect(
                PlayerBudget.exoTargetBufferBytes(256) == 64L * 1024 * 1024,
                "tampon Exo = heap/4 (64 Mio pour 256 Mo)"
            )
            expect(PlayerBudget.exoTargetBufferBytes(0) == 0L, "heap inconnu -> 0")

            // T-30: 60 s of healthy playback resets the retry
            // budget — three errors, a healthy minute, then an
            // error retries again instead of switching. (The
            // healthy clock starts at 1 000: markHealthy treats
            // 0 as "never marked".)
            var healthyNow = 1_000L
            val healthy = StabilityCoordinator(nowMs = { healthyNow })
            healthy.start(live, EngineId.EXO)
            repeat(3) {
                val a = err(healthy)
                expect(a is StabilityCoordinator.Action.RetrySameEngine, "retry budget $it")
                healthy.resolveAction(a.token)
            }
            healthy.markHealthy(healthyNow)
            healthyNow = 62_000L
            healthy.markHealthy(healthyNow)
            val afterHealthy = err(healthy)
            expect(
                afterHealthy is StabilityCoordinator.Action.RetrySameEngine,
                "après 60 s saines -> retry de nouveau"
            )

            // v1.0.6 fix (harness catch): the tune budget ends at
            // the first frame — reportSuccess() clears it, so an
            // error an hour later retries instead of giving up
            // with "tune_timeout".
            var lateNow = 1_000L
            val late = StabilityCoordinator(nowMs = { lateNow })
            late.start(live, EngineId.EXO)
            late.reportSuccess()
            lateNow = 3_600_000L
            val lateErr = err(late)
            expect(
                lateErr is StabilityCoordinator.Action.RetrySameEngine,
                "après succès, erreur à 1 h -> retry (pas tune_timeout)"
            )

            if (failures.isEmpty()) {
                Check("stability-v106", "Stabilité v1.0.6 (T-02/03/04/06/21/24/25/30)", Status.PASS, "budget, ladder, 429/458, leçons, débit, paliers, reset sain")
            } else {
                Check("stability-v106", "Stabilité v1.0.6 (T-02/03/04/06/21/24/25/30)", Status.FAIL, failures.joinToString("; "))
            }
        } catch (e: Exception) {
            Check("stability-v106", "Stabilité v1.0.6 (T-02/03/04/06/21/24/25/30)", Status.FAIL, e.message ?: "Erreur")
        }

        Result(checks)
    }

    /**
     * Single-engine contract (plan §6, strict): with
     * [StabilityCoordinator.setSingleEngineMode] on, the coordinator
     * must NEVER return a SwitchEngine for [engine] — retries on the
     * same engine, then GiveUp; a freeze goes straight to GiveUp.
     * Returns null when the contract holds, else the first violation.
     */
    private fun singleModeNoSwitch(engine: EngineId): String? {
        val src = PlaySource(
            id = "single-${engine.name}", title = "T",
            uri = "https://example.com/live.m3u8", isLive = true
        )
        val c = StabilityCoordinator()
        c.setSingleEngineMode(true)
        c.start(src, engine)
        repeat(3) { i ->
            val a = c.onSignal(
                StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")
            )
            if (a !is StabilityCoordinator.Action.RetrySameEngine) {
                return "retry ${i + 1} = ${a.describe()} (attendu retry)"
            }
            c.resolveAction(a.token)
        }
        val afterRetries = c.onSignal(
            StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")
        )
        if (afterRetries !is StabilityCoordinator.Action.GiveUp) {
            return "après retries: ${afterRetries.describe()} (attendu give-up)"
        }
        val c2 = StabilityCoordinator()
        c2.setSingleEngineMode(true)
        c2.start(src, engine)
        val freeze = c2.onSignal(StabilityCoordinator.Signal.Freeze)
        if (freeze !is StabilityCoordinator.Action.GiveUp) {
            return "freeze = ${freeze.describe()} (attendu give-up)"
        }
        return null
    }
}
