package com.thoxy.teluma.data

import com.thoxy.teluma.App
import com.thoxy.teluma.util.Http

/**
 * Backup server addresses of a playlist (Teluma addition): a provider hands out several names for one server, and the
 * one in use may stop answering. What the database keeps never changes (favourites, resume points and the account's
 * streams stay those of the playlist's own address): the server is only swapped as an address is opened ([now]).
 */
object Servers {
    /** the server of a playlist's addresses (scheme://host:port) -> the one that takes its place now */
    @Volatile private var live: Map<String, String> = emptyMap()
    /** the servers that have others behind them -> playlist */
    @Volatile private var watched: Map<String, Watched> = emptyMap()
    private class Watched(val id: Long, val main: String, val others: List<String>, val probe: String) { @Volatile var checkedAt = 0L }
    /** set while a server is tried: its address is taken as it is */
    private val trying = ThreadLocal<Boolean>()
    private const val AGAIN_MS = 20_000L

    /** scheme://host[:port] of [url], in lower case, without the port its scheme takes anyway; null when it is no web address */
    internal fun origin(url: String): String? {
        val i = url.indexOf("://")
        if (i <= 0) return null
        val scheme = url.substring(0, i).lowercase()
        if (scheme != "http" && scheme != "https") return null
        var end = url.length
        for (k in i + 3 until url.length) if (url[k] == '/' || url[k] == '?' || url[k] == '#' || url[k] == '|') { end = k; break }
        val host = url.substring(i + 3, end).substringAfterLast('@').lowercase()
        if (host.isEmpty()) return null
        return "$scheme://" + host.removeSuffix(if (scheme == "http") ":80" else ":443")
    }

    /** [url] with its server swapped as [map] says; the rest (path, login, headers) untouched */
    internal fun swap(url: String, map: Map<String, String>): String {
        val to = map[origin(url) ?: return url] ?: return url
        val from = url.indexOf("://") + 3
        var end = url.length
        for (k in from until url.length) if (url[k] == '/' || url[k] == '?' || url[k] == '#' || url[k] == '|') { end = k; break }
        return to + url.substring(end)
    }

    /** the servers typed by the user, one per line or separated by spaces or commas; an address without its scheme takes [main]'s */
    internal fun parse(text: String, main: String): List<String> = text.split(' ', '\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        .mapNotNull { origin(if ("://" in it) it else (if (main.startsWith("https")) "https://" else "http://") + it) }.distinct().filter { it != origin(main) }

    fun may(pl: Playlist) = (pl.type == Playlist.TYPE_XTREAM || pl.type == Playlist.TYPE_M3U) && origin(baseOf(pl)) != null
    private fun baseOf(pl: Playlist) = pl.xtream?.base ?: pl.url
    fun of(pl: Playlist): List<String> = if (may(pl)) parse(App.prefs.plStr(pl.id, "srv"), baseOf(pl)) else emptyList()
    /** the backup in use, null on the playlist's own server */
    fun inUse(pl: Playlist): String? = origin(baseOf(pl))?.let { live[it] }

    fun set(pl: Playlist, text: String) {
        App.prefs.plPut(pl.id, "srv", parse(text, baseOf(pl)).joinToString("\n"))
        load(App.db.playlists())
    }

    /** What the settings say of [lists]; a server that was put in place stays there while it is still one of them. */
    fun load(lists: List<Playlist>) {
        val w = HashMap<String, Watched>(); val l = HashMap<String, String>()
        for (pl in lists) {
            val others = of(pl).ifEmpty { continue }
            val main = origin(baseOf(pl)) ?: continue
            val a = XtreamDetect.parse(pl.url)?.takeIf { pl.type == Playlist.TYPE_M3U && ("get.php" in pl.url || "/playlist/" in pl.url) }
            val x = pl.xtream
            val path = when {
                x != null -> x.loginUrl
                a != null -> "${a.server}/player_api.php?username=${Http.enc(a.user)}&password=${Http.enc(a.pass)}"
                else -> main
            }
            val it = Watched(pl.id, main, others, path)
            w[main] = it
            App.prefs.plStr(pl.id, "srv_at").takeIf { s -> s in others }?.let { s -> l[main] = s }
            // the streams of an M3U list may be on another name than the list itself
            App.prefs.plStr(pl.id, "srv_st").takeIf { s -> s.isNotEmpty() && s != main && s !in others }?.let { s -> w[s] = it; l[main]?.let { to -> l[s] = to } }
        }
        watched = w; live = l
    }

    /** [url] as it is opened now */
    fun now(url: String): String = live.let { if (it.isEmpty() || trying.get() == true) url else swap(url, it) }

    fun watches(url: String): Boolean = watched.let { it.isNotEmpty() && trying.get() != true && origin(url) in it }

    /**
     * [url] could not be reached where [now] sent it ([at]): the servers are tried in order, the playlist's own first.
     * True when another one than [at] took its place (network: never on the UI thread).
     */
    fun failed(url: String, at: String): Boolean {
        if (trying.get() == true) return false
        val w = watched[origin(url) ?: return false] ?: return false
        return synchronized(w) {
            // another request found out meanwhile
            if (now(url) != at) true
            else if (System.nanoTime() / 1_000_000 - w.checkedAt < AGAIN_MS && w.checkedAt != 0L) false
            else { pick(w); now(url) != at }
        }
    }

    /** At an update of the playlist: back to its own server as soon as it answers. */
    fun refresh(pl: Playlist) {
        val w = watched.values.firstOrNull { it.id == pl.id } ?: return
        synchronized(w) { if (live[w.main] != null) pick(w) }
    }

    private fun pick(w: Watched) {
        val to = choose(listOf(w.main) + w.others) { answers(swap(w.probe, mapOf(w.main to it))) }
        w.checkedAt = System.nanoTime() / 1_000_000
        // none answers: the network is away, or the provider is down altogether; nothing changes
        if (to == null) return
        val froms = watched.filterValues { it === w }.keys
        synchronized(this) { live = if (to == w.main) live - froms else live + froms.associateWith { to } }
        App.prefs.plPut(w.id, "srv_at", if (to == w.main) "" else to)
        com.thoxy.teluma.feature.Journal.add("server", "playlist ${w.id}: ${if (to == w.main) "its own server" else "backup server " + (w.others.indexOf(to) + 1)}")
    }

    internal fun choose(all: List<String>, answers: (String) -> Boolean): String? = all.firstOrNull(answers)

    /** A panel answers with its own words; any other server with anything but an error of its own. */
    private fun answers(url: String): Boolean {
        trying.set(true)
        try {
            val c = Http.open(url, readTimeout = 6_000, connectTimeout = 4_000)
            return try {
                if ("player_api.php" !in url) true
                else Http.body(c).use { s -> val b = ByteArray(64 * 1024); var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; "user_info" in String(b, 0, n) }
            } finally { c.disconnect() }
        } catch (e: Http.Status) { return e.code < 500 && "player_api.php" !in url } catch (_: Exception) { return false } finally { trying.remove() }
    }
}
