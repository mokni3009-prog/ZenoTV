package com.zenotv.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.data.ProfileEntity
import com.zenotv.app.data.ProfileRepository
import com.zenotv.app.data.SourceImporter
import com.zenotv.app.data.SourceType
import com.zenotv.app.report.ErrorReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Add list — prototype .login-view: 3 methods only (M3U link / M3U8 link /
 * local M3U file) as 2-line cards (icon + bold name + muted description),
 * form card on the right (38% / 62%), only «Ajouter la liste».
 * Loading = full loading page (v1.0.2, coach-approved mockup):
 * official logo + gold → cyan bar + «Chargement de votre liste…» /
 * «Veuillez patienter…» + counters; it stays until the import is
 * fully verified (loaded == discovered) and then Live TV opens
 * automatically — never on partial content.
 * No Stalker, no rail on this screen. First focus: M3U.
 *
 * Also used by Profile (add / edit): EXTRA_EDIT_SOURCE_ID edits an
 * existing profile (rename, or re-import when the URL changes).
 * Back: saved lists exist -> Live TV; none -> no effect.
 */
class AddListActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_EDIT_SOURCE_ID = "edit_source_id"
        const val EXTRA_FROM_PROFILE = "from_profile"
        /**
         * Defensive cap (v1.0.3): no error text shown on this screen
         * may exceed 300 chars. A raw SQLite message once carried
         * the whole DELETE statement with ~150 000 "?" placeholders
         * and filled the screen with red "?" marks — even if a long
         * message ever reaches this screen again, it cannot flood it.
         */
        const val MAX_ERROR_CHARS = 300

        /**
         * Stall watchdog (v1.0.6): while an import is running, a
         * progress emission must arrive at least this often. The
         * v1.0.5 import froze at «Chargement… 41800 / 150429»
         * with no crash and no Failed — the user sat on the
         * loading page for ever. 45 s is far above any legitimate
         * gap (a 1000-entry batch takes seconds; the importer
         * heartbeats at least every 1000 scanned lines), and far
         * below «for ever». The watchdog starts on the FIRST
         * progress emission on purpose: the download before it
         * emits nothing and is bounded by OkHttp's own timeouts,
         * so a slow download must never trip it.
         */
        const val IMPORT_STALL_MS = 45_000L
        private const val WATCHDOG_CHECK_MS = 10_000L
    }

    private enum class Method { M3U, M3U8, FILE }

    private var method = Method.M3U
    private var editSource: PlaylistSourceEntity? = null
    private var pickedFileUri: Uri? = null
    private var pickedFileName: String? = null
    private var importing = false

    /**
     * Stall watchdog state (v1.0.6 — see IMPORT_STALL_MS).
     * [importJob] is the running import coroutine (cancelled
     * when the watchdog fires); [lastImportProgressMs] is the
     * last proof of life from the importer; [lastImportLoaded] /
     * [lastImportTotal] are the last counts shown, so the stall
     * message can say exactly where it stopped.
     */
    private var importJob: Job? = null
    private val importWatchdogHandler = Handler(Looper.getMainLooper())
    private var watchdogStarted = false
    private var watchdogFired = false
    private var lastImportProgressMs = 0L
    private var lastImportLoaded = 0
    private var lastImportTotal = 0
    private val importWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!importing) return
            if (SystemClock.elapsedRealtime() - lastImportProgressMs > IMPORT_STALL_MS) {
                onImportStalled()
                return
            }
            importWatchdogHandler.postDelayed(this, WATCHDOG_CHECK_MS)
        }
    }

    private fun startImportWatchdog() {
        watchdogFired = false
        watchdogStarted = true
        lastImportProgressMs = SystemClock.elapsedRealtime()
        importWatchdogHandler.removeCallbacks(importWatchdogRunnable)
        importWatchdogHandler.postDelayed(importWatchdogRunnable, WATCHDOG_CHECK_MS)
    }

    private fun stopImportWatchdog() {
        watchdogStarted = false
        importWatchdogHandler.removeCallbacks(importWatchdogRunnable)
    }

    /**
     * The import proved nothing for IMPORT_STALL_MS: stop
     * standing on the loading page. Cancel the import (its
     * transaction rolls back; the orphan profile is deleted by
     * the importer's Failed path / the startup sweep), show a
     * clear French message with the last counts, and offer a
     * retry from this same screen. Runs on the main thread, so
     * it fires even while the import thread itself is stuck.
     */
    private fun onImportStalled() {
        if (!importing) return
        watchdogFired = true
        importing = false
        importJob?.cancel()
        importJob = null
        stopImportWatchdog()
        ErrorReporter.setPhase("add-list")
        hideLoadingOverlay()
        addButton.isEnabled = true
        addButton.setText(R.string.ui_retry)
        errorText.visibility = View.VISIBLE
        errorText.text = getString(
            R.string.ui_error_import,
            if (lastImportTotal > 0) {
                getString(R.string.import_stalled, lastImportLoaded, lastImportTotal)
            } else {
                getString(R.string.import_stalled_unknown)
            }
        )
    }

    private lateinit var nameField: EditText
    private lateinit var urlField: EditText
    private lateinit var urlRow: View
    private lateinit var fileRow: View
    private lateinit var errorText: TextView
    private lateinit var loginOverlay: View
    private lateinit var overlayText: TextView
    private lateinit var overlayCounts: TextView
    private lateinit var overlayProgress: ProgressBar
    private lateinit var addButton: Button
    private lateinit var methodsList: RecyclerView

    private val pickM3uLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = uri.lastPathSegment ?: ""
        // v1.0.3: accept .m3u / .m3u8 / .txt lists and extensionless
        // names (a SAF document id has no extension at all) — the
        // CONTENT decides whether it is a playlist; a non-playlist
        // file still fails with the clear error in importReader.
        val lower = name.lowercase()
        val ok = lower.endsWith(".m3u") || lower.endsWith(".m3u8") ||
            lower.endsWith(".txt") || !lower.contains('.')
        if (!ok) {
            errorText.visibility = View.VISIBLE
            errorText.setText(R.string.ui_error_choose_file)
            return@registerForActivityResult
        }
        pickedFileUri = uri
        pickedFileName = name
        findViewById<TextView>(R.id.chosenFileText).apply {
            text = name
            visibility = View.VISIBLE
        }
        errorText.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_list)

        nameField = findViewById(R.id.editName)
        urlField = findViewById(R.id.editUrl)
        urlRow = findViewById(R.id.urlRow)
        fileRow = findViewById(R.id.fileRow)
        errorText = findViewById(R.id.errorText)
        loginOverlay = findViewById(R.id.loginOverlay)
        overlayText = findViewById(R.id.overlayText)
        overlayCounts = findViewById(R.id.overlayCounts)
        overlayProgress = findViewById(R.id.overlayProgress)
        addButton = findViewById(R.id.btnAddList)
        methodsList = findViewById(R.id.methodsList)

        methodsList.layoutManager = LinearLayoutManager(this)
        val methods = listOf(
            MethodItem("🔗", getString(R.string.ui_method_m3u), getString(R.string.ui_method_m3u_desc)),
            MethodItem("📡", getString(R.string.ui_method_m3u8), getString(R.string.ui_method_m3u8_desc)),
            MethodItem("📁", getString(R.string.ui_method_file), getString(R.string.ui_method_file_desc))
        )
        methodsList.adapter = MethodAdapter(methods, method.ordinal) { index ->
            method = Method.values()[index]
            showForm()
        }

        findViewById<View>(R.id.btnPaste).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            if (!text.isNullOrBlank()) urlField.setText(text) else deadButtonToast()
        }
        findViewById<View>(R.id.btnChooseFile).setOnClickListener {
            pickM3uLauncher.launch("*/*")
        }
        addButton.setOnClickListener { submit() }

        urlField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                errorText.visibility = View.GONE
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        val editId = intent.getStringExtra(EXTRA_EDIT_SOURCE_ID)
        if (editId != null) {
            lifecycleScope.launch {
                editSource = withContext(Dispatchers.IO) {
                    AppDatabase.get(this@AddListActivity).libraryDao().sources()
                        .firstOrNull { it.id == editId }
                }
                editSource?.let { src ->
                    nameField.setText(src.name)
                    urlField.setText(src.url)
                    method = when (src.kind) {
                        "M3U8_URL" -> Method.M3U8
                        "M3U_FILE" -> Method.FILE
                        else -> Method.M3U
                    }
                    (methodsList.adapter as? MethodAdapter)?.select(method.ordinal)
                    findViewById<TextView>(R.id.formTitle).setText(R.string.ui_edit_profile)
                    addButton.setText(R.string.ui_save)
                    showForm()
                }
            }
        }
        showForm()

        onBackPressedDispatcher.addCallback(this) { goBack() }
    }

    override fun firstFocusableView(): View = methodsList

    override fun onDestroy() {
        // v1.0.6: never leak the watchdog callbacks past this screen.
        stopImportWatchdog()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        methodsList.post {
            methodsList.layoutManager?.findViewByPosition(0)?.requestFocus()
        }
    }

    private fun showForm() {
        val title = findViewById<TextView>(R.id.formTitle)
        when (method) {
            Method.M3U -> {
                title.setText(R.string.ui_method_m3u)
                findViewById<TextView>(R.id.urlLabel).setText(R.string.ui_url_m3u)
                urlRow.visibility = View.VISIBLE
                fileRow.visibility = View.GONE
                addButton.setText(R.string.ui_add_list_btn)
            }
            Method.M3U8 -> {
                title.setText(R.string.ui_method_m3u8)
                findViewById<TextView>(R.id.urlLabel).setText(R.string.ui_url_m3u8)
                urlRow.visibility = View.VISIBLE
                fileRow.visibility = View.GONE
                addButton.setText(R.string.ui_load_btn)
            }
            Method.FILE -> {
                title.setText(R.string.ui_method_file)
                urlRow.visibility = View.GONE
                fileRow.visibility = View.VISIBLE
                addButton.setText(R.string.ui_open_list)
            }
        }
    }

    private fun goBack() {
        lifecycleScope.launch {
            if (ContentStore.hasAnySource(this@AddListActivity)) {
                startActivity(Intent(this@AddListActivity, LiveTvActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                })
                finish()
            }
            // No saved list: Back has no effect here (exit only from Live TV).
        }
    }

    private fun submit() {
        if (importing) return
        val name = nameField.text.toString().ifBlank {
            getString(R.string.ui_list_name_default)
        }
        when (method) {
            Method.M3U, Method.M3U8 -> {
                val url = urlField.text.toString().trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    errorText.visibility = View.VISIBLE
                    errorText.setText(R.string.ui_error_invalid_url)
                    return
                }
                val edit = editSource
                if (edit != null && edit.url == url) {
                    // Rename only — no re-import.
                    lifecycleScope.launch(Dispatchers.IO) {
                        AppDatabase.get(this@AddListActivity).libraryDao()
                            .upsertSource(edit.copy(name = name))
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@AddListActivity,
                                R.string.ui_profile_updated, Toast.LENGTH_SHORT
                            ).show()
                            finish()
                        }
                    }
                    return
                }
                if (method == Method.M3U8) {
                    // M3U8 is SNIFFED by content, never assumed to be
                    // a single stream: a channel list is imported as
                    // a list, and only a true single HLS stream
                    // becomes one channel (SourceImporter decides
                    // from the fetched content). The old path saved
                    // the list name as one phantom channel here.
                    importWithProgress(name, url, m3u8 = true)
                } else {
                    importWithProgress(name, url)
                }
            }
            Method.FILE -> {
                val uri = pickedFileUri
                if (uri == null) {
                    errorText.visibility = View.VISIBLE
                    errorText.setText(R.string.ui_error_choose_file)
                    return
                }
                importLocal(name, uri)
            }
        }
    }

    /** v1.0.2 loading page — the thin gold → cyan bar of the approved
     *  mockup. Indeterminate while the total is unknown (fetching /
     *  discovering), determinate once the discovered total is known. */
    private fun showLoadingOverlay(text: String) {
        overlayText.text = text
        overlayCounts.visibility = View.GONE
        overlayProgress.isIndeterminate = true
        overlayProgress.progress = 0
        loginOverlay.visibility = View.VISIBLE
    }

    private fun hideLoadingOverlay() {
        loginOverlay.visibility = View.GONE
    }

    /** Shared import progress -> overlay. On Done, an edit keeps the same
     *  profile (fresh counts from the import itself, so upsertSource does
     *  not restore stale pre-import counts). */
    private fun handleImportProgress(
        p: SourceImporter.ImportProgress,
        name: String,
        edit: PlaylistSourceEntity?,
        editUrl: String?,
        onFailed: (() -> Unit)? = null,
        onDone: (SourceImporter.ImportProgress.Done) -> Unit
    ) {
        runOnUiThread {
            // v1.0.6 — proof of life for the stall watchdog: ANY
            // emission (even with unchanged counts — the
            // importer's heartbeat) resets the timer. The
            // watchdog starts here, on the first emission, so a
            // slow download (no emissions, OkHttp timeouts) can
            // never trip it.
            lastImportProgressMs = SystemClock.elapsedRealtime()
            if (p is SourceImporter.ImportProgress.Loading) {
                lastImportLoaded = p.loaded
                lastImportTotal = p.total
            }
            if (p is SourceImporter.ImportProgress.Discovered) {
                lastImportTotal = p.counts.itemsTotal
            }
            if (p is SourceImporter.ImportProgress.Discovering) {
                lastImportLoaded = p.scanned
            }
            if (importing && !watchdogStarted) startImportWatchdog()
            when (p) {
                // T-010: download phase — bytes copied to the temp
                // file (determinate when the length is known).
                is SourceImporter.ImportProgress.Downloading -> {
                    overlayCounts.visibility = View.VISIBLE
                    if (p.total != null) {
                        overlayProgress.isIndeterminate = false
                        overlayProgress.max = (p.total / 1024).coerceAtLeast(1).toInt()
                        overlayProgress.progress = (p.bytes / 1024).toInt()
                        overlayCounts.text = getString(
                            R.string.import_downloading,
                            formatBytes(p.bytes), formatBytes(p.total)
                        )
                    } else {
                        overlayProgress.isIndeterminate = true
                        overlayCounts.text = getString(
                            R.string.import_downloading,
                            formatBytes(p.bytes), "?"
                        )
                    }
                }
                is SourceImporter.ImportProgress.Discovering -> {
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_discovering, p.scanned)
                }
                is SourceImporter.ImportProgress.Discovered -> {
                    // Phase 1 done: the discovered total is known —
                    // the bar becomes determinate (0 → total).
                    overlayProgress.isIndeterminate = false
                    overlayProgress.max = p.counts.itemsTotal.coerceAtLeast(1)
                    overlayProgress.progress = 0
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(
                        R.string.ui_imported_counts,
                        p.counts.channels, p.counts.films, p.counts.series
                    )
                }
                is SourceImporter.ImportProgress.Loading -> {
                    overlayProgress.isIndeterminate = false
                    overlayProgress.max = p.total.coerceAtLeast(1)
                    overlayProgress.progress = p.loaded
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_loading, p.loaded, p.total)
                }
                is SourceImporter.ImportProgress.Saving -> {
                    // Write phase (v1.0.3): the bar moves again with
                    // its own label instead of standing at 100%.
                    overlayProgress.isIndeterminate = false
                    overlayProgress.max = p.total.coerceAtLeast(1)
                    overlayProgress.progress = p.done
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_saving, p.done, p.total)
                }
                is SourceImporter.ImportProgress.Verifying -> {
                    overlayProgress.isIndeterminate = true
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_verifying)
                }
                is SourceImporter.ImportProgress.Done -> {
                    // v1.0.2 verification gate (coach's order): the app
                    // leaves the loading page ONLY when the load is
                    // fully verified — loaded counts == discovered
                    // counts (the importer verifies this inside one
                    // Room transaction and rolls back on mismatch, so
                    // Done normally always carries exactMatch=true).
                    // A non-exact Done is treated as a failure: the
                    // page hides, a clear error shows, and Live TV
                    // never opens on partial content.
                    if (!p.exactMatch) {
                        importing = false
                        importJob = null
                        stopImportWatchdog()
                        ErrorReporter.setPhase("add-list")
                        hideLoadingOverlay()
                        addButton.isEnabled = true
                        addButton.setText(R.string.ui_retry)
                        errorText.visibility = View.VISIBLE
                        errorText.text = getString(
                            R.string.ui_error_import,
                            getString(R.string.ui_error_incomplete)
                        )
                        onFailed?.invoke()
                        return@runOnUiThread
                    }
                    overlayProgress.isIndeterminate = false
                    overlayProgress.progress = overlayProgress.max
                    importing = false
                    importJob = null
                    stopImportWatchdog()
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            if (edit != null && editUrl != null) {
                                AppDatabase.get(this@AddListActivity)
                                    .libraryDao()
                                    .upsertSource(
                                        edit.copy(
                                            name = name, url = editUrl,
                                            channelCount = p.loaded.channels,
                                            filmCount = p.loaded.films,
                                            seriesCount = p.loaded.series
                                        )
                                    )
                            }
                        } catch (_: Exception) {
                            // Bookkeeping only: a failure here must
                            // NEVER strand the user on the loading
                            // page — navigation in finally runs anyway.
                        } finally {
                            withContext(Dispatchers.Main) {
                                hideLoadingOverlay()
                                onDone(p)
                            }
                        }
                    }
                }
                is SourceImporter.ImportProgress.Failed -> {
                    importing = false
                    importJob = null
                    stopImportWatchdog()
                    ErrorReporter.setPhase("add-list")
                    hideLoadingOverlay()
                    addButton.isEnabled = true
                    addButton.setText(R.string.ui_retry)
                    // v1.0.6: when the watchdog already fired, its
                    // message (with the exact stall point) stays —
                    // the late Failed from the cancelled import
                    // must not overwrite it with a generic text.
                    // The orphan-profile cleanup below still runs.
                    if (!watchdogFired) {
                        errorText.visibility = View.VISIBLE
                        // Defensive cap: even a long message can never
                        // flood this screen (see MAX_ERROR_CHARS).
                        errorText.text = getString(
                            R.string.ui_error_import,
                            p.message.take(MAX_ERROR_CHARS)
                        )
                    }
                    // Stay on this screen with the error: never open
                    // Live TV after a failed import.
                    onFailed?.invoke()
                }
            }
        }
    }

    private fun importWithProgress(name: String, url: String, m3u8: Boolean = false) {
        // T9 (documented decision): URL lists are NOT probed
        // before the profile is created (R-00B stays). A probe
        // would prove nothing — the provider answers 884
        // intermittently (one 200 with a real list, then 884 +
        // empty body most of the time) — and a probe doubles the
        // requests on a server that protects itself from repeats
        // (v1.0.4 rule: exactly one request per import). The real
        // verification for URLs is the discovery itself (full
        // parse before any write — T5) + orphan deletion on
        // failure. Local files ARE checked first (importLocal).
        val edit = editSource
        importing = true
        // Phase breadcrumb (v1.0.5): a report from here on is an
        // import report. Reset to "add-list" in handleImportProgress
        // (Done-non-exact / Failed); a successful import navigates
        // to Live TV, whose resume sets "live-tv".
        ErrorReporter.setPhase("importing")
        showLoadingOverlay(getString(R.string.ui_loading_list))
        addButton.isEnabled = false
        // Profile created for THIS submit only: if the import fails
        // it is deleted again, so no empty profile is left behind
        // that would open an empty Live TV.
        var createdProfileId: String? = null
        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            handleImportProgress(p, name, edit, url, onFailed = {
                createdProfileId?.let { id ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            AppDatabase.get(this@AddListActivity).profileDao().delete(id)
                        } catch (_: Exception) {
                            // Best-effort cleanup: a failed delete must
                            // never crash the add screen — the startup
                            // orphan sweep removes the profile instead.
                        }
                    }
                }
            }) { importFinished(it) }
        }
        importJob = lifecycleScope.launch {
            val db = AppDatabase.get(this@AddListActivity)
            if (edit != null) {
                // Edit = re-import into the SAME profile: no new
                // profile is created, so the 20-profile limit cannot
                // block an edit, and ids (favorites, §41 state)
                // survive the refresh (SourceImporter matches by
                // natural key).
                if (m3u8) SourceImporter.importM3u8Url(edit.id, url, db, onProgress)
                else SourceImporter.importM3uUrl(edit.id, url, db, onProgress)
            } else {
                // New list: the profile is created first — the
                // 20-profile limit is enforced here, at creation.
                // Defence in depth (v1.0.5): create() already converts
                // failures to Result, but a throw here must still land
                // on the Failed path — never escape the launch uncaught
                // and kill the app while the user creates a profile.
                val sourceType = if (m3u8) SourceType.M3U8_URL else SourceType.M3U_URL
                val createResult = try {
                    ProfileRepository(db).create(name, sourceType, url)
                } catch (_: Throwable) {
                    Result.failure<ProfileEntity>(
                        IllegalStateException(ProfileRepository.CREATE_FAILED_MESSAGE)
                    )
                }
                val profile = createResult.getOrElse {
                    onProgress(
                        SourceImporter.ImportProgress.Failed(
                            it.message ?: "profiles"
                        )
                    )
                    return@launch
                }
                createdProfileId = profile.id
                if (m3u8) SourceImporter.importM3u8Url(profile.id, url, db, onProgress)
                else SourceImporter.importM3uUrl(profile.id, url, db, onProgress)
            }
        }
    }

    private fun importLocal(name: String, uri: Uri) {
        val edit = editSource
        importing = true
        ErrorReporter.setPhase("importing")
        showLoadingOverlay(getString(R.string.ui_loading_list))
        addButton.isEnabled = false
        // Same rule as importWithProgress: a failed import must not
        // leave an empty profile behind (empty Live TV).
        var createdProfileId: String? = null
        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            handleImportProgress(p, name, edit, uri.toString(), onFailed = {
                createdProfileId?.let { id ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            AppDatabase.get(this@AddListActivity).profileDao().delete(id)
                        } catch (_: Exception) {
                            // Best-effort cleanup: a failed delete must
                            // never crash the add screen — the startup
                            // orphan sweep removes the profile instead.
                        }
                    }
                }
            }) { importFinished(it) }
        }
        importJob = lifecycleScope.launch {
            val db = AppDatabase.get(this@AddListActivity)
            if (edit != null) {
                SourceImporter.importLocalM3u(
                    edit.id, this@AddListActivity, uri, db, onProgress
                )
            } else {
                // New list: create the profile first with the name
                // the user typed (no more "Fichier local").
                // T9: verify the local file is readable BEFORE
                // creating the profile row — a dead file must not
                // leave an empty profile behind. (URL lists keep
                // R-00B instead — see importWithProgress: a probe
                // before creation is unreliable, the provider
                // answers 884 intermittently, and would double
                // the requests on a server that bans repeats.)
                val readable = withContext(Dispatchers.IO) {
                    try {
                        if (uri.scheme == "file") {
                            java.io.FileInputStream(
                                java.io.File(uri.path ?: "")
                            ).close()
                        } else {
                            contentResolver.openInputStream(uri)?.close()
                                ?: throw java.io.IOException("open failed")
                        }
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!readable) {
                    importing = false
                    importJob = null
                    stopImportWatchdog()
                    hideLoadingOverlay()
                    addButton.isEnabled = true
                    errorText.visibility = View.VISIBLE
                    errorText.text = getString(
                        R.string.ui_error_import,
                        "Impossible de lire le fichier"
                    )
                    return@launch
                }
                // Defence in depth (v1.0.5): see importWithProgress —
                // a throw here lands on the Failed path, never escapes.
                val createResult = try {
                    ProfileRepository(db)
                        .create(name, SourceType.M3U_FILE, uri.toString())
                } catch (_: Throwable) {
                    Result.failure<ProfileEntity>(
                        IllegalStateException(ProfileRepository.CREATE_FAILED_MESSAGE)
                    )
                }
                val profile = createResult.getOrElse {
                    onProgress(
                        SourceImporter.ImportProgress.Failed(
                            it.message ?: "profiles"
                        )
                    )
                    return@launch
                }
                createdProfileId = profile.id
                SourceImporter.importLocalM3u(
                    profile.id, this@AddListActivity, uri, db, onProgress
                )
            }
        }
    }

    /** T-010: human-readable byte count for the download progress. */
    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes o"
        bytes < 1024L * 1024L -> "${bytes / 1024} Ko"
        else -> "%.1f Mo".format(bytes.toDouble() / (1024.0 * 1024.0))
    }

    private fun importFinished(p: SourceImporter.ImportProgress.Done) {
        // Reached only after the verification gate in
        // handleImportProgress (exactMatch: loaded == discovered,
        // read back from Room inside one transaction). A zero-item
        // Done must still never open Live TV — stay with a clear error.
        if (!p.exactMatch || p.loaded.itemsTotal == 0) {
            errorText.visibility = View.VISIBLE
            errorText.text = getString(
                R.string.ui_error_import,
                if (!p.exactMatch) getString(R.string.ui_error_incomplete)
                else getString(R.string.ui_error_empty_list)
            )
            return
        }
        // Verified complete: direct automatic passage to Live TV —
        // no button, no extra wait, no manual step. The loading page
        // hides on its own the moment verification completes.
        // T-033: a 304 (list unchanged) gets its own toast.
        if (p.notModified) {
            Toast.makeText(this, R.string.import_not_modified, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(
                this,
                getString(
                    R.string.ui_import_done,
                    p.loaded.channels, p.loaded.films, p.loaded.series
                ),
                Toast.LENGTH_LONG
            ).show()
        }
        // T4: when the prune was skipped (truncated provider
        // answer / malformed section), the old rows were kept on
        // purpose — say so plainly with a second short toast.
        if (p.pruneSkipped) {
            Toast.makeText(
                this,
                R.string.import_prune_skipped,
                Toast.LENGTH_LONG
            ).show()
        }
        if (editSource != null) {
            Toast.makeText(this, R.string.ui_profile_updated, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        // Navigation is unconditional (v1.0.3): even if starting
        // Live TV throws, this screen still finishes — the user is
        // never left standing on the loading page.
        try {
            startActivity(Intent(this, LiveTvActivity::class.java))
        } finally {
            finish()
        }
    }
}
