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

/**
 * Add list — prototype .login-view: 3 methods only (M3U link / M3U8 link /
 * local M3U file) as 2-line cards (icon + bold name + muted description),
 * form card on the right (38% / 62%), only «Ajouter la liste», then
 * «▶ Démo» + note. Loading = full overlay with spinner + counters.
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
    private lateinit var loginOverlay: View
    private lateinit var overlayText: TextView
    private lateinit var overlayCounts: TextView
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

        nameField = findViewById(R.id.editName)
        urlField = findViewById(R.id.editUrl)
        urlRow = findViewById(R.id.urlRow)
        fileRow = findViewById(R.id.fileRow)
        errorText = findViewById(R.id.errorText)
        loginOverlay = findViewById(R.id.loginOverlay)
        overlayText = findViewById(R.id.overlayText)
        overlayCounts = findViewById(R.id.overlayCounts)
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
        // Prototype «▶ Démo»: seeds the exact prototype demo dataset
        // (2 profiles, 12 packages, 88 channels, 8 films, 8 series)
        // and opens Live TV — no list needed.
        findViewById<View>(R.id.btnDemo).setOnClickListener {
            if (importing) return@setOnClickListener
            importing = true
            showLoadingOverlay(getString(R.string.ui_demo_loading))
            lifecycleScope.launch(Dispatchers.IO) {
                val counts = DemoData.seed(this@AddListActivity)
                withContext(Dispatchers.Main) {
                    importing = false
                    hideLoadingOverlay()
                    Toast.makeText(
                        this@AddListActivity,
                        getString(R.string.ui_demo_done, counts.first, counts.second, counts.third),
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(Intent(this@AddListActivity, LiveTvActivity::class.java))
                    finish()
                }
            }
        }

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

    /** Prototype #login-overlay: full overlay, spinner + text + counters. */
    private fun showLoadingOverlay(text: String) {
        overlayText.text = text
        overlayCounts.visibility = View.GONE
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
            when (p) {
                is SourceImporter.ImportProgress.Discovering -> {
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_discovering, p.scanned)
                }
                is SourceImporter.ImportProgress.Discovered -> {
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(
                        R.string.ui_imported_counts,
                        p.counts.channels, p.counts.films, p.counts.series
                    )
                }
                is SourceImporter.ImportProgress.Loading -> {
                    overlayCounts.visibility = View.VISIBLE
                    overlayCounts.text = getString(R.string.import_loading, p.loaded, p.total)
                }
                is SourceImporter.ImportProgress.Done -> {
                    importing = false
                    lifecycleScope.launch(Dispatchers.IO) {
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
                        withContext(Dispatchers.Main) {
                            hideLoadingOverlay()
                            onDone(p)
                        }
                    }
                }
                is SourceImporter.ImportProgress.Failed -> {
                    importing = false
                    hideLoadingOverlay()
                    addButton.isEnabled = true
                    addButton.setText(R.string.ui_retry)
                    errorText.visibility = View.VISIBLE
                    errorText.text = getString(R.string.ui_error_import, p.message)
                    // Stay on this screen with the error: never open
                    // Live TV after a failed import.
                    onFailed?.invoke()
                }
            }
        }
    }

    private fun importWithProgress(name: String, url: String, m3u8: Boolean = false) {
        val edit = editSource
        importing = true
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
                        AppDatabase.get(this@AddListActivity).profileDao().delete(id)
                    }
                }
            }) { importFinished(it) }
        }
        lifecycleScope.launch {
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
                val sourceType = if (m3u8) SourceType.M3U8_URL else SourceType.M3U_URL
                val profile = ProfileRepository(db)
                    .create(name, sourceType, url)
                    .getOrElse {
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
        showLoadingOverlay(getString(R.string.ui_loading_list))
        addButton.isEnabled = false
        // Same rule as importWithProgress: a failed import must not
        // leave an empty profile behind (empty Live TV).
        var createdProfileId: String? = null
        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            handleImportProgress(p, name, edit, uri.toString(), onFailed = {
                createdProfileId?.let { id ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        AppDatabase.get(this@AddListActivity).profileDao().delete(id)
                    }
                }
            }) { importFinished(it) }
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
                createdProfileId = profile.id
                SourceImporter.importLocalM3u(
                    profile.id, this@AddListActivity, uri, db, onProgress
                )
            }
        }
    }

    private fun importFinished(p: SourceImporter.ImportProgress.Done) {
        if (p.loaded.itemsTotal == 0) {
            // Defensive: a "successful" import with zero items must
            // never open Live TV — stay here with a clear error.
            errorText.visibility = View.VISIBLE
            errorText.text = getString(
                R.string.ui_error_import,
                "Liste vide : aucune chaîne, aucun film, aucune série trouvée"
            )
            return
        }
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
