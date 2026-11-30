package com.zenotv.app.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.zenotv.app.R

/**
 * Shared dialogs & sheets (UI_SPEC §3.15):
 * - exit confirmation (first focus "Annuler" — in FullScreenActivity),
 * - delete confirmation (first focus "Annuler"),
 * - parental PIN (4 digits),
 * - info sheet (name + source — NO programme data, EPG removed),
 * - remote-control guide (opened from Setting, or G in Setting),
 * - context menu (long-press on film / series / episode / profile /
 *   favourite channel — NO "Voir le guide EPG" item).
 */
object Dialogs {

    fun confirmDelete(
        context: Context,
        title: String,
        message: String,
        onConfirm: () -> Unit
    ) {
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ui_ok) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.ui_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

    /** PIN dialog (4 digits). onPin receives the entered code.
     *  onCancel fires when the dialog is dismissed WITHOUT a
     *  successful PIN (Cancel / Back) — never after onPin.
     *  NOTE: onCancel comes BEFORE onPin so a trailing lambda at a
     *  call site still binds to onPin (Kotlin binds it to the last
     *  function parameter). */
    fun showPinDialog(
        context: Context,
        onCancel: (() -> Unit)? = null,
        onPin: (String) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_pin, null)
        val field = view.findViewById<EditText>(R.id.pinField)
        val error = view.findViewById<TextView>(R.id.pinError)
        var handled = false
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.ui_pin_title)
            .setView(view)
            .setPositiveButton(R.string.ui_ok, null)
            .setNegativeButton(R.string.ui_cancel, null)
            .create()
        dialog.setOnDismissListener { if (!handled) onCancel?.invoke() }
        dialog.setOnShowListener {
            field.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = field.text.toString()
                if (code.length == 4 && code.all { it.isDigit() }) {
                    handled = true
                    dialog.dismiss()
                    onPin(code)
                } else {
                    error.visibility = View.VISIBLE
                }
            }
        }
        dialog.show()
    }

    /** Ask for the parental code; runs [onOk] only when it matches.
     *  T3: the check is the salted-hash comparison in Prefs — the
     *  code itself is never read back anywhere.
     *  onCancel fires when authentication did NOT succeed (dialog
     *  dismissed, or a wrong code).
     *  NOTE: onCancel comes BEFORE onOk so a trailing lambda at a
     *  call site still binds to onOk (Kotlin binds it to the last
     *  function parameter). */
    fun requirePin(
        context: Context,
        onCancel: (() -> Unit)? = null,
        onOk: () -> Unit
    ) {
        if (!com.zenotv.app.Prefs.isParentalCodeSet()) {
            Toast.makeText(context, R.string.ui_manage_no_code, Toast.LENGTH_LONG).show()
            onCancel?.invoke()
            return
        }
        showPinDialog(context, onPin = { code ->
            if (com.zenotv.app.Prefs.checkParentalCode(code)) onOk()
            else {
                Toast.makeText(context, R.string.ui_pin_wrong, Toast.LENGTH_SHORT).show()
                onCancel?.invoke()
            }
        }, onCancel = onCancel)
    }

    /** Info sheet: name + source + basic facts. No programme data. */
    fun showInfo(context: Context, title: String, source: String?, extra: String? = null) {
        val message = buildString {
            append(title)
            if (!source.isNullOrBlank()) append("\n").append(
                context.getString(R.string.ui_info_source, source)
            )
            if (!extra.isNullOrBlank()) append("\n").append(extra)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.ui_info_title)
            .setMessage(message)
            .setPositiveButton(R.string.ui_ok, null)
            .show()
    }

    /** Interactive remote guide (Setting, or G in Setting). */
    fun showRemoteGuide(context: Context) {
        val lang = UiPrefs.language
        val text = when (lang) {
            UiPrefs.LANG_AR -> REMOTE_GUIDE_AR
            UiPrefs.LANG_EN -> REMOTE_GUIDE_EN
            else -> REMOTE_GUIDE_FR
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.ui_guide_title)
            .setMessage(text)
            .setPositiveButton(R.string.ui_ok, null)
            .show()
    }

    fun showContextMenu(
        context: Context,
        title: String,
        items: List<Pair<String, () -> Unit>>
    ) {
        if (items.isEmpty()) return
        val labels = items.map { it.first }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(title)
            .setItems(labels) { _, which -> items[which].second() }
            .setNegativeButton(R.string.ui_cancel, null)
            .show()
    }

    private const val REMOTE_GUIDE_FR = "OK / Entrée : confirmer, ouvrir\n" +
        "Retour (Échap) : revenir en arrière — maintenu : retour direct à Live TV\n" +
        "Flèches ↑ ↓ ← → : déplacer le focus (sans retour au début)\n" +
        "Tab : navigation linéaire (avec retour au début)\n" +
        "0–9 : numéro de chaîne (validation après 2 s ou OK)\n" +
        ", et . : zapping dans le lecteur\n" +
        "C : recherche (sinon : recherche vocale non disponible)\n" +
        "F / R (Rouge) / V (Vert) : favori\n" +
        "I : informations (sans données de programme)\n" +
        "M : muet — + / − : volume ±5\n" +
        "G : sans effet (sauf dans Setting : ce guide)\n" +
        "J (Jaune) : bascule liste ⇄ grille ; sous-titres dans le lecteur VOD\n" +
        "B (Bleu) : ouvrir Setting\n" +
        "Page ↑ / ↓ : zapping\n" +
        "Maintien 500 ms : gestion (§41) / menu contextuel\n" +
        "Maintien OK 2 s : déverrouiller le lecteur"

    private const val REMOTE_GUIDE_EN = "OK / Enter: confirm, open\n" +
        "Back (Esc): go back — held: straight back to Live TV\n" +
        "Arrows ↑ ↓ ← →: move focus (no wrap-around)\n" +
        "Tab: linear navigation (wraps)\n" +
        "0–9: channel number (confirmed after 2 s or OK)\n" +
        ", and .: zapping in the player\n" +
        "C: search (otherwise: voice search not available)\n" +
        "F / R (Red) / V (Green): favorite\n" +
        "I: information (no programme data)\n" +
        "M: mute — + / −: volume ±5\n" +
        "G: no effect (except in Setting: this guide)\n" +
        "J (Yellow): list ⇄ grid; subtitles in the VOD player\n" +
        "B (Blue): open Setting\n" +
        "Page ↑ / ↓: zapping\n" +
        "Hold 500 ms: manage (§41) / context menu\n" +
        "Hold OK 2 s: unlock the player"

    private const val REMOTE_GUIDE_AR = "OK / إدخال: تأكيد، فتح\n" +
        "رجوع (Esc): العودة — مطولًا: العودة مباشرة إلى التلفاز المباشر\n" +
        "الأسهم ↑ ↓ ← →: تحريك التركيز (بلا التفاف)\n" +
        "Tab: تنقل خطي (يلتف)\n" +
        "0–9: رقم القناة (التأكيد بعد ثانيتين أو OK)\n" +
        "، و .: زابينغ في المشغل\n" +
        "C: بحث (وإلا: البحث الصوتي غير متاح)\n" +
        "F / R (أحمر) / V (أخضر): المفضلة\n" +
        "I: معلومات (بلا بيانات برامج)\n" +
        "M: كتم — + / −: الصوت ±5\n" +
        "G: بلا تأثير (إلا في الإعدادات: هذا الدليل)\n" +
        "J (أصفر): قائمة ⇄ شبكة؛ الترجمة في مشغل VOD\n" +
        "B (أزرق): فتح الإعدادات\n" +
        "Page ↑ / ↓: زابينغ\n" +
        "ضغطة مطولة 500ms: الإدارة (§41) / القائمة السياقية\n" +
        "OK مطولًا ثانيتين: فتح قفل المشغل"
}
