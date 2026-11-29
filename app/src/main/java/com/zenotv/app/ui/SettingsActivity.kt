package com.zenotv.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.zenotv.app.Prefs
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.DeviceStorage
import com.zenotv.app.data.ManagementRepository
import com.zenotv.app.report.ErrorReporter
import com.zenotv.app.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Setting — UI_SPEC §3.12 (in order): engine (4 choices) / language /
 * DNS / current list / parental code / provider packages / overscan /
 * remote guide / self-test / reset lists / check updates / storage &
 * backup / error reports (ON by default) / report a problem.
 * First focus: the active engine button. G opens the remote guide.
 * Back returns to the previous screen.
 *
 * Engine (4 choices): Par défaut = ExoPlayer -> VLC -> mpv chain;
 * ExoPlayer / VLC / mpv alone (a chosen engine never switches —
 * failure shows «Lecture impossible»). The choice lives in Prefs
 * (UiPrefs.engineMode is an alias over it), which the
 * PlayerController reads.
 */
class SettingsActivity : FullScreenActivity() {

    private val allFilesSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshStorageSection()
    }

    private lateinit var engineButtons: Map<String, Button>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        SideRail.bind(this, RailSection.SETTINGS, collapsed = false)

        engineButtons = mapOf(
            UiPrefs.ENGINE_DEFAULT to findViewById(R.id.btnEngineDefault),
            UiPrefs.ENGINE_EXO to findViewById(R.id.btnEngineExo),
            UiPrefs.ENGINE_VLC to findViewById(R.id.btnEngineVlc),
            UiPrefs.ENGINE_MPV to findViewById(R.id.btnEngineMpv)
        )
        refreshEngineButtons()
        engineButtons[UiPrefs.ENGINE_DEFAULT]?.setOnClickListener { setEngine(UiPrefs.ENGINE_DEFAULT) }
        engineButtons[UiPrefs.ENGINE_EXO]?.setOnClickListener { setEngine(UiPrefs.ENGINE_EXO) }
        engineButtons[UiPrefs.ENGINE_VLC]?.setOnClickListener { setEngine(UiPrefs.ENGINE_VLC) }
        engineButtons[UiPrefs.ENGINE_MPV]?.setOnClickListener { setEngine(UiPrefs.ENGINE_MPV) }

        // Language (FR default, AR RTL / EN LTR).
        val langButtons = mapOf(
            UiPrefs.LANG_FR to findViewById<Button>(R.id.btnLangFr),
            UiPrefs.LANG_AR to findViewById<Button>(R.id.btnLangAr),
            UiPrefs.LANG_EN to findViewById<Button>(R.id.btnLangEn)
        )
        refreshLangButtons(langButtons)
        for ((code, btn) in langButtons) {
            btn.setOnClickListener {
                if (UiPrefs.language != code) {
                    UiPrefs.language = code
                    recreate()
                }
            }
        }

        // DNS: Cloudflare (default) / Google — never the network DNS.
        val dnsButtons = mapOf(
            "cloudflare" to findViewById<Button>(R.id.btnDnsCloudflare),
            "google" to findViewById<Button>(R.id.btnDnsGoogle)
        )
        refreshDnsButtons(dnsButtons)
        for ((provider, btn) in dnsButtons) {
            btn.setOnClickListener {
                Prefs.dnsProvider = provider
                refreshDnsButtons(dnsButtons)
            }
        }

        // Current list + change list.
        refreshCurrentList()
        findViewById<View>(R.id.btnChangeList).setOnClickListener {
            startActivity(Intent(this, AddListActivity::class.java))
        }

        // Parental code (kept when disabled, same code on re-enable).
        val parentalSwitch = findViewById<Switch>(R.id.switchParental)
        parentalSwitch.isChecked = UiPrefs.parentalEnabled
        refreshParentalButton()
        findViewById<View>(R.id.btnParentalCode).setOnClickListener {
            Dialogs.showPinDialog(this) { code ->
                UiPrefs.parentalCode = code
                Toast.makeText(this, R.string.ui_pin_set, Toast.LENGTH_SHORT).show()
                refreshParentalButton()
            }
        }
        parentalSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && UiPrefs.parentalCode.isEmpty()) {
                parentalSwitch.isChecked = false
                Toast.makeText(this, R.string.ui_manage_no_code, Toast.LENGTH_LONG).show()
            } else {
                UiPrefs.parentalEnabled = checked
            }
        }

        // Provider packages (default ON).
        val providerSwitch = findViewById<Switch>(R.id.switchProviderPackages)
        providerSwitch.isChecked = UiPrefs.newPackagesVisible
        providerSwitch.setOnCheckedChangeListener { _, checked ->
            UiPrefs.newPackagesVisible = checked
        }

        // Overscan (0 / 2.5 / 5 %).
        val overscanButtons = mapOf(
            0f to findViewById<Button>(R.id.btnOverscan0),
            2.5f to findViewById<Button>(R.id.btnOverscan25),
            5f to findViewById<Button>(R.id.btnOverscan5)
        )
        refreshOverscanButtons(overscanButtons)
        for ((pct, btn) in overscanButtons) {
            btn.setOnClickListener {
                UiPrefs.overscanPct = pct
                refreshOverscanButtons(overscanButtons)
                applyOverscan()
            }
        }

        findViewById<View>(R.id.btnRemoteGuide).setOnClickListener {
            Dialogs.showRemoteGuide(this)
        }
        findViewById<View>(R.id.btnSelfTest).setOnClickListener {
            startActivity(Intent(this, SelfTestActivity::class.java))
        }
        findViewById<View>(R.id.btnResetLists).setOnClickListener {
            Dialogs.confirmDelete(
                this,
                getString(R.string.ui_settings_reset_lists),
                getString(R.string.ui_settings_reset_confirm)
            ) {
                ManageStore.resetAll(this)
                // The Room management columns (§41) are the second
                // store — reset them too, so no store survives.
                lifecycleScope.launch(Dispatchers.IO) {
                    ManagementRepository(
                        AppDatabase.get(this@SettingsActivity)
                    ).resetLists()
                }
                Toast.makeText(this, R.string.ui_settings_reset_done, Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<TextView>(R.id.versionText).text =
            getString(R.string.ui_settings_version, UpdateChecker.currentVersion(this))
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { btn ->
            btn.isEnabled = false
            lifecycleScope.launch {
                try {
                    val current = UpdateChecker.currentVersion(this@SettingsActivity)
                    val info = UpdateChecker.check(current)
                    if (info == null) {
                        Toast.makeText(
                            this@SettingsActivity, R.string.update_none,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@launch
                    }
                    showUpdateAvailableDialog(info)
                } finally {
                    btn.isEnabled = true
                }
            }
        }

        refreshStorageSection()
        findViewById<Button>(R.id.btnBackupNow).setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val file = DeviceStorage.backupDatabase(this@SettingsActivity)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@SettingsActivity,
                        if (file != null) {
                            getString(R.string.storage_backup_done, file.name)
                        } else {
                            getString(R.string.storage_backup_failed)
                        },
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        findViewById<Button>(R.id.btnAllFilesAccess).setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                ).apply { data = Uri.parse("package:$packageName") }
                allFilesSettingsLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(
                    this, R.string.storage_all_files_granted, Toast.LENGTH_SHORT
                ).show()
            }
        }

        // Error reports (ON by default).
        val errorSwitch = findViewById<Switch>(R.id.switchErrorReporting)
        errorSwitch.isChecked = Prefs.errorReporting
        errorSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.errorReporting = checked
        }

        // Report a problem.
        findViewById<Button>(R.id.btnSendReport).setOnClickListener {
            val text = findViewById<EditText>(R.id.editReport).text.toString().trim()
            if (text.isEmpty()) {
                deadButtonToast()
                return@setOnClickListener
            }
            ErrorReporter.report(this, "user-report", text)
            Toast.makeText(this, R.string.ui_settings_report_sent, Toast.LENGTH_SHORT).show()
            findViewById<EditText>(R.id.editReport).setText("")
        }
    }

    override fun firstFocusableView(): View =
        engineButtons[UiPrefs.engineMode] ?: findViewById(R.id.btnEngineDefault)

    override fun onResume() {
        super.onResume()
        refreshCurrentList()
        refreshStorageSection()
        firstFocusableView().post { firstFocusableView().requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_G) {
            Dialogs.showRemoteGuide(this)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun setEngine(mode: String) {
        // UiPrefs.engineMode IS Prefs.engineMode now (single §35
        // store) — the controller reads it from the next playback.
        UiPrefs.engineMode = mode
        refreshEngineButtons()
    }

    private fun paintSegmented(buttons: Map<String, Button>, activeKey: String) {
        for ((key, btn) in buttons) {
            if (key == activeKey) {
                UiTheme.applyActiveBackground(btn, this)
                btn.setTextColor(UiTheme.darkTextInt)
            } else {
                btn.background = getDrawable(R.drawable.bg_chip)
                btn.setTextColor(UiTheme.textInt)
            }
        }
    }

    private fun refreshEngineButtons() = paintSegmented(engineButtons, UiPrefs.engineMode)

    private fun refreshLangButtons(buttons: Map<String, Button>) =
        paintSegmented(buttons, UiPrefs.language)

    private fun refreshDnsButtons(buttons: Map<String, Button>) =
        paintSegmented(buttons, Prefs.dnsProvider)

    private fun refreshOverscanButtons(buttons: Map<Float, Button>) {
        for ((pct, btn) in buttons) {
            if (pct == UiPrefs.overscanPct) {
                UiTheme.applyActiveBackground(btn, this)
                btn.setTextColor(UiTheme.darkTextInt)
            } else {
                btn.background = getDrawable(R.drawable.bg_chip)
                btn.setTextColor(UiTheme.textInt)
            }
        }
    }

    private fun refreshParentalButton() {
        findViewById<Button>(R.id.btnParentalCode).setText(
            if (UiPrefs.parentalCode.isEmpty()) R.string.ui_parental_set
            else R.string.ui_parental_change
        )
    }

    private fun refreshCurrentList() {
        lifecycleScope.launch {
            val sources = ContentStore.enabledSources(this@SettingsActivity)
            findViewById<TextView>(R.id.currentListText).text =
                if (sources.isEmpty()) getString(R.string.ui_no_list_yet)
                else sources.joinToString("\n") { s ->
                    "${s.name} — ${s.channelCount} ch · ${s.filmCount} f · ${s.seriesCount} s"
                }
        }
    }

    private fun refreshStorageSection() {
        findViewById<TextView>(R.id.storagePathText).text =
            getString(R.string.storage_folder, DeviceStorage.root(this).absolutePath)
        findViewById<Button>(R.id.btnAllFilesAccess).visibility =
            if (DeviceStorage.hasAllFilesAccess(this)) View.GONE else View.VISIBLE
    }

    // --- in-app update (UpdateChecker): "Nouvelle mise à jour" dialog
    // then a progress dialog; both at an explicit 90% width (Zeno
    // Play v1.0.15 lesson — a bare Dialog measures ~0 wide on a 720px
    // phone). Cancel calls UpdateChecker.cancelDownload().
    // ------------------------------------------------------------------
    private fun showUpdateAvailableDialog(info: UpdateChecker.UpdateInfo) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ui_update_title)
            .setMessage(
                getString(
                    R.string.ui_update_message,
                    info.versionName, formatUpdateSize(info.size)
                )
            )
            .setPositiveButton(R.string.update_download) { _, _ ->
                startUpdateDownload(info)
            }
            .setNegativeButton(R.string.update_later, null)
            .create()
        dialog.show()
        setDialogWidth90(dialog)
    }

    private fun startUpdateDownload(info: UpdateChecker.UpdateInfo) {
        val progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val percentText = TextView(this).apply {
            text = "0%"
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 12, 0, 0)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 8)
            addView(progressBar)
            addView(percentText)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ui_update_downloading)
            .setView(layout)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ ->
                UpdateChecker.cancelDownload()
            }
            .create()
        dialog.show()
        setDialogWidth90(dialog)
        lifecycleScope.launch {
            // onProgress runs on the download (IO) thread — post UI
            // updates back to the main thread.
            val file = UpdateChecker.download(this@SettingsActivity, info.apkUrl) { pct ->
                progressBar.post {
                    progressBar.progress = pct
                    percentText.text = "$pct%"
                }
            }
            if (dialog.isShowing) dialog.dismiss()
            when {
                file != null -> UpdateChecker.install(this@SettingsActivity, file)
                UpdateChecker.downloadCancelled -> Toast.makeText(
                    this@SettingsActivity, R.string.ui_update_cancelled,
                    Toast.LENGTH_SHORT
                ).show()
                else -> Toast.makeText(
                    this@SettingsActivity, R.string.update_download_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** v1.0.15 lesson: explicit 90% of the screen width. */
    private fun setDialogWidth90(dialog: AlertDialog) {
        dialog.window?.let { window ->
            val width = (resources.displayMetrics.widthPixels * 0.9).toInt()
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun formatUpdateSize(bytes: Long): String = when {
        bytes >= 1_048_576L -> "%.1f Mo".format(bytes / 1_048_576.0)
        bytes >= 1024L -> "%d Ko".format(bytes / 1024)
        bytes > 0L -> "%d o".format(bytes)
        else -> "?"
    }
}
