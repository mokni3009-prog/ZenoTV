package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.PlaylistSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Profile — UI_SPEC §3.11: up to 20 profiles, one card per profile
 * (name + type + content counts + ACTIF/INACTIF badge + enable switch
 * + Modifier + Supprimer with confirmation). Disabling never deletes
 * (card stays, dimmed, re-enableable); disabled profiles contribute
 * no content. R (Rouge) deletes the selected profile (with confirm).
 * First focus: first profile card (or "Ajouter un profil" if none).
 * The 20/20 limit message shows only when the limit is reached.
 */
class ProfilesActivity : FullScreenActivity() {

    private lateinit var profilesList: RecyclerView
    private lateinit var addButton: Button
    private lateinit var countText: TextView

    private var sources: List<PlaylistSourceEntity> = emptyList()
    private var selectedSourceId: String? = null

    private val adapter = ProfileAdapter(
        emptyList(), emptyMap(),
        onToggle = { source, enabled -> toggleSource(source, enabled) },
        onEdit = { source -> editSource(source) },
        onDelete = { source -> confirmDelete(source) },
        onLongPress = { source -> openProfileMenu(source) }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profiles)
        SideRail.bind(this, RailSection.PROFILES, collapsed = false)

        profilesList = findViewById(R.id.profilesList)
        addButton = findViewById(R.id.btnAddProfile)
        addButton.text = "＋ " + getString(R.string.ui_add_profile)
        countText = findViewById(R.id.profilesCount)

        profilesList.layoutManager = LinearLayoutManager(this)
        profilesList.adapter = adapter

        addButton.setOnClickListener {
            if (sources.size >= 20) {
                findViewById<TextView>(R.id.limitText).visibility = View.VISIBLE
                return@setOnClickListener
            }
            startActivity(Intent(this, AddListActivity::class.java).apply {
                putExtra(AddListActivity.EXTRA_FROM_PROFILE, true)
            })
        }
        installDoubleBackExit()
        load()
    }

    override fun firstFocusableView(): View = profilesList

    override fun onResume() {
        super.onResume()
        load()
        profilesList.post {
            profilesList.layoutManager?.findViewByPosition(0)?.requestFocus()
                ?: addButton.requestFocus()
        }
    }

    private fun load() {
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@ProfilesActivity).libraryDao()
            sources = withContext(Dispatchers.IO) { dao.sources() }
            val items = withContext(Dispatchers.IO) { dao.all() }
            // The prototype card counts CHANNEL packages only (p1 = 7,
            // not 17 distinct categories across all kinds).
            val packageCounts = items
                .filter { it.kind == ContentKind.CHANNEL.name }
                .groupBy { it.sourceId ?: "" }
                .mapValues { (_, list) -> list.mapNotNull { it.category }.distinct().size }
            adapter.submit(sources, packageCounts)
            countText.text = getString(R.string.ui_profiles_count, sources.size)
            val atLimit = sources.size >= 20
            addButton.isEnabled = !atLimit
            findViewById<TextView>(R.id.limitText).visibility =
                if (atLimit) View.VISIBLE else View.GONE
            findViewById<View>(R.id.profilesEmpty).visibility =
                if (sources.isEmpty()) View.VISIBLE else View.GONE
            val anyEnabled = sources.any { it.enabled }
            findViewById<View>(R.id.noActiveBox).visibility =
                if (sources.isNotEmpty() && !anyEnabled) View.VISIBLE else View.GONE
        }
    }

    private fun toggleSource(source: PlaylistSourceEntity, enabled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            AppDatabase.get(this@ProfilesActivity).libraryDao()
                .upsertSource(source.copy(enabled = enabled))
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@ProfilesActivity,
                    if (enabled) R.string.ui_profile_on else R.string.ui_profile_off,
                    Toast.LENGTH_SHORT
                ).show()
                load()
            }
        }
    }

    private fun editSource(source: PlaylistSourceEntity) {
        startActivity(Intent(this, AddListActivity::class.java).apply {
            putExtra(AddListActivity.EXTRA_EDIT_SOURCE_ID, source.id)
            putExtra(AddListActivity.EXTRA_FROM_PROFILE, true)
        })
    }

    private fun confirmDelete(source: PlaylistSourceEntity) {
        Dialogs.confirmDelete(
            this,
            getString(R.string.ui_delete_profile_title),
            getString(R.string.ui_delete_profile_message, source.name)
        ) { deleteSource(source) }
    }

    private fun deleteSource(source: PlaylistSourceEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = AppDatabase.get(this@ProfilesActivity).libraryDao()
            dao.deleteBySource(source.id)
            dao.deleteSource(source.id)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@ProfilesActivity,
                    R.string.ui_profile_deleted, Toast.LENGTH_SHORT
                ).show()
                load()
            }
        }
    }

    private fun openProfileMenu(source: PlaylistSourceEntity) {
        selectedSourceId = source.id
        Dialogs.showContextMenu(
            this, source.name,
            listOf(
                getString(R.string.ui_ctx_edit) to { editSource(source) },
                getString(R.string.ui_ctx_toggle) to {
                    toggleSource(source, !source.enabled)
                },
                getString(R.string.ui_ctx_delete) to { confirmDelete(source) }
            )
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_R) {
            // R deletes ONLY the profile the user actually selected
            // (long-press menu). With no selection it does nothing —
            // it must never fall back to the first profile (v1.0.4:
            // an accidental R press used to delete the first list).
            val target = selectedSourceId?.let { id ->
                sources.firstOrNull { it.id == id }
            } ?: return super.dispatchKeyEvent(event)
            confirmDelete(target)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
