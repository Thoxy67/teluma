package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.feature.link.Slots

/**
 * The Xtream account behind a plain M3U list (a file, a short link): the list names no login, its streams do
 * (http://server/live/USER/PASS/123.ts). Read in the channels the database holds; only its name
 * among the linked devices is kept (a hash, [com.thoxy.teluma.feature.link.acctOf]), known before any list is loaded.
 */
object StreamLogin {
    class Found(val server: String, val user: String, val pass: String, /** the addresses are a panel's for sure; else (http://host/a/b/12) only its answer tells */ val sure: Boolean = true)

    fun start() { Slots.fromStreams = { pl -> if (bare(pl)) App.prefs.plStr(pl.id, "acct_h").ifEmpty { null } else null } }

    /** a list whose own address names no account */
    private fun bare(pl: Playlist) = pl.type == Playlist.TYPE_M3U && Slots.credentials(pl.url, pl.user, pl.pass)?.second.isNullOrEmpty()

    private val PATH = Regex("^(https?://[^/?#|]+)/(?:live/)?([^/?#|]+)/([^/?#|]+)/\\d+(?:\\.(?:ts|m3u8))?(?:[?|].*)?$", RegexOption.IGNORE_CASE)

    private val SURE = Regex("^https?://[^/?#|]+/live/|/\\d+\\.(?:ts|m3u8)(?:[?|].*)?$", RegexOption.IGNORE_CASE)

    /** the account most of [urls] share; null when they are not a panel's streams, or belong to several accounts */
    internal fun find(urls: List<String>): Found? {
        if (urls.isEmpty()) return null
        val l = urls.mapNotNull { u -> PATH.find(u)?.destructured?.let { (s, a, b) -> Triple(s, a, b) } }
        val (cred, n) = l.groupingBy { it.second to it.third }.eachCount().maxByOrNull { it.value } ?: return null
        // a list put together from several places is no one's account
        if (n * 10 < urls.size * 8) return null
        val server = l.filter { it.second == cred.first && it.third == cred.second }.groupingBy { it.first }.eachCount().maxByOrNull { it.value }!!.key
        fun dec(s: String) = try { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }
        return Found(server, dec(cred.first), dec(cred.second), urls.count { SURE.containsMatchIn(it) } * 2 > urls.size)
    }

    /** Reads the account of [pl] in its channels (database: not on the UI thread). */
    fun learn(pl: Playlist) {
        if (pl.type != Playlist.TYPE_M3U) return
        val urls = App.db.streamSample(pl.id)
        val main = urls.mapNotNull { Servers.origin(it) }.groupingBy { it }.eachCount().maxByOrNull { it.value }
        App.prefs.plPut(pl.id, "srv_st", main?.takeIf { it.value * 2 > urls.size }?.key ?: "")
        if (Servers.of(pl).isNotEmpty()) Servers.load(App.db.playlists())
        if (!bare(pl)) return
        val f = find(urls)
        val h = f?.let(::hash) ?: ""
        // a guess counts once its panel accepted the login ([ask])
        keep(pl, if (f == null || f.sure || h == App.prefs.plStr(pl.id, "acct_h")) h else "")
    }

    private fun hash(f: Found) = com.thoxy.teluma.feature.link.hashed("cred|${f.user}|${f.pass}")
    private fun keep(pl: Playlist, h: String) {
        if (h == App.prefs.plStr(pl.id, "acct_h")) return
        App.prefs.plPut(pl.id, "acct_h", h)
        App.main.post { runCatching { com.thoxy.teluma.feature.link.Link.publish() } }
    }

    /** the login answer of that account's panel, null when it has none */
    fun ask(pl: Playlist): String? {
        if (!bare(pl)) return null
        val f = find(App.db.streamSample(pl.id)) ?: return null
        val e = com.thoxy.teluma.util.Http::enc
        return XtreamDetect.login("${f.server}/get.php?username=${e(f.user)}&password=${e(f.pass)}")?.also { keep(pl, hash(f)) }
    }
}
