package io.github.xixka.qbittorrent.util

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Interface language handling, LibreTorrent-style: an explicit language row in
 * the appearance settings that overrides the system language for the whole app.
 *
 * The choice is stored through [AppCompatDelegate.setApplicationLocales], which
 * on Android 13+ is the very same per-app locale list the system language
 * picker writes (see `res/xml/locales_config.xml`), so the two stay in sync
 * in both directions. Below Android 13 appcompat persists the list itself
 * (the `AppLocalesMetadataHolderService` manifest entry with `autoStoreLocales`)
 * and applies it to every AppCompatActivity before it inflates anything.
 */
object LocaleUtils {

    /** Sentinel for "follow the system language" (no app-specific locale). */
    const val TAG_SYSTEM = ""

    /**
     * One supported interface language: a BCP 47 tag and its native name
     * (shown untranslated, like the system per-app language picker does).
     */
    data class Language(val tag: String, val nativeName: String) {
        val locale: Locale get() = Locale.forLanguageTag(tag)
    }

    /**
     * Languages the app really ships translations for — exactly the
     * `values-*` resource qualifiers. A locale without its own `values-*`
     * directory would silently fall back to English, so offering it here
     * would only mislead. Keep in sync with `res/xml/locales_config.xml` when
     * a translation is added.
     */
    val supported: List<Language> = listOf(
        Language("en", "English"),
        Language("zh-CN", "简体中文"),
    )

    /**
     * The tag currently in effect, or [TAG_SYSTEM] when the app follows the
     * system language. Read live from the AppCompat locale list (not from the
     * preference) so a change made in the Android 13+ system picker shows up
     * here as well. A system locale that only differs by script (e.g.
     * zh-Hans-CN picked in the system picker) maps onto the supported tag.
     */
    fun currentTag(): String {
        val live = AppCompatDelegate.getApplicationLocales()
        val locale = live.get(0) ?: return TAG_SYSTEM
        return supported.firstOrNull {
            it.locale.language == locale.language && it.locale.country == locale.country
        }?.tag ?: live.toLanguageTags()
    }

    /**
     * Human-readable name of [tag]: the native name for a supported language,
     * [systemLabel] for [TAG_SYSTEM], otherwise the locale's own display name
     * (fallback: the raw tag).
     */
    fun nameOf(tag: String, systemLabel: String): String = when {
        tag == TAG_SYSTEM -> systemLabel
        else -> supported.firstOrNull { it.tag == tag }?.nativeName
            ?: Locale.forLanguageTag(tag).let { it.getDisplayName(it) }.ifBlank { tag }
    }

    /**
     * Applies [tag] (or [TAG_SYSTEM] for the system language) app-wide.
     * AppCompat recreates the started AppCompatActivity instances so every
     * string is re-resolved; an unchanged choice is a no-op so the settings
     * screen is not needlessly recreated.
     */
    fun apply(tag: String) {
        val locales = if (tag == TAG_SYSTEM) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        if (AppCompatDelegate.getApplicationLocales() == locales) return
        AppCompatDelegate.setApplicationLocales(locales)
    }
}
