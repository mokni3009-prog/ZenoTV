package com.zenotv.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.zenotv.app.Prefs
import com.zenotv.app.R
import com.zenotv.app.data.AppDatabase
import com.zenotv.app.data.ManagementRepository
import kotlinx.coroutines.launch

/**
 * Setting — prototype: EXACTLY 8 groups, in this order:
 * Moteur de lecture / DNS / Langue / Liste actuelle / Code parental /
 * Paquets du fournisseur / Ajuster l'écran / Télécommande & diagnostic.
 * No Reset / Update / Storage / Backup / Error-reporting / Report-a-
 * problem / About groups — those functions stay in code, they are just
 * not surfaced here (the prototype has none).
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

    private lateinit var engineButtons: Map<String, Button>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // T-028 — Kids Lock: Settings is PIN-gated when the lock is
        // on (parental enabled + a code set). The code is checked
        // salted-hash only (Prefs.checkParentalCode); cancel or a
        // wrong code closes Settings without entering it. Dormant
        // until a UI writes Prefs.kidsLock (no switch exists yet —
        // the pref defaults off, so nothing changes today).
        if (Prefs.kidsLock && Prefs.parentalEnabled && Prefs.isParentalCodeSet()) {
            Dialogs.requirePin(
                this,
                onOk = {},
                onCancel = { finish() }
            )
        }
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

        // DNS: Google (default) / Cloudflare — never the network DNS.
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

        // Current list + change list.
        refreshCurrentList()
        findViewById<View>(R.id.btnChangeList).setOnClickListener {
            startActivity(Intent(this, AddListActivity::class.java))
        }
        // "Réinitialiser les listes" (§41): back to the source layout
        // — hides/reorders/locks/packages all undone. Confirms first,
        // and clears BOTH management stores (the live SharedPreferences
        // store AND the Room management columns), so a reset can never
        // leave one behind (v1.0.4: the button and its strings existed
        // but nothing ever called them).
        findViewById<View>(R.id.btnResetLists).setOnClickListener {
            Dialogs.confirmDelete(
                this,
                getString(R.string.ui_settings_reset_lists),
                getString(R.string.ui_settings_reset_confirm)
            ) {
                lifecycleScope.launch {
                    ManagementRepository(AppDatabase.get(this@SettingsActivity)).resetLists()
                    ManageStore.resetAll(this@SettingsActivity)
                    Toast.makeText(
                        this@SettingsActivity,
                        R.string.ui_settings_reset_done, Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        // Parental code (kept when disabled, same code on re-enable).
        // Prototype: inline 4-digit field + «Définir le code» + switch
        // + status («Aucun code défini» / «Code défini»).
        val parentalSwitch = findViewById<Switch>(R.id.switchParental)
        parentalSwitch.isChecked = UiPrefs.parentalEnabled
        refreshParentalStatus()
        findViewById<Button>(R.id.btnParentalCode).setOnClickListener {
            val code = findViewById<EditText>(R.id.parentalCodeInput).text
                .toString().trim()
            if (code.length != 4 || code.any { !it.isDigit() }) {
                Toast.makeText(this, R.string.ui_manage_no_code, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            // T3: the code is stored salted+hashed in Prefs — the
            // plain code never reaches storage (nor any log).
            Prefs.setParentalCode(code)
            Toast.makeText(this, R.string.ui_pin_set, Toast.LENGTH_SHORT).show()
            refreshParentalStatus()
        }
        parentalSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !Prefs.isParentalCodeSet()) {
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

        // Overscan (Aucune / 2,5 % / 5 %).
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
    }

    override fun firstFocusableView(): View =
        engineButtons[UiPrefs.engineMode] ?: findViewById(R.id.btnEngineDefault)

    override fun onResume() {
        super.onResume()
        refreshCurrentList()
        refreshParentalStatus()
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

    private fun refreshParentalStatus() {
        findViewById<TextView>(R.id.parentalStatus).setText(
            if (!Prefs.isParentalCodeSet()) R.string.ui_parental_no_code
            else R.string.ui_parental_code_set
        )
    }

    private fun refreshCurrentList() {
        lifecycleScope.launch {
            val sources = ContentStore.enabledSources(this@SettingsActivity)
            // The user's own lists only: name + counts per source.
            findViewById<TextView>(R.id.currentListText).text =
                if (sources.isEmpty()) getString(R.string.ui_no_list_yet)
                else {
                    sources.joinToString("\n") { s ->
                        "${s.name} — ${s.channelCount} ch · ${s.filmCount} f · ${s.seriesCount} s"
                    }
                }
        }
    }
}
