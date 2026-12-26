package com.majkeylab.scanit

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

private const val LEGACY_APP_LANGUAGE_PREFS = "legacy_app_language"
private const val LEGACY_APP_LANGUAGE = "language_tag"

internal fun Context.saveLegacyAppLanguage(language: AppLanguage) {
    getSharedPreferences(LEGACY_APP_LANGUAGE_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(LEGACY_APP_LANGUAGE, language.languageTag)
        .apply()
}

internal fun Context.legacyAppLanguageTag(): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return null
    return getSharedPreferences(LEGACY_APP_LANGUAGE_PREFS, Context.MODE_PRIVATE)
        .getString(LEGACY_APP_LANGUAGE, null)
}

// On Android 10–12L the activity has the override, but the application context does not.
internal fun Context.resolveAppOcrScript(setting: OcrScript): OcrScript {
    if (setting != OcrScript.Auto) return setting
    val tag = legacyAppLanguageTag() ?: resources.configuration.locales.get(0)?.toLanguageTag()
    return resolveOcrScript(setting, tag)
}

internal fun Context.withAppLanguage(): Context {
    val tag = legacyAppLanguageTag() ?: return this
    val configuration = Configuration(resources.configuration)
    configuration.setLocale(Locale.forLanguageTag(tag))
    return createConfigurationContext(configuration)
}

internal fun localizedLegacyContext(context: Context): Context {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return context
    val localized = context.withAppLanguage()
    Locale.setDefault(localized.resources.configuration.locales.get(0))
    return localized
}
