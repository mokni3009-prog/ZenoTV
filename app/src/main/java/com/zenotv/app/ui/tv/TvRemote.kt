package com.zenotv.app.ui.tv

import android.view.KeyEvent
import android.view.View
import com.zenotv.app.Prefs

/**
 * Shared remote-control layer for the future TV UI (Leanback).
 *
 * The remote-control plan (full button map per screen + first-focus
 * rules + anticipated problems and solutions) is a REAL requirement
 * for the real app — not prototype-only. When the TV interface lands,
 * it implements the plan on top of this layer. v1.0.0 is phone-first:
 * nothing here is used by the phone UI and nothing here changes
 * phone behavior.
 *
 * Three things live here, once, shared by every TV screen:
 *  - focus memory (where the user was, per screen),
 *  - key handling (DPAD / OK / Back / media keys),
 *  - Back behavior (sheet first, then player, then screen).
 *
 * T-135 (v1.0.7) — assignable shortcuts, keys only: the 26 actions
 * below are the app's REAL shortcuts (every default is the key the
 * player / Live TV / VOD screens already use today — see
 * PlayerActivity.dispatchKeyEvent, LiveTvActivity.dispatchKeyEvent,
 * VodActivity.dispatchKeyEvent). Each action has a default key and
 * an optional stored override ([Prefs.remoteKeyOverride]); the
 * assignment UI (a rebind screen) waits for a coach decision.
 * Actions with [KeyEvent.KEYCODE_UNKNOWN] as default exist in the
 * app (controller / lock button / timeshift / external player) but
 * have no key today — they are assignable, not dead.
 */
object TvRemote {

    /** The 26 assignable remote actions (T-135, OwnTV pattern). */
    enum class Action(
        val defaultKeyCode: Int,
        val altKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    ) {
        // Player.
        PLAY_PAUSE(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE),
        SEEK_FORWARD(KeyEvent.KEYCODE_DPAD_RIGHT),
        SEEK_BACK(KeyEvent.KEYCODE_DPAD_LEFT),
        CHANNEL_NEXT(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PERIOD),
        CHANNEL_PREV(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_COMMA),
        PREVIOUS_CHANNEL(KeyEvent.KEYCODE_UNKNOWN),
        VOLUME_UP(KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS),
        VOLUME_DOWN(KeyEvent.KEYCODE_MINUS),
        MUTE(KeyEvent.KEYCODE_M),
        SUBTITLES_TOGGLE(KeyEvent.KEYCODE_J),
        FAVORITE_TOGGLE(KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_R),
        INFO(KeyEvent.KEYCODE_I),
        SETTINGS(KeyEvent.KEYCODE_B),
        DIGIT_ENTRY(KeyEvent.KEYCODE_0),
        PAUSE_LIVE_TV(KeyEvent.KEYCODE_UNKNOWN),
        GO_LIVE(KeyEvent.KEYCODE_UNKNOWN),
        LOCK_PLAYER(KeyEvent.KEYCODE_UNKNOWN),
        EXTERNAL_PLAYER(KeyEvent.KEYCODE_UNKNOWN),
        BACK_EXIT(KeyEvent.KEYCODE_BACK),
        // Lists (Live TV / VOD).
        SEARCH(KeyEvent.KEYCODE_C),
        LIST_GRID_TOGGLE(KeyEvent.KEYCODE_J),
        PAGE_UP(KeyEvent.KEYCODE_PAGE_UP),
        PAGE_DOWN(KeyEvent.KEYCODE_PAGE_DOWN),
        CLEAR_OSD(KeyEvent.KEYCODE_ESCAPE),
        CONFIRM_OSD(KeyEvent.KEYCODE_ENTER),
        MANAGE_ITEM(KeyEvent.KEYCODE_UNKNOWN);
    }

    /** The effective key for [action]: the stored override, or the
     *  default when none is stored (0). */
    fun keyFor(action: Action): Int {
        val override = Prefs.remoteKeyOverride(action.name)
        return if (override != 0) override else action.defaultKeyCode
    }

    /** Rebind [action] to [keyCode] (0 clears the override back to
     *  the default). Never throws. */
    fun setKey(action: Action, keyCode: Int) {
        try {
            Prefs.setRemoteKeyOverride(action.name, keyCode)
        } catch (_: Throwable) {
        }
    }

    /** Clear every override — all 26 actions go back to defaults. */
    fun resetAll() {
        for (action in Action.values()) setKey(action, 0)
    }

    /**
     * The action a pressed [keyCode] triggers, if any. Digit keys
     * (0–9) are [Action.DIGIT_ENTRY]; the media keys resolve to
     * their player actions (NEXT/PREVIOUS → channel, FAST_FORWARD /
     * REWIND → seek). Returns null for unbound keys.
     */
    fun actionFor(keyCode: Int): Action? {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return Action.DIGIT_ENTRY
        }
        for (action in Action.values()) {
            if (keyFor(action) == keyCode || action.altKeyCode == keyCode) {
                return action
            }
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> Action.PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> Action.CHANNEL_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Action.CHANNEL_PREV
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> Action.SEEK_FORWARD
            KeyEvent.KEYCODE_MEDIA_REWIND -> Action.SEEK_BACK
            else -> null
        }
    }

    /** Remembers the last focused view per screen key. */
    class FocusMemory {
        private val lastFocus = mutableMapOf<String, Int>()

        fun remember(screen: String, viewId: Int) {
            lastFocus[screen] = viewId
        }

        fun lastFocusedViewId(screen: String): Int? = lastFocus[screen]

        fun restore(root: View, screen: String): Boolean {
            val id = lastFocus[screen] ?: return false
            val view = root.findViewById<View>(id) ?: return false
            return view.requestFocus()
        }

        fun clear(screen: String) {
            lastFocus.remove(screen)
        }
    }

    /** Result of handling one key event. */
    enum class KeyResult { HANDLED, NOT_HANDLED, EXIT_SCREEN }

    /**
     * Central key routing. Screens call this first in
     * onKeyDown/onKeyUp; only keys it does not claim fall through to
     * the screen's own map. Media keys always go to the PlayerController.
     */
    fun routeKey(keyCode: Int, event: KeyEvent): KeyResult {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> KeyResult.NOT_HANDLED // screen's own map
            KeyEvent.KEYCODE_BACK -> KeyResult.EXIT_SCREEN
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND -> KeyResult.HANDLED // controller
            else -> KeyResult.NOT_HANDLED
        }
    }

    /** Back behavior: close the topmost layer first, never exit abruptly. */
    enum class BackLayer { SHEET, PLAYER, SCREEN }

    fun backLayer(openSheet: Boolean, playerOpen: Boolean): BackLayer {
        return when {
            openSheet -> BackLayer.SHEET
            playerOpen -> BackLayer.PLAYER
            else -> BackLayer.SCREEN
        }
    }
}
