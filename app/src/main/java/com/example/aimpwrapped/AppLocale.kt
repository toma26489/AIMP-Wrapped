package com.example.aimpwrapped

import android.content.Context
import android.content.res.Configuration
import java.util.Locale
import kotlin.math.abs

object AppLocale {
    private const val PREFS_NAME = "aimp_wrapped_prefs"
    private const val KEY_LANGUAGE = "app_language"
    const val LANG_EN = "en"
    const val LANG_FR = "fr"
    const val LANG_RU = "ru"

    @Volatile
    private var cachedLang: String = LANG_EN

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LANGUAGE, LANG_EN)
        cachedLang = when (saved) {
            LANG_FR -> LANG_FR
            LANG_RU -> LANG_RU
            else -> LANG_EN
        }
    }

    fun getLanguage(context: Context? = null): String {
        if (context != null) init(context)
        return cachedLang
    }

    fun isFrench(context: Context? = null): Boolean = getLanguage(context) == LANG_FR

    fun isRussian(context: Context? = null): Boolean = getLanguage(context) == LANG_RU

    fun setLanguage(context: Context, lang: String) {
        val normalized = when (lang) {
            LANG_FR -> LANG_FR
            LANG_RU -> LANG_RU
            else -> LANG_EN
        }
        cachedLang = normalized
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, normalized)
            .apply()
    }

    fun locale(context: Context? = null): Locale {
        return when (getLanguage(context)) {
            LANG_FR -> Locale.FRENCH
            LANG_RU -> Locale("ru", "RU")
            else -> Locale.ENGLISH
        }
    }

    fun tr(en: String, fr: String, ru: String = en): String {
        return when (cachedLang) {
            LANG_FR -> fr
            LANG_RU -> ru
            else -> en
        }
    }

    fun pluralRu(count: Long, one: String, few: String, many: String): String {
        return pluralRu((abs(count) % 100L).toInt(), one, few, many)
    }

    fun pluralRu(count: Int, one: String, few: String, many: String): String {
        val mod100 = abs(count) % 100
        val mod10 = mod100 % 10
        return when {
            mod100 in 11..19 -> many
            mod10 == 1 -> one
            mod10 in 2..4 -> few
            else -> many
        }
    }

    fun displayArtist(artist: String): String {
        val trimmed = artist.trim()
        if (trimmed.equals("Artiste inconnu", ignoreCase = true) ||
            trimmed.equals("Unknown Artist", ignoreCase = true) ||
            trimmed.equals("Неизвестный исполнитель", ignoreCase = true)
        ) {
            return tr("Unknown Artist", "Artiste inconnu", "Неизвестный исполнитель")
        }
        return artist
    }

    fun wrapContext(base: Context): Context {
        init(base)
        val loc = locale()
        Locale.setDefault(loc)
        val config = Configuration(base.resources.configuration)
        config.setLocale(loc)
        return base.createConfigurationContext(config)
    }
}