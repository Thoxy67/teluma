package com.thoxy.teluma.feature

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Vod
import java.net.URLEncoder

/**
 * Trailers, in a YouTube app of the device: the one the provider names, else (or on a long press) a search for the
 * title. SmartTube and TizenTube Cobalt come before YouTube itself; Settings > Other > VOD says which one.
 */
object Trailer {
    /** the apps known, in the order they are tried */
    private val APPS = listOf(
        "org.smarttube.stable" to "SmartTube", "org.smarttube.beta" to "SmartTube beta",
        "com.teamsmart.videomanager.tv" to "SmartTube", "com.liskovsoft.smarttubetv.beta" to "SmartTube beta",
        "io.gh.reisxd.tizentube.cobalt" to "TizenTube Cobalt",
        "com.google.android.youtube.tv" to "YouTube", "com.google.android.youtube" to "YouTube",
    )

    /** the package chosen; "": the first one there is */
    var app: String
        get() = App.prefs.sv("trailer_app").orEmpty()
        set(v) = App.prefs.setSv("trailer_app", v.ifEmpty { null })

    fun name(pkg: String) = APPS.firstOrNull { it.first == pkg }?.second ?: pkg

    /** the ones installed (the manifest's <queries> names them: Android 11 hides the others) */
    fun installed(): List<String> = APPS.map { it.first }.filter { p ->
        Intent(Intent.ACTION_VIEW, Uri.parse(WATCH + "aaaaaaaaaaa")).setPackage(p).resolveActivity(App.app.packageManager) != null
    }

    private const val WATCH = "https://www.youtube.com/watch?v="
    private val ID = Regex("[\\w-]{11}")
    private val IN_URL = Regex("(?:youtu\\.be/|[?&]v=|/embed/|/shorts/)([\\w-]{11})(?![\\w-])")

    /** The address of what the provider gave (an id, a YouTube address, another site's); null when it is neither. */
    internal fun given(t: String?): String? {
        val s = t?.trim().orEmpty()
        if (ID.matches(s)) return WATCH + s
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) return null
        return IN_URL.find(s)?.let { WATCH + it.groupValues[1] } ?: s
    }

    /** [word]: "trailer" in the viewer's language */
    internal fun search(name: String, year: String?, word: String): String {
        val y = year?.trim()?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) && it != "0000" }
        // a name may carry the year itself ("Heat (1995)")
        val (title, own) = OnlineMeta.cleanTitle(Vod.shortName(name, y))
        return "https://www.youtube.com/results?search_query=" + URLEncoder.encode(listOfNotNull(title, y ?: own, word).joinToString(" "), "UTF-8")
    }

    /** False when no app of the device can. [searchOnly]: the provider's own trailer is left aside (some are gone). */
    fun open(act: Activity, trailer: String?, name: String, year: String?, searchOnly: Boolean = false): Boolean {
        val url = (if (searchOnly) null else given(trailer)) ?: search(name, year, act.getString(R.string.v_trailer_word))
        val youtube = url.startsWith("https://www.youtube.com/")
        // last, whatever opens the address: a browser, another app
        val order = if (!youtube) listOf(null) else (listOf(app) + APPS.map { it.first }).filter { it.isNotEmpty() }.distinct() + null
        for (p in order) try {
            act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(p).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch (_: Exception) { /* not there, or it does not open such an address: the next one */ }
        return false
    }
}
