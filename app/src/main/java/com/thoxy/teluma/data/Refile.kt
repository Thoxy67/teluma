package com.thoxy.teluma.data

import com.thoxy.teluma.feature.link.Slots

/**
 * What the user's rows (favourites, resume points...) become when what they are known by changes: the playlist they are
 * filed under ([owner]), the login inside their addresses ([relogin]), the channels' keys ([renamed]). Pure: tested on
 * the JVM; [Db] applies it.
 */
internal object Refile {
    /** the playlists whose account (or Jellyfin server) the address [url] names */
    fun byAddress(url: String, pls: List<Playlist>): Set<Long> {
        if (Jellyfin.isUrl(url)) return pls.filter { it.isJellyfin && it.id == Jellyfin.parseUrl(url)?.first }.mapTo(HashSet()) { it.id }
        return pls.filter { !it.isJellyfin && Slots.streamOf(it.url, it.user, url, it.pass) }.mapTo(HashSet()) { it.id }
    }

    /**
     * Where a row filed under [now] goes when the playlists [found] hold it: it stays when its own does, when none or
     * several others do.
     */
    fun owner(now: Long, found: Set<Long>, pls: List<Playlist>): Long =
        if (now in found && pls.any { it.id == now }) now else found.singleOrNull() ?: now

    // ---- another login

    /** what a playlist's login changed to: the same account's new password or address, or another account */
    enum class Change { NONE, SAME, OTHER }

    fun change(old: Playlist, now: Playlist): Change {
        val a = Slots.credentials(old.url, old.user, old.pass); val b = Slots.credentials(now.url, now.user, now.pass)
        val host = Slots.normHost(old.url) == Slots.normHost(now.url)
        val login = a?.first == b?.first
        return when {
            host && login -> if (a == b) Change.NONE else Change.SAME
            // a provider moving to another name keeps its accounts; another login on the same server may be a renewed one
            host || login && a != null -> Change.SAME
            else -> Change.OTHER
        }
    }

    /** another login than before (a playlist whose address says none has none) */
    fun otherLogin(old: Playlist, now: Playlist): Boolean = Slots.credentials(old.url, old.user, "")?.first != Slots.credentials(now.url, now.user, "")?.first

    /** the learned limit, time zone and formats are those of a server and a login: neither may change without them */
    fun forgets(old: Playlist, now: Playlist): Boolean = Slots.normHost(old.url) != Slots.normHost(now.url) || otherLogin(old, now)

    /**
     * The stream address [url] of account [old] as account [now] writes it (its login in the path, /user/pass/, or in
     * the query, and its server); null when it is not one of that account.
     */
    fun relogin(url: String, old: Playlist, now: Playlist): String? {
        val (u0, p0) = Slots.credentials(old.url, old.user, old.pass) ?: return null
        val (u1, p1) = Slots.credentials(now.url, now.user, now.pass) ?: return null
        if (u0.isEmpty() || p0.isEmpty() || u1.isEmpty() || p1.isEmpty() || !url.startsWith("http", true) || "://" !in url) return null
        val path = url.substringAfter("://").indexOf('/').let { if (it < 0) return null else url.indexOf("://") + 3 + it }
        var server = url.substring(0, path); var rest = url.substring(path)
        fun forms(s: String) = listOf(s, Xtream.seg(s)).distinct()
        var found = false
        for (u in forms(u0)) for (p in forms(p0)) {
            if (found) break
            val i = rest.indexOf("/$u/$p/")
            if (i >= 0) { rest = rest.substring(0, i) + "/" + Xtream.seg(u1) + "/" + Xtream.seg(p1) + "/" + rest.substring(i + u.length + p.length + 3); found = true; break }
            val q = "username=$u&password=$p"
            if (rest.contains("$q&") || rest.endsWith(q)) { rest = rest.replace(q, "username=" + Xtream.seg(u1) + "&password=" + Xtream.seg(p1)); found = true }
        }
        if (!found) return null
        // the server too, when the streams came from it (some panels serve them from another one, which stays)
        if (Slots.normHost(url) == Slots.normHost(old.url) && Slots.normHost(old.url) != Slots.normHost(now.url))
            server = now.url.trim().let { it.substringBefore("://") + "://" + it.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@') }
        return server + rest
    }

    private val VOD_PATH = Regex("^https?://[^/]+/(movie|series)/[^/]+/[^/]+/(\\d+)(\\.\\w+)?(\\?.*)?$", RegexOption.IGNORE_CASE)

    /** The key a film ("v:<stream id>") or an episode ("e:<address>") of an Xtream account has, from its address; null for another address. */
    fun xtreamKey(url: String): String? = VOD_PATH.find(url)?.let { if (it.groupValues[1].equals("movie", true)) "v:" + it.groupValues[2] else "e:$url" }

    /** The stream number of a film from its address; null for anything else. */
    fun filmNumber(url: String): String? = xtreamKey(url)?.takeIf { it.startsWith("v:") }?.substring(2)

    /** The stream number in the key of an Xtream film ("v:42"); null for another key (an M3U film's holds its address). */
    fun keyNumber(k: String): String? = k.removePrefix("v:").takeIf { k.startsWith("v:") && it.isNotEmpty() && it.all { c -> c in '0'..'9' } }

    /**
     * The address that is the key ("v:<address>") of film [k] of an Xtream account once its list is read as M3U: the
     * new list's own for that number ([films]), else the one stored with it. Null: [k] stays.
     */
    fun m3uAddress(k: String, stored: String?, films: Map<String, String>): String? {
        val n = keyNumber(k) ?: return null
        return films[n] ?: stored?.takeIf { filmNumber(it) == n }
    }

    // ---- another list

    class Chan(val key: String, val name: String, val url: String, val sid: String?)

    private val LIVE_PATH = Regex("^https?://[^/]+/(?:live/)?[^/]+/[^/]+/(\\d+)(?:\\.\\w+)?(?:\\?.*)?$", RegexOption.IGNORE_CASE)

    /** The stream number of a live channel from its address (/live/user/pass/7.ts, or without "live" and ".ts"); null for another. */
    fun liveNumber(url: String): String? = LIVE_PATH.find(url)?.groupValues?.get(1)

    /**
     * The keys of the channels [gone] from a list -> those of the channels [fresh] in it that are the same ones: the
     * same address, the same stream number on the same server (or with the same name), or a name found once on both
     * sides (a list read as M3U is now read as an Xtream account, or a provider renamed or renumbered its channels).
     */
    fun renamed(gone: List<Chan>, fresh: List<Chan>): Map<String, String> {
        val out = HashMap<String, String>(); val taken = HashSet<String>()
        fun pass(id: (Chan) -> String?, ok: (Chan, Chan) -> Boolean = { _, _ -> true }) {
            fun once(l: List<Chan>) = HashMap<String, Chan?>().also { m -> for (c in l) id(c)?.let { k -> m[k] = if (k in m) null else c } }
            val to = once(fresh)
            for ((k, c) in once(gone)) {
                val n = to[k] ?: continue
                if (c != null && c.key !in out && n.key !in taken && ok(c, n)) { out[c.key] = n.key; taken += n.key }
            }
        }
        pass({ it.url.ifEmpty { null } })
        pass({ liveNumber(it.url) ?: it.sid }, { a, b -> Slots.normHost(a.url) == Slots.normHost(b.url) || a.name.equals(b.name, true) })
        pass({ it.name.trim().lowercase().ifEmpty { null } })
        return out
    }

    /**
     * What a channel says of its groups that are [gone], in their order, given those of its groups that are [fresh]: one
     * for one, the last new one for those left over (null: it has no new group).
     */
    fun movedGroups(gone: List<String>, fresh: List<String>): List<Pair<String, String?>> =
        gone.mapIndexed { i, g -> g to (fresh.getOrNull(i) ?: fresh.lastOrNull()) }

    /**
     * Groups gone from a list -> the new group that took their channels. [moved]: for each channel that was in a gone
     * group and is still in the list, its old group and its new one (null: one the list already had). A group follows
     * three quarters of its channels, and only when the new one comes from it alone.
     */
    fun renamedGroups(moved: List<Pair<String, String?>>): Map<String, String> {
        val out = HashMap<String, String>()
        for ((old, l) in moved.groupBy({ it.first }, { it.second })) {
            val (to, n) = l.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value } ?: continue
            if (n * 4 >= l.size * 3) out[old] = to
        }
        val once = out.values.groupingBy { it }.eachCount()
        return out.filterValues { once[it] == 1 }
    }

    /** What an update renamed in a list: channel keys and groups, old -> new. */
    class Renames(val channels: Map<String, String>, val groups: Map<String, String>) {
        val isEmpty get() = channels.isEmpty() && groups.isEmpty()
        /** a stored "c:<channel key>" / "g:<group>" under its new name, null when it has none */
        fun item(k: String): String? = when {
            k.startsWith("c:") -> channels[k.substring(2)]?.let { "c:$it" }
            k.startsWith("g:") -> groups[k.substring(2)]?.let { "g:$it" }
            else -> null
        }
        /** the key of a programme of My list ("p:<channel key>|<start>") under its channel's new key, with that key */
        fun programme(k: String): Pair<String, String>? {
            if (!k.startsWith("p:")) return null
            val i = k.lastIndexOf('|'); if (i < 2) return null
            val ch = channels[k.substring(2, i)] ?: return null
            return Pair("p:" + ch + k.substring(i), ch)
        }
    }
}
