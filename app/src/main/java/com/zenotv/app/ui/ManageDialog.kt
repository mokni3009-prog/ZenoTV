package com.zenotv.app.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenotv.app.R
import com.zenotv.app.data.LibraryItemEntity

/**
 * Management sheet (§41) — long-press 500ms on a package / channel in
 * Live TV or a VOD package in Movies/Séries. Side panel, EXACTLY 50%
 * of the screen width. No other edit buttons exist anywhere.
 *
 * - Package: 6 options (hide / reorder / lock / show hidden /
 *   add package / delete package).
 * - Channel: 4 options (move / hide / reorder / show hidden).
 * - VOD package: 4 options (reorder / hide / show hidden / lock).
 * Multi-select with "Tout sélectionner"; OK applies everything.
 * Back / Annuler closes without saving. First focus: first option.
 */
class ManageDialog(
    context: Context,
    private val mode: Mode,
    private val onApplied: () -> Unit
) : Dialog(context) {

    sealed class Mode {
        data class Package(
            val name: String,
            val packages: List<String>,
            val channelCount: Int = 0
        ) : Mode()

        data class Channel(
            val channel: LibraryItemEntity,
            val packageName: String,
            val channelsInPackage: List<LibraryItemEntity>,
            val packages: List<String>
        ) : Mode()

        data class VodPackage(
            val name: String,
            val packages: List<String>,
            val titleCount: Int = 0
        ) : Mode()
    }

    private lateinit var optionsBox: LinearLayout
    private lateinit var bodyBox: LinearLayout
    private lateinit var btnUp: Button
    private lateinit var btnDown: Button
    private lateinit var btnOk: Button
    private lateinit var btnCancel: Button
    private lateinit var btnClose: Button
    private var pendingApply: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_manage)
        optionsBox = findViewById(R.id.manageOptions)
        bodyBox = findViewById(R.id.manageBody)
        btnUp = findViewById(R.id.btnManageUp)
        btnDown = findViewById(R.id.btnManageDown)
        btnOk = findViewById(R.id.btnManageOk)
        btnCancel = findViewById(R.id.btnManageCancel)
        btnClose = findViewById(R.id.btnManageClose)
        btnCancel.setOnClickListener { dismiss() }
        btnClose.setOnClickListener { dismiss() }
        btnOk.setOnClickListener {
            pendingApply?.invoke()
            dismiss()
            onApplied()
        }
        // Prototype .mgmt-panel: the title is the item name, the cyan
        // subtitle is its counts; the footer shows «Fermer» while the
        // option list is shown (Cancel/OK appear only inside a
        // sub-panel, after an option is picked).
        showOptionsFooter()
        val title = findViewById<TextView>(R.id.manageTitle)
        val subtitle = findViewById<TextView>(R.id.manageSubtitle)
        when (val m = mode) {
            is Mode.Package -> {
                title.text = m.name
                subtitle.text = context.getString(
                    R.string.ui_manage_package_subtitle, m.channelCount
                )
                addOption(context.getString(R.string.ui_manage_hide_packages)) { showHidePackages(m.packages) }
                addOption(context.getString(R.string.ui_manage_reorder_packages)) { showReorderPackages(m.packages, m.name) }
                addOption(context.getString(R.string.ui_manage_lock_package)) { showLockPackage(m.name) }
                addOption(context.getString(R.string.ui_manage_show_hidden_packages)) { showHiddenPackages() }
                addOption(context.getString(R.string.ui_manage_new_list)) { showAddPackage() }
                addOption(context.getString(R.string.ui_manage_delete_package)) { showDeletePackage(m.name) }
            }
            is Mode.Channel -> {
                title.text = m.channel.title
                subtitle.text = context.getString(
                    R.string.ui_manage_channel_subtitle, m.packageName
                )
                addOption(context.getString(R.string.ui_manage_move)) { showMoveChannel(m) }
                addOption(context.getString(R.string.ui_manage_hide_channel)) { showHideChannels(m) }
                addOption(context.getString(R.string.ui_manage_reorder_channels)) { showReorderChannels(m) }
                addOption(context.getString(R.string.ui_manage_show_hidden_channels)) { showHiddenChannels(m) }
            }
            is Mode.VodPackage -> {
                title.text = m.name
                subtitle.text = context.getString(
                    R.string.ui_manage_vod_subtitle, m.titleCount
                )
                addOption(context.getString(R.string.ui_manage_reorder_packages)) { showReorderPackages(m.packages, m.name) }
                addOption(context.getString(R.string.ui_manage_hide_packages)) { showHidePackages(m.packages) }
                addOption(context.getString(R.string.ui_manage_show_hidden_packages)) { showHiddenPackages() }
                addOption(context.getString(R.string.ui_manage_lock_package)) { showLockPackage(m.name) }
            }
        }
        // First focus: first option.
        optionsBox.post { (optionsBox.getChildAt(0) as? View)?.requestFocus() }
    }

    /** Footer while the option list is shown: only «Fermer». */
    private fun showOptionsFooter() {
        btnClose.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        btnOk.visibility = View.GONE
        btnUp.visibility = View.GONE
        btnDown.visibility = View.GONE
    }

    /** Footer inside a sub-panel: Cancel / OK (+ Up / Down for reorder). */
    private fun showPanelFooter() {
        btnClose.visibility = View.GONE
        btnCancel.visibility = View.VISIBLE
        btnOk.visibility = View.VISIBLE
    }

    override fun show() {
        super.show()
        // Exactly 50% of the screen width, right side.
        val display = context.resources.displayMetrics
        window?.let { w ->
            val params = w.attributes
            params.width = display.widthPixels / 2
            params.height = WindowManager.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.END
            w.attributes = params
        }
    }

    private fun addOption(label: String, onClick: () -> Unit) {
        val btn = Button(context).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiTheme.dp(context, 48)
            ).apply { topMargin = UiTheme.dp(context, 4); bottomMargin = UiTheme.dp(context, 4) }
            setBackgroundResource(R.drawable.bg_mgmt_opt)
            setTextColor(UiTheme.textInt)
            isFocusable = true
            setOnClickListener { onClick() }
        }
        optionsBox.addView(btn)
    }

    private fun clearBody() {
        bodyBox.removeAllViews()
        btnUp.visibility = View.GONE
        btnDown.visibility = View.GONE
        pendingApply = null
        showPanelFooter()
    }

    /**
     * Multi-select list. Items carry a stable id (what is stored) and
     * a label (what the user sees); the returned set holds IDS, never
     * labels — two channels in one package may share a title, and
     * matching by title applied hide/move to the wrong one (v1.0.4).
     * For packages the id IS the name.
     */
    private fun checkList(
        items: List<CheckItem>,
        initiallyChecked: Set<String>,
        onChange: (MutableSet<String>) -> Unit
    ): MutableSet<String> {
        val checked = initiallyChecked.toMutableSet()
        val selectAll = CheckBox(context).apply {
            text = context.getString(R.string.ui_manage_select_all)
            setTextColor(UiTheme.textInt)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiTheme.dp(context, 48)
            )
        }
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // Guard against the feedback loop (v1.0.1 bug): assigning
        // selectAll.isChecked fires its listener, which would
        // clear/add EVERYTHING. Unchecking one item when all were
        // checked flipped selectAll true -> false -> the listener
        // wiped the whole selection, so OK applied an empty set
        // and hide/show did nothing.
        var syncingSelectAll = false
        val adapter = CheckRowAdapter(items, checked) { id, isChecked ->
            if (isChecked) checked += id else checked -= id
            syncingSelectAll = true
            selectAll.isChecked = checked.size == items.size
            syncingSelectAll = false
        }
        list.adapter = adapter
        selectAll.setOnCheckedChangeListener { _, isChecked ->
            if (syncingSelectAll) return@setOnCheckedChangeListener
            if (isChecked) checked.addAll(items.map { it.id }) else checked.clear()
            adapter.notifyDataSetChanged()
        }
        syncingSelectAll = true
        selectAll.isChecked = checked.size == items.size
        syncingSelectAll = false
        bodyBox.addView(selectAll)
        bodyBox.addView(list)
        onChange(checked)
        return checked
    }

    // --- panels -------------------------------------------------------
    private fun showHidePackages(packages: List<String>) {
        clearBody()
        val hidden = ManageStore.hiddenPackages(context)
        val checked = checkList(packages.map { CheckItem(it, it) }, hidden) {}
        pendingApply = {
            for (p in packages) ManageStore.setPackageHidden(context, p, p in checked)
        }
    }

    private fun showHideChannels(m: Mode.Channel) {
        clearBody()
        val hidden = ManageStore.hiddenChannels(context)
        val checkedNames = checkList(
            m.channelsInPackage.map { CheckItem(it.id, it.title) },
            m.channelsInPackage.filter { it.id in hidden }.map { it.id }.toSet()
        ) {}
        pendingApply = {
            for (ch in m.channelsInPackage) {
                ManageStore.setChannelHidden(context, ch.id, ch.id in checkedNames)
            }
        }
    }

    /** Moves the whole grabbed block one step, keeping the relative
     *  order of its items (§41 group reorder). */
    private fun moveBlock(working: MutableList<String>, grabbed: Set<String>, dir: Int) {
        if (grabbed.isEmpty()) return
        val block = working.filter { it in grabbed }
        val first = working.indexOfFirst { it in grabbed }
        val last = working.indexOfLast { it in grabbed }
        if (dir < 0 && first <= 0) return
        if (dir > 0 && last >= working.size - 1) return
        working.removeAll(block)
        val at = (first + dir).coerceIn(0, working.size)
        working.addAll(at, block)
    }

    private fun showReorderPackages(packages: List<String>, initiallyGrabbed: String? = null) {
        clearBody()
        val working = packages.toMutableList()
        // §41: the long-pressed item is auto-selected on open.
        val grabbed = mutableSetOf<String>()
        initiallyGrabbed?.let { if (it in working) grabbed += it }
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // Tap toggles membership in the grabbed block; Up/Down move
        // the whole block as one, keeping relative order.
        val adapter = TextRowAdapter(working, null, onClick = { name, _ ->
            if (name in grabbed) grabbed -= name else grabbed += name
            (list.adapter as? TextRowAdapter)?.submit(working, null, grabbed.toSet())
        }, selectedSet = grabbed.toSet())
        list.adapter = adapter
        bodyBox.addView(list)
        btnUp.visibility = View.VISIBLE
        btnDown.visibility = View.VISIBLE
        btnUp.setOnClickListener {
            moveBlock(working, grabbed, -1)
            adapter.submit(working, null, grabbed.toSet())
        }
        btnDown.setOnClickListener {
            moveBlock(working, grabbed, +1)
            adapter.submit(working, null, grabbed.toSet())
        }
        pendingApply = { ManageStore.setPackageOrder(context, working) }
    }

    private fun showReorderChannels(m: Mode.Channel) {
        clearBody()
        val order = ManageStore.channelOrder(context, m.packageName)
        val working = if (order.isEmpty()) m.channelsInPackage.map { it.id }.toMutableList()
        else order.filter { id -> m.channelsInPackage.any { it.id == id } }.toMutableList()
        val byId = m.channelsInPackage.associateBy { it.id }
        // §41: the long-pressed channel is auto-selected on open.
        val grabbed = mutableSetOf<String>()
        if (m.channel.id in working) grabbed += m.channel.id
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun names() = working.mapNotNull { byId[it]?.title }
        fun grabbedTitles() = grabbed.mapNotNull { byId[it]?.title }.toSet()
        // The tap resolves by POSITION into `working` (ids), never by
        // title — two channels may share a title in one package, and
        // the old title lookup grabbed the first match (v1.0.4).
        val adapter = TextRowAdapter(names(), null, onClick = { _, position ->
            val id = working.getOrNull(position) ?: return@TextRowAdapter
            if (id in grabbed) grabbed -= id else grabbed += id
            (list.adapter as? TextRowAdapter)?.submit(names(), null, grabbedTitles())
        }, selectedSet = grabbedTitles())
        list.adapter = adapter
        bodyBox.addView(list)
        btnUp.visibility = View.VISIBLE
        btnDown.visibility = View.VISIBLE
        btnUp.setOnClickListener {
            moveBlock(working, grabbed, -1)
            adapter.submit(names(), null, grabbedTitles())
        }
        btnDown.setOnClickListener {
            moveBlock(working, grabbed, +1)
            adapter.submit(names(), null, grabbedTitles())
        }
        pendingApply = { ManageStore.setChannelOrder(context, m.packageName, working) }
    }

    private fun showLockPackage(packageName: String) {
        clearBody()
        val locked = packageName in ManageStore.lockedPackages(context)
        val text = TextView(context).apply {
            setTextColor(UiTheme.textInt)
            textSize = 15f
            text = if (locked) context.getString(R.string.ui_manage_locked)
            else context.getString(R.string.ui_manage_lock)
        }
        bodyBox.addView(text)
        // Persistent explanation when no parental code is set: the
        // toast in pendingApply alone disappears, so the user never
        // learns why locking does nothing (v1.0.1 bug).
        if (UiPrefs.parentalCode.isEmpty()) {
            bodyBox.addView(TextView(context).apply {
                setTextColor(UiTheme.mutedInt)
                textSize = 14f
                // Explicit receiver: the enclosing panel already has
                // a local `val text` (the title view), which would
                // shadow this TextView's `text` property.
                this.text = context.getString(R.string.ui_manage_no_code)
                setPadding(0, UiTheme.dp(context, 8), 0, 0)
            })
        }
        var wantLocked = locked
        val toggle = Button(context).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(UiTheme.textInt)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiTheme.dp(context, 48)
            ).apply { topMargin = UiTheme.dp(context, 12) }
        }
        // The toggle flips the pending state; OK applies it.
        toggle.text = context.getString(
            if (locked) R.string.ui_manage_unlock else R.string.ui_manage_lock
        )
        toggle.setOnClickListener {
            wantLocked = !wantLocked
            toggle.text = context.getString(
                if (wantLocked) R.string.ui_manage_lock else R.string.ui_manage_unlock
            )
        }
        bodyBox.addView(toggle)
        pendingApply = {
            if (wantLocked && UiPrefs.parentalCode.isEmpty()) {
                Toast.makeText(context, R.string.ui_manage_no_code, Toast.LENGTH_LONG).show()
            } else {
                ManageStore.setPackageLocked(context, packageName, wantLocked)
            }
        }
    }

    private fun showHiddenPackages() {
        clearBody()
        val hidden = ManageStore.hiddenPackages(context).toList()
        if (hidden.isEmpty()) {
            bodyBox.addView(TextView(context).apply {
                setTextColor(UiTheme.mutedInt)
                text = context.getString(R.string.ui_no_package_found)
            })
            return
        }
        val checked = checkList(hidden.map { CheckItem(it, it) }, hidden.toSet()) {}
        pendingApply = {
            for (p in hidden) {
                if (p !in checked) ManageStore.setPackageHidden(context, p, false)
            }
        }
    }

    private fun showHiddenChannels(m: Mode.Channel) {
        clearBody()
        val hiddenIds = ManageStore.hiddenChannels(context)
        val hidden = m.channelsInPackage.filter { it.id in hiddenIds }
        if (hidden.isEmpty()) {
            bodyBox.addView(TextView(context).apply {
                setTextColor(UiTheme.mutedInt)
                text = context.getString(R.string.ui_no_channel_in_category)
            })
            return
        }
        val checked = checkList(
            hidden.map { CheckItem(it.id, it.title) },
            hidden.map { it.id }.toSet()
        ) {}
        pendingApply = {
            for (ch in hidden) {
                if (ch.id !in checked) ManageStore.setChannelHidden(context, ch.id, false)
            }
        }
    }

    private fun showAddPackage() {
        clearBody()
        val field = EditText(context).apply {
            hint = context.getString(R.string.ui_manage_new_package_name)
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(UiTheme.textInt)
            setHintTextColor(UiTheme.muted2Int)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiTheme.dp(context, 48)
            )
            setPadding(UiTheme.dp(context, 12), 0, UiTheme.dp(context, 12), 0)
        }
        bodyBox.addView(field)
        pendingApply = {
            val name = field.text.toString().trim()
            if (name.isNotEmpty()) ManageStore.addUserPackage(context, name)
        }
    }

    private fun showDeletePackage(packageName: String) {
        clearBody()
        val userPackages = ManageStore.userPackages(context)
        if (packageName !in userPackages) {
            bodyBox.addView(TextView(context).apply {
                setTextColor(UiTheme.mutedInt)
                text = context.getString(R.string.ui_manage_delete_user_only)
            })
            pendingApply = null
            return
        }
        bodyBox.addView(TextView(context).apply {
            setTextColor(UiTheme.textInt)
            text = packageName
            textSize = 16f
        })
        pendingApply = { ManageStore.removeUserPackage(context, packageName) }
    }

    private fun showMoveChannel(m: Mode.Channel) {
        clearBody()
        // §41 group move: multi-select the channels (the long-pressed
        // one is pre-checked), pick ONE target package, OK moves the
        // whole selection to the END of the target, in their order
        // (ManageStore.moveChannel leaves them out of the target's
        // stored order, so they land after the ordered rows).
        val checkedNames = checkList(
            m.channelsInPackage.map { CheckItem(it.id, it.title) },
            setOf(m.channel.id)
        ) {}
        bodyBox.addView(TextView(context).apply {
            setTextColor(UiTheme.mutedInt)
            textSize = 14f
            text = context.getString(R.string.ui_manage_move_target)
            setPadding(0, UiTheme.dp(context, 16), 0, UiTheme.dp(context, 4))
        })
        var target: String? = null
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val adapter = TextRowAdapter(m.packages, null) { name, _ ->
            target = name
            (list.adapter as? TextRowAdapter)?.submit(m.packages, name)
        }
        list.adapter = adapter
        bodyBox.addView(list)
        pendingApply = {
            val t = target
            if (t != null) {
                for (ch in m.channelsInPackage) {
                    if (ch.id in checkedNames) ManageStore.moveChannel(context, ch.id, t)
                }
            }
        }
    }
}
