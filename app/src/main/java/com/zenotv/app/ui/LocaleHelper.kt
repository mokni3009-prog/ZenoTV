package com.zenotv.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import java.util.Locale

/**
 * App locale: FR default, AR (RTL) / EN (LTR) — UI_SPEC §3.12.
 * The language is chosen in Setting and applies to every screen
 * (FullScreenActivity wraps its base context through here).
 */
object LocaleHelper {

    fun localeFor(code: String): Locale = when (code) {
        UiPrefs.LANG_AR -> Locale("ar")
        UiPrefs.LANG_EN -> Locale.ENGLISH
        else -> Locale.FRENCH
    }

    fun wrapContext(context: Context): Context {
        val locale = localeFor(UiPrefs.language)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    @Suppress("unused")
    class WrappedContext(base: Context) : ContextWrapper(base)
}
