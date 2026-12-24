package com.thoxy.teluma.data

import com.thoxy.teluma.util.Http
import java.net.URI
import java.net.URLDecoder

/**
 * An M3U address that is really an Xtream Codes account: providers hand out
 * `…/get.php?username=U&password=P&type=m3u_plus&output=ts` or `…/playlist/U/P/m3u_plus` links.
 * [parse] reads such a link (pure, unit-tested); [detect] keeps it only when the server's player_api.php
 * accepts the login, so a plain M3U that happens to be served by a get.php stays an M3U.
 */
object XtreamDetect {
    /** [server] keeps the scheme, port and path prefix; [output] is the stream format asked by the link ("ts" / "m3u8"), if any. */
    data class Account(val server: String, val user: String, val pass: String, val output: String?)

    private fun dec(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun query(raw: String?): Map<String, String> =
        raw.orEmpty().split('&').mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else dec(kv.substring(0, i)).lowercase() to dec(kv.substring(i + 1))
        }.toMap()

    /** "ts" or "m3u8" (hls is the same stream format), null for anything else */
    private fun format(o: String?) = when (o?.lowercase()) { "ts", "mpegts" -> "ts"; "m3u8", "hls" -> "m3u8"; else -> null }

    fun parse(url: String): Account? {
        val u = try { URI(url.trim()) } catch (_: Exception) { return null }
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = u.rawAuthority ?: return null
        val path = (u.rawPath ?: "").trimEnd('/')
        val q = query(u.rawQuery)
        val root = "$scheme://$host"
        val segs = path.split('/').filter { it.isNotEmpty() }

        // …/get.php?username=U&password=P (any order, any case for get.php)
        if (segs.lastOrNull()?.equals("get.php", true) == true) {
            val user = q["username"]?.takeIf { it.isNotEmpty() } ?: return null
            val pass = q["password"] ?: return null
            return Account(root + prefix(segs.dropLast(1)), user, pass, format(q["output"]))
        }
        // …/playlist/U/P[/m3u_plus|m3u]
        val pi = segs.indexOfLast { it.equals("playlist", true) }
        if (pi >= 0) {
            val rest = segs.drop(pi + 1)
            if (rest.size == 2 || (rest.size == 3 && rest[2].lowercase().startsWith("m3u"))) {
                return Account(root + prefix(segs.take(pi)), dec(rest[0]), dec(rest[1]), format(q["output"]))
            }
        }
        // …/U/P: two last segments, neither looking like a file (playlist.m3u, list.php…)
        if (segs.size >= 2 && q.isEmpty()) {
            val (a, b) = segs.takeLast(2)
            if ('.' !in a && '.' !in b) return Account(root + prefix(segs.dropLast(2)), dec(a), dec(b), null)
        }
        return null
    }

    private fun readUpTo(s: java.io.InputStream, max: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) { val n = s.read(buf, 0, minOf(buf.size, max - out.size())); if (n < 0) break; out.write(buf, 0, n) }
        return out.toString("UTF-8")
    }

    private fun prefix(segs: List<String>) = if (segs.isEmpty()) "" else "/" + segs.joinToString("/")

    /** A player_api.php reply that is an accepted login: user_info.auth is 1. */
    fun isLogin(json: String): Boolean {
        val info = answer(json)?.get("user_info").obj() ?: return false
        return Json.text(info["auth"])?.trim().let { it == "1" || it == "1.0" || it == "true" }
    }

    private fun answer(json: String): Map<String, Any?>? = try { Json.parse(json.substring(Xtream.jsonStart(json))).obj() } catch (_: Exception) { null }

    /**
     * The login answer of the Xtream account an M3U address names (get.php or /playlist/U/P only: the bare /U/P guess
     * matches too many other addresses), asked of its player_api.php with short timeouts and no retry; null when the
     * address is no such account or the login is refused.
     */
    fun login(url: String): String? {
        if (!url.contains("get.php", true) && !url.contains("/playlist/", true)) return null
        val a = parse(url) ?: return null
        return try {
            val api = "${a.server}/player_api.php?username=${Http.enc(a.user)}&password=${Http.enc(a.pass)}"
            val c = Http.open(api, readTimeout = 6_000, connectTimeout = 4_000)
            val body = try { Http.body(c).use { s -> readUpTo(s, 256 * 1024) } } finally { c.disconnect() }
            body.takeIf { isLogin(it) }
        } catch (_: Exception) { null }
    }

    /** user_info.max_connections of an accepted login answer ([Connections.parse]), null otherwise */
    fun limitOf(json: String): Int? {
        if (!isLogin(json)) return null
        return Connections.parse(answer(json)?.get("user_info").obj()?.get("max_connections"))
    }

    /** the time zone of the panel ([Xtream.serverZone]) in its login answer, null when it does not say */
    fun zoneOf(json: String): String? = answer(json)?.get("server_info").obj()?.let {
        Xtream.serverZone(Json.text(it["timezone"]), Json.text(it["time_now"]), Json.text(it["timestamp_now"])?.toLongOrNull())
    }

    /**
     * [parse] then ask the server, with short timeouts (network: not on the UI thread). null = keep the address as
     * an M3U, whatever went wrong (no account in the link, no answer, HTTP error, not JSON, login refused).
     */
    fun detect(url: String): Account? {
        val a = parse(url) ?: return null
        return try {
            val api = "${a.server}/player_api.php?username=${Http.enc(a.user)}&password=${Http.enc(a.pass)}"
            val c = Http.open(api, readTimeout = 6_000, connectTimeout = 4_000)
            // a login answer is small: a server that streams a whole playlist here is no Xtream API
            val body = try { Http.body(c).use { s -> readUpTo(s, 256 * 1024) } } finally { c.disconnect() }
            if (isLogin(body)) a else null
        } catch (_: Exception) { null }
    }
}
