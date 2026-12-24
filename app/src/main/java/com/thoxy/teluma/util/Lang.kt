package com.thoxy.teluma.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.view.View
import com.thoxy.teluma.R
import java.util.Locale

/**
 * The app's language (Settings > Appearance > Language), as the reference offers it: System or one of its languages,
 * each named in itself.
 *
 * Android 13+: the per-app language of the system (LocaleManager, also set from Android's own App languages screen,
 * res/xml/locales_config.xml lists them). Older Android: the chosen locale is kept in the preferences and the
 * Application and the activity are created on a context in that locale (attachBaseContext).
 */
object Lang {
    /** tag ("" = system) -> the language's own name; tags as LocaleList.forLanguageTags reads them */
    val ALL: List<Pair<String, String>> = listOf(
        "ar" to "عربى",
        "bg" to "Български",
        "zh-CN" to "中文（简体）",
        "hr" to "Hrvatski",
        "cs" to "Čeština",
        "da" to "Dansk",
        "nl" to "Nederlands",
        "en" to "English",
        "fi" to "Suomi",
        "fr" to "Français",
        "ka" to "ქართული",
        "de" to "Deutsch",
        "el" to "Ελληνικά",
        "iw" to "עברית",
        "hu" to "Magyar",
        "it" to "Italiano",
        "lv" to "Latviešu",
        "lt" to "Lietuvių",
        "nb" to "Norsk",
        "pl" to "Polski",
        "pt-PT" to "Português",
        "pt-BR" to "Português (Brasil)",
        "ro" to "Română",
        "ru" to "Русский",
        "sr" to "Српски",
        "sr-Latn" to "Srpski (latinica)",
        "sk" to "Slovenčina",
        "sl" to "Slovenščina",
        "es" to "Español",
        "sv" to "Svenska",
        "tr" to "Türkçe",
        "uk" to "Українська",
        "vi" to "Tiếng Việt",
    )

    private const val PREFS = "teluma"
    private const val KEY = "lang"

    fun name(tag: String): String? = ALL.firstOrNull { same(it.first, tag) }?.second

    /** the language in use: the system's per-app language on 13+, else the stored one ("" = system) */
    fun current(ctx: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val l = ctx.getSystemService(LocaleManager::class.java)?.applicationLocales
            return if (l == null || l.isEmpty) "" else ALL.firstOrNull { same(it.first, l[0].toLanguageTag()) }?.first ?: l[0].toLanguageTag()
        }
        return stored(ctx)
    }

    private fun stored(ctx: Context) = com.thoxy.teluma.data.SafePrefs(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).getString(KEY, "") ?: ""

    /**
     * Applies a choice. Returns true when the caller must recreate its activity itself (Android < 13; on 13+ the
     * system recreates it).
     */
    fun set(ctx: Context, tag: String): Boolean {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, tag).apply()
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.getSystemService(LocaleManager::class.java)?.applicationLocales =
                if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
            return false
        }
        // the Application's resources (App.app.getString: notifications, the phone page, background work) follow too
        val app = ctx.applicationContext
        val conf = Configuration(app.resources.configuration)
        apply(conf, if (tag.isEmpty()) systemLocales() else LocaleList.forLanguageTags(tag))
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(conf, app.resources.displayMetrics)
        return true
    }

    /** attachBaseContext of the Application, the activity and the services (Android < 13) */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return directed(base)
        val tag = stored(base)
        if (tag.isEmpty()) return directed(base)
        // the language alone: whatever else the override says (orientation, size) would stay as it is now for good
        val conf = Configuration().apply { fontScale = 0f }
        apply(conf, LocaleList.forLanguageTags(tag))
        return base.createConfigurationContext(conf)
    }

    /**
     * The direction of the texts the app has: a device in Persian or Urdu, which it is not translated to, shows it in
     * English, from left to right (the system would lay it out from right to left).
     */
    private fun directed(base: Context): Context {
        val rtl = base.resources.getBoolean(R.bool.rtl)
        if (rtl == (base.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)) return base
        return base.createConfigurationContext(Configuration().apply { fontScale = 0f; setLayoutDirection(Locale.forLanguageTag(if (rtl) "ar" else "en")) })
    }

    private fun apply(conf: Configuration, l: LocaleList) {
        conf.setLocales(l)
        conf.setLayoutDirection(l[0])
        LocaleList.setDefault(l)
        Locale.setDefault(l[0])
    }

    private fun systemLocales(): LocaleList = android.content.res.Resources.getSystem().configuration.locales

    /** "iw" / "he", "pt-PT" / "pt", "zh-CN" / "zh-Hans-CN": the same language for the picker's check mark */
    private fun same(a: String, b: String): Boolean {
        if (a.equals(b, true)) return true
        val x = Locale.forLanguageTag(a); val y = Locale.forLanguageTag(b)
        fun lang(l: Locale) = when (l.language) { "he" -> "iw"; "no" -> "nb"; else -> l.language }
        if (lang(x) != lang(y)) return false
        val sx = x.script.ifEmpty { if (x.language == "sr") "Cyrl" else "" }; val sy = y.script.ifEmpty { if (y.language == "sr") "Cyrl" else "" }
        if (sx != sy && !(x.language == "zh")) return false
        return x.country.isEmpty() || y.country.isEmpty() || x.country == y.country ||
            (x.language == "pt" && (x.country == "BR") == (y.country == "BR"))
    }
}
