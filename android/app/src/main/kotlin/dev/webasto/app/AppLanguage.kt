package dev.webasto.app

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList

// Language of the app: follow the system (default) or fixed. Android 13 keeps it per app (LocaleManager); the
// activity is recreated when it changes.
enum class AppLanguage(val tag: String) {
    System(""), German("de"), English("en");

    companion object {
        // The first language tag of the per-app list ("de-DE" counts as German); empty list = follow the system.
        fun of(tags: String?): AppLanguage {
            val first = tags.orEmpty().substringBefore(',').trim().lowercase()
            return entries.firstOrNull { it.tag.isNotEmpty() && (first == it.tag || first.startsWith(it.tag + "-")) } ?: System
        }

        fun get(ctx: Context): AppLanguage =
            of(ctx.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())

        fun set(ctx: Context, language: AppLanguage) {
            ctx.getSystemService(LocaleManager::class.java).applicationLocales =
                if (language == System) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(language.tag)
        }
    }
}
