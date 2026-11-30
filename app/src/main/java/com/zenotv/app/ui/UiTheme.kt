package com.zenotv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Zeno TV identity tokens — UI_SPEC §1 (from the prototype `:root`).
 * Used as literals here on purpose: colors.xml / themes.xml belong to
 * another owner, so the UI layer carries the spec tokens itself.
 * Navy #020f2f · gold #ffc94d -> cyan #3fe3ff · Cairo font family.
 */
object UiTheme {
    const val NAVY = "#020f2f"
    const val NAVY_2 = "#071026"
    const val PANEL = "#0a1730"
    const val PANEL_2 = "#0e1e3d"
    const val GOLD = "#ffc94d"
    const val GOLD_2 = "#ffb52e"
    const val CYAN = "#3fe3ff"
    const val CYAN_2 = "#19b8ff"
    const val TEXT = "#ecf3ff"
    const val MUTED = "#93a7c9"
    const val MUTED_2 = "#64769c"
    const val DANGER = "#ff6b7a"
    const val DARK_TEXT = "#04101f"

    val navyInt: Int get() = Color.parseColor(NAVY)
    val panelInt: Int get() = Color.parseColor(PANEL)
    val panel2Int: Int get() = Color.parseColor(PANEL_2)
    val goldInt: Int get() = Color.parseColor(GOLD)
    val cyanInt: Int get() = Color.parseColor(CYAN)
    val textInt: Int get() = Color.parseColor(TEXT)
    val mutedInt: Int get() = Color.parseColor(MUTED)
    val muted2Int: Int get() = Color.parseColor(MUTED_2)
    val dangerInt: Int get() = Color.parseColor(DANGER)
    val darkTextInt: Int get() = Color.parseColor(DARK_TEXT)

    /** Gold -> cyan gradient (92deg in the prototype). Default radius 11px
     *  (prototype .rail a / .lv-row / .method radius). */
    fun gradientDrawable(cornerRadiusDp: Float = 11f, context: Context? = null): GradientDrawable {
        val d = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(goldInt, Color.parseColor("#ffe9a8"), Color.parseColor("#7ef0d4"), cyanInt)
        )
        val density = context?.resources?.displayMetrics?.density ?: 1f
        d.cornerRadius = cornerRadiusDp * density
        return d
    }

    /** Active / selected row: gradient fill + dark text + neon glow. */
    fun applyActiveBackground(view: android.view.View, context: Context) {
        view.background = gradientDrawable(11f, context)
        view.elevation = 8f
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
