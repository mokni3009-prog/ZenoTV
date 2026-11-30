package com.zenotv.app.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import com.zenotv.app.R

/**
 * Side rail — UI_SPEC §2: 6 items in order (Live TV / Movies / Séries /
 * Favori / Setting / Profile), vertically centred, NO logo, NO profile
 * name at the bottom. Expanded 168dp; collapsed 62dp (icons only) in
 * Live TV / Movies / Séries / Favori / detail screens, expanding on hover /
 * focus in 0.38 s. Active item = gradient fill + dark text + glow
 * (same treatment as the active channel). Rail titles translate in
 * the 3 languages (strings_ui).
 * Coach's final decision 2026-11-30: the rail stays CLEAN, NO logo
 * (the earlier order to add the logo is cancelled).
 */
enum class RailSection { LIVE, MOVIES, SERIES, FAVORITES, SETTINGS, PROFILES }

object SideRail {
    private const val EXPANDED_DP = 168
    private const val COLLAPSED_DP = 62

    fun bind(activity: FullScreenActivity, active: RailSection, collapsed: Boolean) {
        val rail = activity.findViewById<View>(R.id.sideRail) ?: return
        val items = listOf(
            Triple(R.id.railLive, RailSection.LIVE, LiveTvActivity::class.java),
            Triple(R.id.railMovies, RailSection.MOVIES, VodActivity::class.java),
            Triple(R.id.railSeries, RailSection.SERIES, VodActivity::class.java),
            Triple(R.id.railFavori, RailSection.FAVORITES, FavoritesActivity::class.java),
            Triple(R.id.railSetting, RailSection.SETTINGS, SettingsActivity::class.java),
            Triple(R.id.railProfile, RailSection.PROFILES, ProfilesActivity::class.java)
        )
        for ((id, section, target) in items) {
            val item = activity.findViewById<View>(id) ?: continue
            val isActive = section == active
            paintItem(item, isActive, activity)
            item.setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.15f else 1f)
                    .scaleY(if (hasFocus) 1.15f else 1f).setDuration(150).start()
                if (hasFocus && collapsed) expand(rail, activity)
            }
            item.setOnHoverListener { _, _ ->
                if (collapsed) expand(rail, activity)
                false
            }
            item.setOnClickListener {
                if (section == active) return@setOnClickListener
                val intent = Intent(activity, target)
                if (section == RailSection.MOVIES) {
                    intent.putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_MOVIES)
                }
                if (section == RailSection.SERIES) {
                    intent.putExtra(VodActivity.EXTRA_MODE, VodActivity.MODE_SERIES)
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                activity.startActivity(intent)
            }
        }
        // Collapse again once focus leaves the rail.
        activity.window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener(
            object : ViewTreeObserver.OnGlobalFocusChangeListener {
                override fun onGlobalFocusChanged(oldFocus: View?, newFocus: View?) {
                    if (!collapsed) return
                    val inRail = newFocus != null && isDescendantOf(newFocus, rail)
                    if (!inRail) collapse(rail, activity)
                }
            }
        )
        if (collapsed) {
            setRailWidth(rail, activity, COLLAPSED_DP)
            setLabelsVisible(activity, false)
        }
        // v1.0.2 continuous UI monitor: record the mode this screen
        // asked for, and verify the rail actually reached it (a rail
        // that stays expanded in a list screen is the v1.0.1 bug).
        UiMonitor.noteRailMode(activity, collapsed)
        UiMonitor.verifyRailNow(activity, collapsed)
    }

    /** Paint one rail item active / inactive (shared by bind + refreshActive). */
    private fun paintItem(item: View, isActive: Boolean, activity: FullScreenActivity) {
        val label = (item as? ViewGroup)?.getChildAt(1) as? TextView
        val icon = (item as? ViewGroup)?.getChildAt(0) as? ImageView
        if (isActive) {
            UiTheme.applyActiveBackground(item, activity)
            label?.paint?.shader = null
            label?.setTextColor(UiTheme.darkTextInt)
            icon?.setColorFilter(UiTheme.darkTextInt)
        } else {
            item.background = null
            // Prototype .rail a span: gradient text (gold -> cyan).
            label?.paint?.shader = null
            label?.setTextColor(UiTheme.textInt)
            label?.let { PosterArt.applyGradientText(it) }
            icon?.setColorFilter(UiTheme.goldInt)
        }
    }

    /**
     * Repaint the active rail item WITHOUT re-binding listeners.
     * Used by VodActivity.onNewIntent: Movies and Séries share one
     * activity, and a rail tap with FLAG_ACTIVITY_REORDER_TO_FRONT
     * brings the existing instance forward — the highlight must
     * follow the new mode, or the user sees "Movies" highlighted
     * while looking at series (v1.0.3 bug: Séries never opened).
     */
    fun refreshActive(activity: FullScreenActivity, active: RailSection) {
        val ids = listOf(
            R.id.railLive to RailSection.LIVE,
            R.id.railMovies to RailSection.MOVIES,
            R.id.railSeries to RailSection.SERIES,
            R.id.railFavori to RailSection.FAVORITES,
            R.id.railSetting to RailSection.SETTINGS,
            R.id.railProfile to RailSection.PROFILES
        )
        for ((id, section) in ids) {
            activity.findViewById<View>(id)?.let { paintItem(it, section == active, activity) }
        }
    }

    private fun isDescendantOf(view: View, parent: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v == parent) return true
            v = v.parent as? View
        }
        return false
    }

    private fun setLabelsVisible(activity: FullScreenActivity, visible: Boolean) {
        val ids = listOf(
            R.id.railLiveLabel, R.id.railMoviesLabel, R.id.railSeriesLabel,
            R.id.railFavoriLabel, R.id.railSettingLabel, R.id.railProfileLabel
        )
        for (id in ids) {
            activity.findViewById<TextView>(id)?.visibility =
                if (visible) View.VISIBLE else View.GONE
        }
    }

    private fun setRailWidth(rail: View, activity: FullScreenActivity, dp: Int) {
        val params = rail.layoutParams
        params.width = UiTheme.dp(activity, dp)
        rail.layoutParams = params
    }

    private fun expand(rail: View, activity: FullScreenActivity) {
        setLabelsVisible(activity, true)
        animateWidth(rail, activity, COLLAPSED_DP, EXPANDED_DP)
    }

    private fun collapse(rail: View, activity: FullScreenActivity) {
        setLabelsVisible(activity, false)
        animateWidth(rail, activity, EXPANDED_DP, COLLAPSED_DP)
    }

    private fun animateWidth(rail: View, activity: FullScreenActivity, fromDp: Int, toDp: Int) {
        val from = UiTheme.dp(activity, fromDp)
        val to = UiTheme.dp(activity, toDp)
        if (rail.layoutParams.width == to) return
        ValueAnimator.ofInt(from, to).apply {
            duration = 380
            addUpdateListener {
                val params = rail.layoutParams
                params.width = it.animatedValue as Int
                rail.layoutParams = params
            }
            start()
        }
    }
}
