package com.zenotv.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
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
import com.zenotv.app.data.ProfileRepository
import com.zenotv.app.data.SourceImporter
import com.zenotv.app.data.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Add list — UI_SPEC §3.2: 3 methods only (M3U link / M3U8 link /
 * local M3U file). No Stalker, no demo button. Methods on the left,
 * form card on the right. First focus: M3U.
 *
 * Also used by Profile (add / edit): EXTRA_EDIT_SOURCE_ID edits an
 * existing profile (rename, or re-import when the URL changes).
 * Back: saved lists exist -> Live TV; none -> no effect.
 */
class AddListActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_EDIT_SOURCE_ID = "edit_source_id"
        const val EXTRA_FROM_PROFILE = "from_profile"
    }

    private enum class Method { M3U, M3U8, FILE }

    private var method = Method.M3U
    private var editSource: PlaylistSourceEntity? = null
    private var pickedFileUri: Uri? = null
    private var pickedFileName: String? = null
    private var importing = false

    private lateinit var nameField: EditText
    private lateinit var urlField: EditText
    private lateinit var urlRow: View
    private lateinit var fileRow: View
    private lateinit var errorText: TextView
    private lateinit var importProgress: View
    private lateinit var importStatus: TextView
    private lateinit var addButton: Button
    private lateinit var methodsList: RecyclerView

    private val pickM3uLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = uri.lastPathSegment ?: ""
        if (!name.endsWith(".m3u", ignoreCase = true)) {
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
        SideRail.bind(this, RailSection.LIVE, collapsed = false)

        nameField = findViewById(R.id.editName)
        urlField = findViewById(R.id.editUrl)
        urlRow = findViewById(R.id.urlRow)
        fileRow = findViewById(R.id.fileRow)
        errorText = findViewById(R.id.errorText)
        importProgress = findViewById(R.id.importProgress)
        importStatus = findViewById(R.id.importStatus)
        addButton = findViewById(R.id.btnAddList)
        methodsList = findViewById(R.id.methodsList)

        methodsList.layoutManager = LinearLayoutManager(this)
        val methods = listOf(
            "${getString(R.string.ui_method_m3u)} — ${getString(R.string.ui_method_m3u_desc)}",
            "${getString(R.string.ui_method_m3u8)} — ${getString(R.string.ui_method_m3u8_desc)}",
            "${getString(R.string.ui_method_file)} — ${getString(R.string.ui_method_file_desc)}"
        )
        methodsList.adapter = TextRowAdapter(methods, methods[0]) { label ->
            method = when {
                label.startsWith(getString(R.string.ui_method_m3u8)) -> Method.M3U8
                label.startsWith(getString(R.string.ui_method_file)) -> Method.FILE
                else -> Method.M3U
            }
            (methodsList.adapter as? TextRowAdapter)?.submit(methods, label)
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
        findViewById<View>(R.id.btnCancelAdd).setOnClickListener { goBack() }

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
                    (methodsList.adapter as? TextRowAdapter)?.submit(methods, methods[method.ordinal])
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
                    // A single HLS stream is not a list: save it as one
                    // channel of its own profile (no segment parsing).
                    lifecycleScope.launch { saveSingleStream(name, url) }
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

    private fun importWithProgress(name: String, url: String) {
        val edit = editSource
        importing = true
        importProgress.visibility = View.VISIBLE
        importStatus.visibility = View.VISIBLE
        addButton.isEnabled = false
        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            runOnUiThread {
                when (p) {
                    is SourceImporter.ImportProgress.Discovering -> {
                        importStatus.text = getString(R.string.import_discovering, p.scanned)
                    }
                    is SourceImporter.ImportProgress.Discovered -> {
                        importStatus.text = getString(
                            R.string.ui_imported_counts,
                            p.counts.channels, p.counts.films, p.counts.series
                        )
                    }
                    is SourceImporter.ImportProgress.Loading -> {
                        val bar = importProgress as android.widget.ProgressBar
                        bar.isIndeterminate = false
                        bar.max = p.total.coerceAtLeast(1)
                        bar.progress = p.loaded
                        importStatus.text = getString(R.string.import_loading, p.loaded, p.total)
                    }
                    is SourceImporter.ImportProgress.Done -> {
                        importing = false
                        lifecycleScope.launch(Dispatchers.IO) {
                            if (edit != null) {
                                // Edit: the import went into the same
                                // profile — only the name / URL change.
                                // Fresh counts come from the import
                                // itself (upsertSource would otherwise
                                // restore the stale pre-import counts).
                                // (upsertSource preserves createdAt
                                // and lastImportAt.)
                                AppDatabase.get(this@AddListActivity)
                                    .libraryDao()
                                    .upsertSource(
                                        edit.copy(
                                            name = name, url = url,
                                            channelCount = p.loaded.channels,
                                            filmCount = p.loaded.films,
                                            seriesCount = p.loaded.series
                                        )
                                    )
                            }
                            withContext(Dispatchers.Main) { importFinished(p) }
                        }
                    }
                    is SourceImporter.ImportProgress.Failed -> {
                        importing = false
                        importProgress.visibility = View.GONE
                        addButton.isEnabled = true
                        addButton.setText(R.string.ui_retry)
                        errorText.visibility = View.VISIBLE
                        errorText.text = getString(R.string.ui_error_import, p.message)
                    }
                }
            }
        }
        lifecycleScope.launch {
            val db = AppDatabase.get(this@AddListActivity)
            if (edit != null) {
                // Edit = re-import into the SAME profile: no new
                // profile is created, so the 20-profile limit cannot
                // block an edit, and ids (favorites, §41 state)
                // survive the refresh (SourceImporter matches by
                // natural key).
                SourceImporter.importM3uUrl(edit.id, url, db, onProgress)
            } else {
                // New list: the profile is created first — the
                // 20-profile limit is enforced here, at creation.
                val profile = ProfileRepository(db)
                    .create(name, SourceType.M3U_URL, url)
                    .getOrElse {
                        onProgress(
                            SourceImporter.ImportProgress.Failed(
                                it.message ?: "profiles"
                            )
                        )
                        return@launch
                    }
                SourceImporter.importM3uUrl(profile.id, url, db, onProgress)
            }
        }
    }

    /** A single M3U8 stream: one profile + one channel (no parsing). */
    private suspend fun saveSingleStream(name: String, url: String) {
        val dao = AppDatabase.get(this).libraryDao()
        val edit = editSource
        withContext(Dispatchers.IO) {
            // Edit: reuse the same profile id (no 20-limit failure,
            // favorites kept) — only its items are replaced.
            val sourceId = edit?.id ?: UUID.randomUUID().toString()
            if (edit != null) dao.deleteBySource(edit.id)
            dao.upsertSource(
                PlaylistSourceEntity(
                    id = sourceId, name = name, kind = "M3U8_URL", url = url,
                    channelCount = 1
                )
            )
            dao.upsert(
                com.zenotv.app.data.LibraryItemEntity(
                    id = "src-$sourceId-0", title = name,
                    kind = com.zenotv.app.data.ContentKind.CHANNEL.name,
                    uri = url, category = name, posterUrl = null,
                    posterPath = null, durationMs = 0L, year = null,
                    synopsis = null, sourceId = sourceId, seriesId = null,
                    season = null, episode = null
                )
            )
        }
        Toast.makeText(
            this,
            getString(R.string.ui_import_done, 1, 0, 0),
            Toast.LENGTH_LONG
        ).show()
        if (edit != null) {
            Toast.makeText(this, R.string.ui_profile_updated, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        startActivity(Intent(this, LiveTvActivity::class.java))
        finish()
    }

    private fun importLocal(name: String, uri: Uri) {
        val edit = editSource
        importing = true
        importProgress.visibility = View.VISIBLE
        importStatus.visibility = View.VISIBLE
        addButton.isEnabled = false
        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            runOnUiThread {
                when (p) {
                    is SourceImporter.ImportProgress.Discovering -> {
                        importStatus.text = getString(R.string.import_discovering, p.scanned)
                    }
                    is SourceImporter.ImportProgress.Discovered -> {
                        importStatus.text = getString(
                            R.string.ui_imported_counts,
                            p.counts.channels, p.counts.films, p.counts.series
                        )
                    }
                    is SourceImporter.ImportProgress.Loading -> {
                        val bar = importProgress as android.widget.ProgressBar
                        bar.isIndeterminate = false
                        bar.max = p.total.coerceAtLeast(1)
                        bar.progress = p.loaded
                        importStatus.text = getString(R.string.import_loading, p.loaded, p.total)
                    }
                    is SourceImporter.ImportProgress.Done -> {
                        importing = false
                        lifecycleScope.launch(Dispatchers.IO) {
                            if (edit != null) {
                                // Same profile, new file: the name the
                                // user typed is kept (the old path
                                // hardcoded "Fichier local"). Fresh
                                // counts come from the import itself.
                                AppDatabase.get(this@AddListActivity)
                                    .libraryDao()
                                    .upsertSource(
                                        edit.copy(
                                            name = name, url = uri.toString(),
                                            channelCount = p.loaded.channels,
                                            filmCount = p.loaded.films,
                                            seriesCount = p.loaded.series
                                        )
                                    )
                            }
                            withContext(Dispatchers.Main) { importFinished(p) }
                        }
                    }
                    is SourceImporter.ImportProgress.Failed -> {
                        importing = false
                        importProgress.visibility = View.GONE
                        addButton.isEnabled = true
                        addButton.setText(R.string.ui_retry)
                        errorText.visibility = View.VISIBLE
                        errorText.text = getString(R.string.ui_error_import, p.message)
                    }
                }
            }
        }
        lifecycleScope.launch {
            val db = AppDatabase.get(this@AddListActivity)
            if (edit != null) {
                SourceImporter.importLocalM3u(
                    edit.id, this@AddListActivity, uri, db, onProgress
                )
            } else {
                // New list: create the profile first with the name
                // the user typed (no more "Fichier local").
                val profile = ProfileRepository(db)
                    .create(name, SourceType.M3U_FILE, uri.toString())
                    .getOrElse {
                        onProgress(
                            SourceImporter.ImportProgress.Failed(
                                it.message ?: "profiles"
                            )
                        )
                        return@launch
                    }
                SourceImporter.importLocalM3u(
                    profile.id, this@AddListActivity, uri, db, onProgress
                )
            }
        }
    }

    private fun importFinished(p: SourceImporter.ImportProgress.Done) {
        Toast.makeText(
            this,
            getString(
                R.string.ui_import_done,
                p.loaded.channels, p.loaded.films, p.loaded.series
            ),
            Toast.LENGTH_LONG
        ).show()
        if (editSource != null) {
            Toast.makeText(this, R.string.ui_profile_updated, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        startActivity(Intent(this, LiveTvActivity::class.java))
        finish()
    }
}
