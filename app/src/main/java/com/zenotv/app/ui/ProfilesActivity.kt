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
import com.zenotv.app.Prefs
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ContentKind
import com.zenotv.app.data.PlaylistSourceEntity
import com.zenotv.app.data.ProfileRepository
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
    /** T10: the empty states only show AFTER the first successful
     *  load — never before the first read (no false "empty"). */
    private var profilesLoaded = false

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
            try {
                val db = AppDatabase.get(this@ProfilesActivity)
                sources = withContext(Dispatchers.IO) { db.libraryDao().sources() }
                // CRASH FIX (v1.0.5 — profile-creation crash, coach
                // 2026-11-30 15:14): this used to call dao.all(),
                // which materialises the WHOLE library as
                // LibraryItemEntity rows (one per channel / film /
                // series / episode) plus a sorted copy — ~150 000
                // rows on the coach's list. That exhausted the heap
                // (the same R-01 OOM that killed the v1.0.4 import)
                // with NO try/catch, so merely OPENING the Profiles
                // screen killed the app — a profile the import had
                // just created could never be shown, which looked
                // like "the profile is never created". The card only
                // needs the CHANNEL package count per profile, so it
                // is read as one COUNT(*) per profile (at most 20
                // queries, scalars only — nothing is ever
                // materialised, so this load cannot OOM).
                // Count nuance: the old code counted distinct
                // package NAMES among channel items (packages
                // holding at least one channel); the count below
                // counts all CHANNEL packages of the profile,
                // including an empty user package ("+ Nouvelle
                // liste"). Display only; the difference is at most
                // the user's empty packages.
                val packageCounts = withContext(Dispatchers.IO) {
                    val catalog = db.catalogDao()
                    sources.associate { src ->
                        src.id to catalog.countPackagesByProfileAndKind(
                            src.id, ContentKind.CHANNEL.name
                        )
                    }
                }
                adapter.submit(sources, packageCounts)
                profilesLoaded = true
                countText.text = getString(R.string.ui_profiles_count, sources.size)
                val atLimit = sources.size >= 20
                addButton.isEnabled = !atLimit
                findViewById<TextView>(R.id.limitText).visibility =
                    if (atLimit) View.VISIBLE else View.GONE
                findViewById<View>(R.id.profilesEmpty).visibility =
                    if (profilesLoaded && sources.isEmpty()) View.VISIBLE else View.GONE
                val anyEnabled = sources.any { it.enabled }
                findViewById<View>(R.id.noActiveBox).visibility =
                    if (profilesLoaded && sources.isNotEmpty() && !anyEnabled) View.VISIBLE else View.GONE
            } catch (_: Exception) {
                // A database failure must never kill the Profiles
                // screen: show the empty state with a clear message
                // instead of crashing (defence in depth — the counts
                // above are scalars, so this is a safety net only).
                profilesLoaded = true
                adapter.submit(emptyList(), emptyMap())
                countText.text = getString(R.string.ui_profiles_count, 0)
                findViewById<View>(R.id.profilesEmpty).visibility = View.VISIBLE
                findViewById<View>(R.id.noActiveBox).visibility = View.GONE
                Toast.makeText(
                    this@ProfilesActivity,
                    R.string.ui_error_incomplete,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun toggleSource(source: PlaylistSourceEntity, enabled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.get(this@ProfilesActivity)
            db.libraryDao().upsertSource(source.copy(enabled = enabled))
            if (!enabled) {
                // T-095: disabling the profile that owns the current
                // / previous channel re-points the session indicators
                // at the first channel of the first remaining enabled
                // profile (or clears them when none remains) — in the
                // same user action, never left dangling until the
                // next launch. (Delete already clears them in
                // deleteSource; Worker E T11 cleans favorites/history
                // in the delete transaction.)
                val catalog = db.catalogDao()
                suspend fun belongsToDisabled(itemId: String?): Boolean {
                    if (itemId == null) return false
                    if (catalog.channelById(itemId)?.profileId == source.id) return true
                    if (catalog.movieById(itemId)?.profileId == source.id) return true
                    if (catalog.seriesById(itemId)?.profileId == source.id) return true
                    return false
                }
                if (belongsToDisabled(UiSession.currentChannelId) ||
                    belongsToDisabled(UiSession.previousChannelId)
                ) {
                    val firstChannel = db.profileDao().enabled()
                        .firstNotNullOfOrNull { pid ->
                            catalog.channelsByProfile(pid.id).firstOrNull()?.id
                        }
                    if (belongsToDisabled(UiSession.currentChannelId)) {
                        UiSession.currentChannelId = firstChannel
                        UiSession.currentChannelTitle = null
                    }
                    if (belongsToDisabled(UiSession.previousChannelId)) {
                        UiSession.previousChannelId = firstChannel
                    }
                }
            }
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
        // T-139 — delete protection: deleting a profile needs the
        // parental PIN when parental is enabled (hash-checked via
        // Prefs.checkParentalCode — the code is never read back).
        // The existing confirm dialog follows the PIN.
        if (Prefs.parentalEnabled && Prefs.isParentalCodeSet()) {
            Dialogs.requirePin(this) { confirmDeleteAfterPin(source) }
            return
        }
        confirmDeleteAfterPin(source)
    }

    private fun confirmDeleteAfterPin(source: PlaylistSourceEntity) {
        Dialogs.confirmDelete(
            this,
            getString(R.string.ui_delete_profile_title),
            getString(R.string.ui_delete_profile_message, source.name)
        ) { deleteSource(source) }
    }

    private fun deleteSource(source: PlaylistSourceEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            // T11 (Worker E): the old path called
            // libraryDao().deleteBySource() + deleteSource() —
            // which SKIPPED ProfileRepository.delete()'s
            // watch_history cleanup (v1.0.4 fix), leaving orphan
            // history rows on every profile delete from this
            // screen. One transaction now: favorites + history +
            // profile (FK cascade for the rest).
            ProfileRepository(AppDatabase.get(this@ProfilesActivity)).delete(source.id)
            // T11: the session pointers are in-memory only, but a
            // deleted profile must not leave a stale current /
            // previous channel behind — cleared unconditionally
            // on any profile delete (CH PREV is session history;
            // losing it on a delete is safe).
            UiSession.currentChannelId = null
            UiSession.previousChannelId = null
            UiSession.currentChannelTitle = null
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
