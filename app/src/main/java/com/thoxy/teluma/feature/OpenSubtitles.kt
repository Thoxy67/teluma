package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.player.VodRef
import com.thoxy.teluma.util.Http
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One subtitle file found on OpenSubtitles. */
class SubHit(val fileId: Long, val lang: String, val release: String, val downloads: Long, val hearingImpaired: Boolean)

/**
 * opensubtitles.com REST API with the viewer's own key (Teluma addition): search a movie or an episode, download one
 * file (kept in cache/subs), which the player loads as a side-loaded subtitle track.
 */
object OpenSubtitles {
    const val API = "https://api.opensubtitles.com/api/v1"

    /**
     * The search address. Parameters sorted and lower case, as the API asks (it redirects otherwise). An episode is
     * looked up by its series (IMDb id when known, else its name), season and number; a movie by IMDb id or name and year.
     */
    fun searchUrl(ref: VodRef, langs: List<String>, imdbId: String?): String {
        val p = sortedMapOf<String, String>()
        val episode = ref.season > 0 || ref.episode > 0
        val (q, y) = OnlineMeta.cleanTitle(ref.name)
        if (episode) {
            p["type"] = "episode"
            if (ref.season > 0) p["season_number"] = ref.season.toString()
            if (ref.episode > 0) p["episode_number"] = ref.episode.toString()
            if (imdbId != null) p["parent_imdb_id"] = imdbId.removePrefix("tt").trimStart('0') else p["query"] = q.lowercase()
        } else {
            p["type"] = "movie"
            if (imdbId != null) p["imdb_id"] = imdbId.removePrefix("tt").trimStart('0') else {
                p["query"] = q.lowercase()
                (ref.year?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) } ?: y)?.let { p["year"] = it }
            }
        }
        p["languages"] = langs.map { it.lowercase() }.distinct().sorted().joinToString(",")
        return DevApi.base("osub", API) + "/subtitles?" + p.entries.joinToString("&") { (k, v) -> k + "=" + Http.enc(v).replace("%2C", ",") }
    }

    /** The files of a search answer, one per subtitle: languages in the order of [langs], then the most downloaded. */
    fun parseSearch(m: Map<String, Any?>?, langs: List<String>): List<SubHit> {
        val out = ArrayList<SubHit>()
        for (d in (m?.get("data") as? List<*>).orEmpty().mapNotNull { it.asMap() }) {
            val a = d["attributes"].asMap() ?: continue
            val file = (a["files"] as? List<*>)?.firstOrNull().asMap() ?: continue
            val id = (file["file_id"] as? Number)?.toLong() ?: continue
            out += SubHit(id, a.text("language") ?: "", a.text("release") ?: file.text("file_name") ?: "",
                (a["download_count"] as? Number)?.toLong() ?: 0, a["hearing_impaired"] == true)
        }
        val order = langs.map { it.lowercase() }
        fun rank(h: SubHit) = order.indexOf(h.lang.lowercase().substringBefore('-')).let { if (it < 0) order.size else it }
        return out.sortedWith(compareBy<SubHit> { rank(it) }.thenByDescending { it.downloads })
    }

    /** The temporary link of a /download answer; null with the API's message when the quota is used up. */
    fun parseDownload(m: Map<String, Any?>?): Pair<String?, String?> = m?.text("link") to m?.text("message")

    private fun headers(key: String) = mapOf("Api-Key" to key, "User-Agent" to MetaCache.userAgent, "Accept" to "application/json")

    /** Languages asked: the device's, then English. */
    fun languages(): List<String> = (com.thoxy.teluma.player.TrackRules.systemLanguages() + "en").distinct().take(4)

    /** Search (network: off the UI thread). */
    fun search(ref: VodRef): List<SubHit> {
        val key = ApiKeys.openSubtitles
        if (key.isEmpty()) return emptyList()
        val langs = languages()
        val imdb = OnlineMeta.imdbId(ref.season > 0 || ref.episode > 0, ref.name, ref.year)
        return parseSearch(MetaCache.json(searchUrl(ref, langs, imdb), headers(key)), langs)
    }

    /** The file of [hit] on the device (cache/subs), downloaded once (network: off the UI thread). */
    fun download(hit: SubHit): File {
        val dir = File(App.app.cacheDir, "subs").apply { mkdirs() }
        val f = File(dir, "${hit.fileId}.srt")
        if (f.isFile && f.length() > 0) return f
        val key = ApiKeys.openSubtitles
        val c = URL(DevApi.base("osub", API) + "/download").openConnection() as HttpURLConnection
        val (link, msg) = try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 8_000; c.readTimeout = 15_000
            headers(key).forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(Json.write(mapOf("file_id" to hit.fileId, "sub_format" to "srt")).toString().toByteArray()) }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val r = parseDownload(runCatching { Json.parse(body) }.getOrNull().asMap())
            if (code !in 200..299) throw IOException(r.second ?: "HTTP $code")
            r
        } finally { c.disconnect() }
        if (link == null) throw IOException(msg ?: "no link")
        val tmp = File(dir, "${hit.fileId}.part")
        val dl = Http.open(link, readTimeout = 15_000, connectTimeout = 8_000, headers = mapOf("User-Agent" to MetaCache.userAgent))
        try { Http.body(dl).use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } } finally { dl.disconnect() }
        if (!tmp.renameTo(f)) { tmp.copyTo(f, true); tmp.delete() }
        return f
    }
}
