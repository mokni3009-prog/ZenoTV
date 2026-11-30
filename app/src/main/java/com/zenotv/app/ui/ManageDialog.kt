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
                addOption(context.getString(R.string.ui_manage_reorder_packages)) { showReorderPackages(m.packages) }
                addOption(context.getString(R.string.ui_manage_lock_package)) { showLockPackage(m.name) }
                addOption(context.getString(R.string.ui_manage_show_hidden_packages)) { showHiddenPackages() }
                addOption(context.getString(R.string.ui_manage_new_list)) { showAddPackage() }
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
                addOption(context.getString(R.string.ui_manage_new_list)) { showAddPackage() }
            }
            is Mode.VodPackage -> {
                title.text = m.name
                subtitle.text = context.getString(
                    R.string.ui_manage_vod_subtitle, m.titleCount
                )
                addOption(context.getString(R.string.ui_manage_reorder_packages)) { showReorderPackages(m.packages) }
                addOption(context.getString(R.string.ui_manage_hide_packages)) { showHidePackages(m.packages) }
                addOption(context.getString(R.string.ui_manage_show_hidden_packages)) { showHiddenPackages() }
                addOption(context.getString(R.string.ui_manage_lock_package)) { showLockPackage(m.name) }
                addOption(context.getString(R.string.ui_manage_new_list)) { showAddPackage() }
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

    private fun checkList(
        items: List<String>,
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
        val adapter = CheckRowAdapter(items, checked) { name, isChecked ->
            if (isChecked) checked += name else checked -= name
            selectAll.isChecked = checked.size == items.size
        }
        list.adapter = adapter
        selectAll.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) checked.addAll(items) else checked.clear()
            adapter.notifyDataSetChanged()
        }
        bodyBox.addView(selectAll)
        bodyBox.addView(list)
        onChange(checked)
        return checked
    }

    // --- panels -------------------------------------------------------
    private fun showHidePackages(packages: List<String>) {
        clearBody()
        val hidden = ManageStore.hiddenPackages(context)
        val checked = checkList(packages, hidden) {}
        pendingApply = {
            for (p in packages) ManageStore.setPackageHidden(context, p, p in checked)
        }
    }

    private fun showHideChannels(m: Mode.Channel) {
        clearBody()
        val hidden = ManageStore.hiddenChannels(context)
        val names = m.channelsInPackage.map { it.title }
        val checkedNames = checkList(
            names,
            m.channelsInPackage.filter { it.id in hidden }.map { it.title }.toSet()
        ) {}
        pendingApply = {
            for (ch in m.channelsInPackage) {
                ManageStore.setChannelHidden(context, ch.id, ch.title in checkedNames)
            }
        }
    }

    private fun showReorderPackages(packages: List<String>) {
        clearBody()
        val working = packages.toMutableList()
        var grabbed: String? = null
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val adapter = TextRowAdapter(working, null) { name ->
            grabbed = name
            (list.adapter as? TextRowAdapter)?.submit(working, name)
        }
        list.adapter = adapter
        bodyBox.addView(list)
        btnUp.visibility = View.VISIBLE
        btnDown.visibility = View.VISIBLE
        btnUp.setOnClickListener {
            val g = grabbed ?: return@setOnClickListener
            val i = working.indexOf(g)
            if (i > 0) {
                working.removeAt(i)
                working.add(i - 1, g)
                adapter.submit(working, g)
            }
        }
        btnDown.setOnClickListener {
            val g = grabbed ?: return@setOnClickListener
            val i = working.indexOf(g)
            if (i >= 0 && i < working.size - 1) {
                working.removeAt(i)
                working.add(i + 1, g)
                adapter.submit(working, g)
            }
        }
        pendingApply = { ManageStore.setPackageOrder(context, working) }
    }

    private fun showReorderChannels(m: Mode.Channel) {
        clearBody()
        val order = ManageStore.channelOrder(context, m.packageName)
        val working = if (order.isEmpty()) m.channelsInPackage.map { it.id }.toMutableList()
        else order.filter { id -> m.channelsInPackage.any { it.id == id } }.toMutableList()
        val byId = m.channelsInPackage.associateBy { it.id }
        var grabbed: String? = null
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun names() = working.mapNotNull { byId[it]?.title }
        val adapter = TextRowAdapter(names(), null) { name ->
            grabbed = byId.entries.firstOrNull { it.value.title == name }?.key
            (list.adapter as? TextRowAdapter)?.submit(names(), name)
        }
        list.adapter = adapter
        bodyBox.addView(list)
        btnUp.visibility = View.VISIBLE
        btnDown.visibility = View.VISIBLE
        btnUp.setOnClickListener {
            val g = grabbed ?: return@setOnClickListener
            val i = working.indexOf(g)
            if (i > 0) {
                working.removeAt(i)
                working.add(i - 1, g)
                adapter.submit(names(), byId[g]?.title)
            }
        }
        btnDown.setOnClickListener {
            val g = grabbed ?: return@setOnClickListener
            val i = working.indexOf(g)
            if (i >= 0 && i < working.size - 1) {
                working.removeAt(i)
                working.add(i + 1, g)
                adapter.submit(names(), byId[g]?.title)
            }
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
        val checked = checkList(hidden, hidden.toSet()) {}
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
        val names = hidden.map { it.title }
        val checked = checkList(names, names.toSet()) {}
        pendingApply = {
            for (ch in hidden) {
                if (ch.title !in checked) ManageStore.setChannelHidden(context, ch.id, false)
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
        var target: String? = null
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val adapter = TextRowAdapter(m.packages, null) { name ->
            target = name
            (list.adapter as? TextRowAdapter)?.submit(m.packages, name)
        }
        list.adapter = adapter
        bodyBox.addView(list)
        pendingApply = {
            target?.let { ManageStore.moveChannel(context, m.channel.id, it) }
        }
    }
}
