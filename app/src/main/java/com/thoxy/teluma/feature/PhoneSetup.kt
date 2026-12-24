package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Stalker
import com.thoxy.teluma.data.XtreamDetect
import com.thoxy.teluma.ui.MainActivity
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/*
 * Phone setup (a Teluma addition, not in the reference): the playlists are added, edited, switched on or off,
 * reordered and deleted from a phone on the same network. The TV shows a QR code with the page's address
 * http://<tv-ip>:<port>/<key>/ while the add-playlist assistant (its first step) or Settings > Playlists > "Manage
 * from your phone" is on screen; the server only runs then.
 *
 * Security: the key is 128 random bits (SecureRandom, base64url) and is the only way in: any request without it
 * gets an empty 404, so nothing is typed on the TV. It changes each time the QR shows and after every validation
 * (the QR on screen follows), so a link that was used stops working. The server is bound to the TV's LAN address,
 * answers private (LAN) clients only, reads small requests (headers and body capped, short timeouts, a few at once)
 * and serves two fixed routes besides the page: no files, no listing.
 *
 * API, under /<key>/:
 *   GET  /                 the page (assets/phone_setup.html, texts of the app injected in its language)
 *   GET  /api/sources      {mode, types, rev, mac, sources: [{id, type, name, url, user, mac, epg, live, vod, enabled, local, counts, ...}]}
 *   POST /api/apply        {rev, reordered, sources: [the whole list wanted, in order]} -> 200 {ok, message, results}
 *                          400/422 {ok: false, message, errors: [{ref, message}]}, 409 stale or busy
 * A source the list leaves out is deleted; a source without "id" is added. Nothing is applied unless every
 * added or changed source passes the same checks as the TV assistant (Xtream detection of M3U links, Stalker
 * handshake, download and parsing). Types are "m3u", "xtream", "stalker" and "jellyfin" (signed in with the user name
 * and password typed on the phone; the page's own section lists them).
 *   POST /api/jf/quick     {url} -> 200 {ok, code, message}: Quick Connect for that Jellyfin server, its code shown on
 *                          the TV too, which finishes the sign-in (libraries, name) in its assistant
 */

/** The secret part of the address. */
object PhoneKey {
    const val BYTES = 16 // 128 bits

    fun generate(rnd: SecureRandom = SecureRandom()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(BYTES).also { rnd.nextBytes(it) })

    /** Constant-time comparison: a wrong key takes as long whatever its first letters are. */
    fun same(given: String?, key: String): Boolean =
        given != null && MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), key.toByteArray(Charsets.UTF_8))
}

/** Only clients of the local network: private IPv4 ranges, link-local, unique local IPv6, loopback. */
object PhoneLan {
    fun isLan(a: InetAddress?): Boolean {
        if (a == null) return false
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        if (a is Inet6Address) {
            val b = a.address
            if ((b[0].toInt() and 0xfe) == 0xfc) return true // fc00::/7
            // ::ffff:a.b.c.d
            if (b.copyOfRange(0, 10).all { it.toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1)
                return isLan(InetAddress.getByAddress(b.copyOfRange(12, 16)))
        }
        return false
    }

    /** The TV's address on the local network (Wi-Fi or Ethernet), null without one. */
    fun address(): Inet4Address? = runCatching {
        // a box on Ethernet and Wi-Fi at once answers on its cable first
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("eth")) 0 else if (it.name.startsWith("wlan")) 1 else 2 }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
    }.getOrNull()
}

class HttpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
class HttpResponse(val code: Int, val type: String = "text/plain; charset=utf-8", val body: ByteArray = ByteArray(0),
                   val headers: Map<String, String> = emptyMap())
class HttpError(val code: Int) : Exception("HTTP $code")

/** A strict little HTTP/1.1 reader and writer: one request per connection, small sizes. */
object PhoneHttp {
    const val MAX_LINE = 4096
    const val MAX_HEADERS = 40
    const val MAX_BODY = 64 * 1024

    private fun line(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else throw HttpError(400)
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > MAX_LINE) throw HttpError(431)
        }
        return sb.toString()
    }

    /** Null when the client closed without a request. */
    fun read(inp: InputStream): HttpRequest? {
        val first = line(inp) ?: return null
        val parts = first.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpError(400)
        val method = parts[0]
        if (method !in setOf("GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS")) throw HttpError(405)
        val target = parts[1]
        if (!target.startsWith("/")) throw HttpError(400)
        val headers = HashMap<String, String>()
        var n = 0
        while (true) {
            val h = line(inp) ?: throw HttpError(400)
            if (h.isEmpty()) break
            if (++n > MAX_HEADERS) throw HttpError(431)
            val i = h.indexOf(':')
            if (i <= 0) throw HttpError(400)
            headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        if (headers.containsKey("transfer-encoding")) throw HttpError(501)
        val len = headers["content-length"]?.let { it.toLongOrNull() ?: throw HttpError(400) } ?: 0L
        if (len < 0) throw HttpError(400)
        if (len > MAX_BODY) throw HttpError(413)
        if (method == "POST" && !headers.containsKey("content-length")) throw HttpError(411)
        val body = ByteArray(len.toInt())
        var got = 0
        while (got < body.size) { val r = inp.read(body, got, body.size - got); if (r < 0) throw HttpError(400); got += r }
        return HttpRequest(method, target, headers, body)
    }

    private fun status(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 302 -> "Found"; 400 -> "Bad Request"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
        409 -> "Conflict"; 411 -> "Length Required"; 413 -> "Payload Too Large"; 422 -> "Unprocessable Entity"
        431 -> "Request Header Fields Too Large"; 501 -> "Not Implemented"; 503 -> "Service Unavailable"; else -> "Error"
    }

    fun write(out: OutputStream, r: HttpResponse, head: Boolean = false) {
        val sb = StringBuilder("HTTP/1.1 ${r.code} ${status(r.code)}\r\n")
        sb.append("Content-Type: ").append(r.type).append("\r\nContent-Length: ").append(r.body.size).append("\r\n")
        // the key is in the address: never cached, never sent on as a referrer, the page reaches nothing but this server
        sb.append("Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
        sb.append("X-Frame-Options: DENY\r\nContent-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; ")
        sb.append("img-src data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (!head) out.write(r.body)
        out.flush()
    }
}

/** What the server does; the Android side is [PhoneSetup], the tests use their own. */
interface PhoneApi {
    fun page(): ByteArray
    fun sources(): Map<String, Any?>
    /** HTTP code and the JSON reply. */
    fun apply(body: Map<String, Any?>): Pair<Int, Map<String, Any?>>
    /** Quick Connect started from the phone for a Jellyfin server ({url}); the TV shows the code and finishes. */
    fun jfQuick(body: Map<String, Any?>): Pair<Int, Map<String, Any?>> = 404 to emptyMap()
}

/** Routes /<key>/..., everything else (wrong or old key, unknown path) is an empty 404. */
class PhoneRouter(private val key: () -> String, private val api: PhoneApi) {
    private val notFound = HttpResponse(404)

    private fun json(code: Int, v: Any?) = HttpResponse(code, "application/json; charset=utf-8", Json.write(v).toString().toByteArray(Charsets.UTF_8))

    fun route(r: HttpRequest): HttpResponse {
        val path = r.path.substringBefore('?').substringBefore('#')
        val segs = path.split('/')
        val k = key()
        if (segs.size < 2 || !PhoneKey.same(segs[1], k)) return notFound
        val rest = path.substring(1 + segs[1].length)
        val get = r.method == "GET" || r.method == "HEAD"
        return when (rest) {
            "" -> if (get) HttpResponse(302, headers = mapOf("Location" to "/$k/")) else notFound
            "/" -> if (get) HttpResponse(200, "text/html; charset=utf-8", api.page()) else HttpResponse(405)
            "/api/sources" -> if (get) json(200, api.sources()) else HttpResponse(405)
            "/api/jf/quick" -> {
                if (r.method != "POST") return HttpResponse(405)
                if (r.headers["content-type"]?.startsWith("application/json") != true) return HttpResponse(400)
                val body = runCatching { Json.parse(String(r.body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *> ?: return HttpResponse(400)
                @Suppress("UNCHECKED_CAST")
                val res = api.jfQuick(body as Map<String, Any?>)
                json(res.first, res.second)
            }
            "/api/apply" -> {
                if (r.method != "POST") return HttpResponse(405)
                if (r.headers["content-type"]?.startsWith("application/json") != true) return HttpResponse(400)
                val body = runCatching { Json.parse(String(r.body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *> ?: return HttpResponse(400)
                @Suppress("UNCHECKED_CAST")
                val res = api.apply(body as Map<String, Any?>)
                val (code, reply) = res
                json(code, reply)
            }
            else -> notFound
        }
    }
}

/** One playlist as the page wants it, checked and completed (fields left empty on the page keep their stored value). */
class PhoneSource(
    val ref: String,
    val id: Long?,
    val type: Int,
    val name: String,
    /** M3U address, Xtream server or Stalker portal */
    val url: String,
    /** Xtream user, Stalker MAC address */
    val user: String,
    /** Xtream password, Stalker options ([Stalker.Options.pack]) */
    val pass: String,
    val epg: String,
    val opts: Int,
    val enabled: Boolean,
    /** Jellyfin: the password typed on the phone, to sign in with; null = the stored sign-in is kept */
    val secret: String? = null,
)

class PhoneParsed(val sources: List<PhoneSource>, val errors: List<Pair<String, String>>, val reordered: Boolean, val rev: String?)

/** Reads and checks the list the page sends (pure: unit-tested). */
object PhoneSources {
    private fun sameServer(a: String, b: String) = a.trim().trimEnd('/').equals(b.trim().trimEnd('/'), true)

    const val MAX_SOURCES = 100
    const val MAX_FIELD = 2048
    const val MAX_NAME = 200
    /** Types the page knows of but this version cannot add yet. */
    val EXTRA_TYPES = emptySet<String>()

    fun typeName(t: Int) = when (t) { Playlist.TYPE_XTREAM -> "xtream"; Playlist.TYPE_STALKER -> "stalker"; Playlist.TYPE_JELLYFIN -> "jellyfin"; else -> "m3u" }
    fun typeOf(s: String?) = when (s) { "m3u" -> Playlist.TYPE_M3U; "xtream" -> Playlist.TYPE_XTREAM; "stalker" -> Playlist.TYPE_STALKER; "jellyfin" -> Playlist.TYPE_JELLYFIN; else -> -1 }

    /** A fingerprint of the stored playlists and their state: the page sends it back, a change on the TV meanwhile is refused. */
    fun rev(list: List<Playlist>, enabled: Set<Long>, primary: Long, order: List<Long>, sort: Int): String {
        val sb = StringBuilder()
        for (p in list.sortedBy { it.id }) sb.append(p.id).append('\u0001').append(p.name).append('\u0001').append(p.type).append('\u0001')
            .append(p.url).append('\u0001').append(p.user).append('\u0001').append(p.pass).append('\u0001').append(p.epg).append('\u0001').append(p.opts).append('\n')
        sb.append(enabled.sorted()).append(primary).append(order).append(sort)
        return MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray(Charsets.UTF_8)).take(9).toByteArray()
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }

    /** "host" -> "http://host"; other schemes than http(s) are refused (null). */
    fun httpUrl(s: String): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        val u = if ("://" in t) t else "http://$t"
        val scheme = u.substringBefore("://").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = u.substringAfter("://").substringBefore('/').substringBefore('?').substringAfter('@')
        if (host.isEmpty() || host.any { it.isWhitespace() }) return null
        return u
    }

    fun isMac(s: String) = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(s)

    fun parse(body: Map<String, Any?>, existing: List<Playlist>, t: (Int) -> String): PhoneParsed {
        val errors = ArrayList<Pair<String, String>>()
        val out = ArrayList<PhoneSource>()
        val raw = body["sources"] as? List<*>
        if (raw == null) return PhoneParsed(emptyList(), listOf("" to t(R.string.wz_failed_sub)), false, null)
        if (raw.size > MAX_SOURCES) return PhoneParsed(emptyList(), listOf("" to t(R.string.ps_err_too_many)), false, null)
        val byId = existing.associateBy { it.id }
        val seen = HashSet<Long>()
        for ((i, item) in raw.withIndex()) {
            @Suppress("UNCHECKED_CAST")
            val m = item as? Map<String, Any?>
            val ref = (m?.get("ref") as? String)?.take(40) ?: "#$i"
            if (m == null) { errors += ref to t(R.string.wz_failed_sub); continue }
            fun f(k: String): String? = when (val v = m[k]) { null -> null; is String -> v; is Long, is Double, is Boolean -> Json.text(v); else -> "" }
            fun field(k: String) = f(k)?.trim().orEmpty()
            fun bool(k: String, def: Boolean) = when (val v = m[k]) { is Boolean -> v; null -> def; else -> Json.text(v) == "true" || Json.text(v) == "1" }
            if (m.values.any { it is String && it.length > MAX_FIELD }) { errors += ref to t(R.string.ps_err_too_long); continue }
            val typeS = m["type"] as? String
            if (typeS in EXTRA_TYPES) { errors += ref to t(R.string.ps_err_soon); continue }
            val type = typeOf(typeS)
            if (type < 0) { errors += ref to t(R.string.ps_err_type); continue }
            val idV = m["id"]
            val id = when (idV) { null -> null; is Long -> idV; is Double -> idV.toLong(); is String -> idV.toLongOrNull(); else -> null }
            val old = id?.let { byId[it] }
            if (idV != null && old == null) { errors += ref to t(R.string.ps_err_stale); continue }
            if (id != null && !seen.add(id)) { errors += ref to t(R.string.ps_err_stale); continue }
            // an M3U address may have become an Xtream account: the page then shows (and sends) it as Xtream
            if (old != null && old.type != type) { errors += ref to t(R.string.ps_err_type); continue }
            val name = field("name").take(MAX_NAME)
            val problems = ArrayList<String>()
            fun need(v: String, label: Int) { if (v.isEmpty()) problems += t(R.string.ps_err_required).format(t(label)) }
            var url = ""; var user = ""; var pass = ""; var secret: String? = null
            var opts = (if (bool("live", true)) Playlist.OPT_LIVE else 0) or (if (bool("vod", true)) Playlist.OPT_VOD else 0)
            when (type) {
                Playlist.TYPE_M3U -> {
                    opts = Playlist.OPT_LIVE or Playlist.OPT_VOD // as in the assistant: an M3U list brings what it has
                    val u = field("url")
                    url = if (old != null && old.url.startsWith("content://") && (u.isEmpty() || u == old.url)) old.url
                        else if (u.isEmpty()) "".also { need(u, R.string.wz_m3u_address) }
                        else httpUrl(u) ?: "".also { problems += t(R.string.ps_err_url).format(t(R.string.wz_m3u_address)) }
                }
                Playlist.TYPE_XTREAM -> {
                    val u = field("url"); need(u, R.string.wz_server)
                    if (u.isNotEmpty()) url = httpUrl(u) ?: "".also { problems += t(R.string.ps_err_url).format(t(R.string.wz_server)) }
                    user = field("user"); need(user, R.string.username)
                    // the password kept on the TV goes to the server it was given for, never to another address
                    pass = f("pass")?.trim()?.takeIf { it.isNotEmpty() } ?: old?.takeIf { sameServer(it.url, url) }?.pass.orEmpty()
                    need(pass, R.string.password)
                }
                Playlist.TYPE_STALKER -> {
                    val u = field("url"); need(u, R.string.wz_server)
                    if (u.isNotEmpty()) url = httpUrl(u) ?: "".also { problems += t(R.string.ps_err_url).format(t(R.string.wz_server)) }
                    val mac = field("mac"); need(mac, R.string.mac_address)
                    user = Stalker.normalizeMac(mac)
                    if (mac.isNotEmpty() && !isMac(user)) problems += t(R.string.ps_err_mac)
                    val o = old?.let { Stalker.Options.unpack(it.pass) }
                    pass = Stalker.Options(field("login"), f("password")?.trim()?.takeIf { it.isNotEmpty() } ?: o?.password?.takeIf { sameServer(old.url, url) }.orEmpty(),
                        field("device_id"), field("device_id2"), field("serial")).pack()
                }
                Playlist.TYPE_JELLYFIN -> {
                    opts = Playlist.OPT_VOD
                    val u = field("url"); need(u, R.string.wz_server)
                    if (u.isNotEmpty()) url = httpUrl(u)?.trimEnd('/') ?: "".also { problems += t(R.string.ps_err_url).format(t(R.string.wz_server)) }
                    user = field("user"); need(user, R.string.username)
                    // the stored sign-in is kept while the account stays the same and no password is typed (an account may have none)
                    val typed = f("pass")?.takeIf { it.isNotEmpty() }
                    pass = old?.pass.orEmpty()
                    secret = typed ?: if (old == null || old.url.trimEnd('/') != url || old.user != user) "" else null
                }
            }
            if (type != Playlist.TYPE_M3U && opts == 0) problems += t(R.string.ps_err_live_vod)
            if (problems.isNotEmpty()) { errors += ref to problems.joinToString("\n"); continue }
            val epg = field("epg").split(' ', '\n', '\t').filter { it.isNotBlank() }.joinToString(" ")
            out += PhoneSource(ref, id, type, name, url, user, pass, if (type != Playlist.TYPE_JELLYFIN && (old != null || type == Playlist.TYPE_M3U)) epg else "", opts,
                bool("enabled", true), secret)
        }
        val rev = body["rev"] as? String
        return PhoneParsed(out, errors, body["reordered"] == true, rev)
    }

    /** The account itself changed (it has to be downloaded and checked again), not only its name or guide. */
    fun loginChanged(old: Playlist, s: PhoneSource) =
        if (old.type == Playlist.TYPE_JELLYFIN) s.secret != null else old.url != s.url || old.user != s.user || old.pass != s.pass || old.opts != s.opts

    /** The guide addresses typed on the TV assistant join the default sources, as there. */
    fun mergeEpg(stored: String, typed: String) =
        (stored.split(' ', '\n') + typed.split(' ', '\n')).map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(" ")
}

/** Accepts connections on the LAN address, a few at a time, each one request. */
class PhoneServer(private val bindTo: InetAddress, private val router: PhoneRouter) {
    private var socket: ServerSocket? = null
    private val slots = Semaphore(4)
    private fun <T> within(seconds: Long, c: Socket, block: () -> T): T {
        val f = clock.schedule({ runCatching { c.close() } }, seconds, TimeUnit.SECONDS)
        try { return block() } finally { f.cancel(false) }
    }

    private companion object {
        /** closes the connection of a client that is too slow: a read has its own timeout, but one byte at a time would hold a slot for ever */
        val clock by lazy { java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "phone-clock").apply { isDaemon = true } } }
    }
    val port get() = socket?.localPort ?: -1

    fun start(ports: List<Int> = (8650..8659).toList()): Boolean {
        val s = ports.firstNotNullOfOrNull { p -> runCatching { ServerSocket(p, 16, bindTo) }.getOrNull() }
            ?: runCatching { ServerSocket(0, 16, bindTo) }.getOrNull() ?: return false
        socket = s
        thread(name = "phone-setup", isDaemon = true) {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                if (!PhoneLan.isLan(c.inetAddress) || !slots.tryAcquire()) { runCatching { c.close() }; continue }
                thread(isDaemon = true) { try { runCatching { c.use { serve(it) } } } finally { slots.release() } }
            }
        }
        return true
    }

    fun stop() { runCatching { socket?.close() }; socket = null }

    private fun serve(c: Socket) {
        c.soTimeout = 10_000 // the request must come quickly; the reply to "apply" may take minutes, that is only writing
        val out = c.getOutputStream()
        val r = try { within(20, c) { PhoneHttp.read(BufferedInputStream(c.getInputStream())) } ?: return } catch (e: HttpError) {
            within(20, c) { PhoneHttp.write(out, HttpResponse(e.code)) }; return
        }
        val resp = try { router.route(r) } catch (_: Throwable) { HttpResponse(503) }
        within(60, c) { PhoneHttp.write(out, resp, head = r.method == "HEAD") }
    }
}

/**
 * The Android side: the server while a QR screen is shown ([start] / [stop]), the page, and the "apply" that
 * goes through the same steps as the TV assistant ([com.thoxy.teluma.ui.WizardScreen]).
 */
object PhoneSetup {
    /** A screen showing the QR code. */
    interface Host {
        val act: MainActivity
        /** the add-playlist assistant: it finishes once a validation leaves at least one playlist */
        val wizard: Boolean
        /** new address (a new key), null without a network address; on the UI thread */
        fun onUrl(url: String?)
        /** a validation started / ended (true: it was applied); on the UI thread */
        fun onBusy(busy: Boolean, applied: Boolean = false) {}
        /** the validation passed its checks: what the playlists it added or changed hold (channels, movies, series); on the UI thread */
        fun onChecked(counts: Triple<Int, Int, Int>) {}
    }

    @Volatile private var host: Host? = null
    private var server: PhoneServer? = null
    @Volatile private var key = PhoneKey.generate()
    private var base = ""
    private val applying = ReentrantLock()
    /** the screen a validation runs for: it keeps the server (and its address) until the validation answered */
    private var applyingFor: Host? = null
    /** [stop] came during that validation: done once it answered */
    private var stopWhenDone = false
    private val rnd = SecureRandom()

    /** Starts the server for [h] (on the UI thread); the address comes through [Host.onUrl]. */
    @Synchronized fun start(h: Host) {
        if (host === h && server != null) { stopWhenDone = false; h.onUrl(url()); return }
        stopServer()
        host = h
        key = PhoneKey.generate(rnd)
        val ip = PhoneLan.address()
        if (ip == null) { h.onUrl(null); return }
        val s = PhoneServer(ip, PhoneRouter({ key }, Api))
        if (!s.start()) { h.onUrl(null); return }
        server = s
        base = "http://${ip.hostAddress}:${s.port}/"
        h.onUrl(url())
    }

    /** Stops the server if [h] started it (the screen was left). */
    @Synchronized fun stop(h: Host) {
        if (host !== h) return
        // the assistant shows its loading step while a validation sent from the phone runs (the code is hidden): the
        // validation still finishes for that screen, and the page keeps its address when the assistant shows the code again
        if (applyingFor === h) { stopWhenDone = true; return }
        host = null
        stopServer()
    }

    private fun stopServer() { server?.stop(); server = null; key = PhoneKey.generate(rnd) }

    private fun url() = base + key + "/"

    /** After a validation: the used link stops working, the QR code changes. */
    @Synchronized private fun newKey() {
        key = PhoneKey.generate(rnd)
        val h = host ?: return
        if (server != null) { val u = url(); App.main.post { if (host === h) h.onUrl(u) } }
    }

    private fun t(id: Int): String = (host?.act ?: App.app).getString(id)
    private fun t(id: Int, vararg a: Any): String = (host?.act ?: App.app).getString(id, *a)

    private fun syncOrder(all: List<Playlist>) = Repo.sortPlaylists(all).map { it.id }

    private fun currentRev(all: List<Playlist> = App.db.playlists()): String {
        val p = App.prefs
        return PhoneSources.rev(all, p.enabledPlaylists, p.playlistId, syncOrder(all), p.playlistSort)
    }

    /** Texts of the page, in the app's language (the strings of the app: they follow its translations). */
    private val PAGE_TEXTS = mapOf(
        "app" to R.string.app_name, "intro" to R.string.ps_web_intro, "playlists" to R.string.playlists_menu,
        "add" to R.string.add_playlist, "type" to R.string.wz_type, "m3u" to R.string.wz_m3u, "xtream" to R.string.xtream,
        "stalker" to R.string.stalker, "jellyfin" to R.string.ps_jellyfin, "name" to R.string.wz_name, "m3uUrl" to R.string.wz_m3u_address,
        "server" to R.string.wz_server, "user" to R.string.username, "pass" to R.string.password, "mac" to R.string.mac_address,
        "deviceId" to R.string.device_id, "serial" to R.string.serial_number, "optional" to R.string.optional, "epg" to R.string.wz_epg_url,
        "live" to R.string.wz_include_live, "vod" to R.string.wz_include_vod, "enabled" to R.string.t_enable_playlist,
        "delete" to R.string.delete, "undo" to R.string.ps_undo, "up" to R.string.ps_up, "down" to R.string.ps_down,
        "validate" to R.string.ps_validate, "checking" to R.string.ps_checking, "done" to R.string.ps_done, "doneWizard" to R.string.ps_done_wizard,
        "rescan" to R.string.ps_rescan, "passKeep" to R.string.ps_pass_keep, "isNew" to R.string.ps_new, "toDelete" to R.string.ps_to_delete,
        "changed" to R.string.ps_changed, "detected" to R.string.ps_detected, "none" to R.string.ps_none, "local" to R.string.ps_local,
        "edit" to R.string.ps_edit, "close" to R.string.ps_close, "failedSome" to R.string.ps_failed_some, "unreachable" to R.string.ps_unreachable,
        "editHint" to R.string.ps_edit_hint, "nothing" to R.string.ps_nothing, "cancel" to android.R.string.cancel,
        "jfQuick" to R.string.jf_phone_quick, "jfNeedServer" to R.string.jf_phone_need_server,
    )

    private object Api : PhoneApi {
        @Volatile private var template: String? = null

        override fun page(): ByteArray {
            val ctx = host?.act ?: App.app
            val html = template ?: ctx.assets.open("phone_setup.html").use { String(it.readBytes(), Charsets.UTF_8) }.also { template = it }
            val r = ctx.resources
            // the sample numbers the page replaces stay in ASCII digits (Arabic would write them ١١١): ROOT formatting
            fun f(id: Int, vararg a: Any) = String.format(java.util.Locale.ROOT, r.getString(id), *a)
            fun pending(n: Int) = String.format(java.util.Locale.ROOT, r.getQuantityText(R.plurals.ps_pending, n).toString(), 111111)
            val texts = PAGE_TEXTS.mapValues { (_, id) -> ctx.getString(id) } +
                mapOf("counts" to f(R.string.t_counts, 111, 222, 333),
                    // a Jellyfin account has no channels: "Movies: 222, series: 333"
                    "countsVod" to f(R.string.wz_movies, 222) + ", " + f(R.string.wz_series, 333).replaceFirstChar { it.lowercase() },
                    "pendingOne" to pending(1), "pendingOther" to pending(2)) +
                // every plural form of the language (Russian, Polish, Arabic... have more than two), by sample number
                mapOf("pendingForms" to listOf(0, 1, 2, 3, 5, 11, 21, 22, 25, 101, 102, 105).associate { "$it" to pending(it) })
            val lang = ctx.resources.configuration.locales[0]?.toLanguageTag()?.takeIf { it.isNotEmpty() && it != "und" } ?: "en"
            // "<" escaped: the texts cannot close the script they sit in
            val json = Json.write(texts).toString().replace("<", "\\u003c")
            // Arabic, Hebrew: the page reads right to left (the TV keeps the reference's left-to-right layout)
            val dir = if (android.text.TextUtils.getLayoutDirectionFromLocale(ctx.resources.configuration.locales[0]) == android.view.View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"
            return html.replace("\"__TEXTS__\"", json).replace("__LANG__", lang.replace(Regex("[^A-Za-z0-9-]"), ""))
                .replace("__DIR__", dir).toByteArray(Charsets.UTF_8)
        }

        override fun sources(): Map<String, Any?> {
            val all = App.db.playlists()
            val on = Repo.activePlaylists(all).map { it.id }.toSet()
            val mac = App.prefs.sv("stalker_mac") ?: Stalker.randomMac().also { App.prefs.setSv("stalker_mac", it) }
            return mapOf(
                "mode" to if (host?.wizard == true) "wizard" else "settings",
                "types" to listOf("m3u", "xtream", "stalker", "jellyfin"),
                "rev" to currentRev(all),
                "mac" to mac,
                "sources" to Repo.sortPlaylists(all).map { p ->
                    val (ch, mv, se) = App.db.counts(p.id)
                    val o = if (p.type == Playlist.TYPE_STALKER) Stalker.Options.unpack(p.pass) else null
                    // passwords stay on the TV: left empty on the page, they are kept
                    mapOf("id" to p.id, "type" to PhoneSources.typeName(p.type), "name" to p.name,
                        "url" to p.url, "local" to p.url.startsWith("content://"),
                        "user" to if (p.type == Playlist.TYPE_XTREAM || p.type == Playlist.TYPE_JELLYFIN) p.user else "",
                        "mac" to if (p.type == Playlist.TYPE_STALKER) p.user else "",
                        "hasPass" to (if (o != null) o.password.isNotEmpty() else p.pass.isNotEmpty() || p.type == Playlist.TYPE_JELLYFIN),
                        "login" to o?.login.orEmpty(), "device_id" to o?.deviceId.orEmpty(), "device_id2" to o?.deviceId2.orEmpty(),
                        "serial" to o?.serial.orEmpty(), "epg" to p.epg, "live" to p.withLive, "vod" to p.withVod,
                        "enabled" to (p.id in on), "counts" to listOf(ch, mv, se))
                })
        }

        override fun apply(body: Map<String, Any?>): Pair<Int, Map<String, Any?>> {
            if (!applying.tryLock()) return 409 to mapOf("ok" to false, "message" to t(R.string.ps_checking))
            try {
                val all = App.db.playlists()
                val parsed = PhoneSources.parse(body, all) { t(it) }
                if (parsed.rev != currentRev(all)) return 409 to mapOf("ok" to false, "message" to t(R.string.ps_err_stale))
                if (parsed.errors.isNotEmpty()) return 400 to fail(parsed.errors)
                val h = synchronized(PhoneSetup) { host.also { applyingFor = it; stopWhenDone = false } }
                try {
                    App.main.post { if (host === h) h?.onBusy(true) }
                    val r = run(parsed, all, h)
                    App.main.post { if (host === h) h?.onBusy(false, r.first == 200) }
                    if (r.first == 200) newKey()
                    return r
                } finally {
                    synchronized(PhoneSetup) { applyingFor = null }
                    // the screen was left meanwhile and did not come back (after the answers posted above): its server stops now
                    App.main.post {
                        synchronized(PhoneSetup) { if (stopWhenDone && applyingFor == null && host === h) { stopWhenDone = false; host = null; stopServer() } }
                    }
                }
            } finally { applying.unlock() }
        }

        override fun jfQuick(body: Map<String, Any?>): Pair<Int, Map<String, Any?>> {
            val url = (body["url"] as? String)?.let { PhoneSources.httpUrl(it) } ?: return 400 to mapOf("ok" to false, "message" to t(R.string.jf_phone_need_server))
            val h = host ?: return 409 to mapOf("ok" to false, "message" to t(R.string.ps_err_stale))
            return try {
                val (server, name, _) = JellyfinSync.probe(url)
                val did = Jellyfin.newDeviceId()
                val q = JellyfinSync.guest(server, did).quickStart()
                App.main.post {
                    if (host !== h) return@post
                    // the add-a-playlist assistant (or the first start) finishes on the guide, as with "Apply"; Settings shows the new list
                    val finish = h.wizard || Repo.playlist == null
                    h.act.push(com.thoxy.teluma.ui.WizardScreen(h.act, first = false, onAdded = if (finish) null else { _ -> h.act.refreshPanels() },
                        jfQuickStart = JellyfinSync.QuickStart(server, name, did, q.code, q.secret)))
                }
                200 to mapOf("ok" to true, "code" to q.code, "message" to t(R.string.jf_phone_quick_code, q.code))
            } catch (e: Throwable) {
                422 to mapOf("ok" to false, "message" to (if (e is Jellyfin.Failure) JellyfinSync.message(e) else e.message ?: t(R.string.wz_failed_sub)))
            }
        }
    }

    private fun fail(errors: List<Pair<String, String>>) = mapOf("ok" to false, "message" to t(R.string.ps_failed_some),
        "errors" to errors.map { mapOf("ref" to it.first, "message" to it.second) })

    /** A source checked on a scratch playlist; [xtream] when its M3U address turned out to be an Xtream account. */
    private class Checked(val src: PhoneSource, val tmp: Playlist, val xtream: XtreamDetect.Account?)

    // the playlists added only to be checked: should the app die meanwhile, the next start removes them ([cleanTrials])
    private val trials get() = App.app.getSharedPreferences("teluma_setup", android.content.Context.MODE_PRIVATE)
    private fun trialIds() = trials.getStringSet("trial", null).orEmpty().toSet()
    // commit: known on disk before the long download starts
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun trial(id: Long): Long { trials.edit().putStringSet("trial", trialIds() + id.toString()).commit(); return id }
    private fun noTrial(id: Long) = trials.edit().putStringSet("trial", trialIds() - id.toString()).apply()
    /** (0: a changed Jellyfin account, which has none) */
    private fun dropTrial(id: Long) { if (id == 0L) return; App.db.deletePlaylist(id); noTrial(id) }

    /** Off the UI thread, once the app has started: the trial playlists of a check that never ended. */
    fun cleanTrials() {
        if (!applying.tryLock()) return
        try {
            val l = trialIds().mapNotNull { it.toLongOrNull() }
            if (l.isEmpty()) return
            l.forEach { dropTrial(it) }
            App.main.post { if (Repo.playlist?.id in l) Repo.load(App.prefs.playlistId) }
        } finally { applying.unlock() }
    }

    /** Repo.sync, waited for (off the UI thread); [from]: the trial playlist whose lists [pl] takes. */
    private fun syncNow(pl: Playlist, from: Long = 0): Throwable? {
        repeat(3) {
            var waited = 0
            while (Repo.busy && waited < 300) { Thread.sleep(500); waited++ }
            var err: Throwable? = null
            val done = CountDownLatch(1)
            App.main.post { Repo.sync(pl, epg = false, from = from) { e -> err = e; done.countDown() } }
            if (!done.await(20, TimeUnit.MINUTES)) return IllegalStateException(t(R.string.wz_failed_sub))
            // another sync started in between: wait for it and try again
            if (err?.message != t(R.string.sync_running)) return err
        }
        return IllegalStateException(t(R.string.sync_running))
    }

    /**
     * The assistant's download step ([com.thoxy.teluma.ui.WizardScreen] load()): the source becomes a scratch
     * playlist that is downloaded; an M3U address that is really an Xtream Codes account is tried as one first
     * and added back as the plain M3U it was when that account loads no channel.
     */
    private fun check(s: PhoneSource, tryXtream: Boolean = true): Pair<Checked?, String?> {
        if (s.type == Playlist.TYPE_JELLYFIN) return checkJellyfin(s)
        val m3u = s.type == Playlist.TYPE_M3U
        val guessed = if (s.url.startsWith("content://")) s.name.ifBlank { s.url.substringAfterLast("%2F").substringAfterLast('/').substringBeforeLast('.') }
            else s.url.substringAfter("://").substringBefore('/').substringBefore('?')
                .let { h -> if (m3u) h.substringAfter('@').substringBefore(':') else h }
        val xt = if (tryXtream && m3u && s.url.startsWith("http", true)) XtreamDetect.detect(s.url) else null
        val defaults = App.prefs.defaultSources.joinToString(" ")
        val id = trial(if (xt != null) App.db.addPlaylist(guessed, Playlist.TYPE_XTREAM, xt.server, xt.user, xt.pass, defaults, s.opts)
            else App.db.addPlaylist(guessed, s.type, s.url, s.user, s.pass, defaults, s.opts))
        // the stream format the link asked for is this account's (the panel may narrow it at login)
        xt?.output?.let { App.prefs.setXtFormat(id, it) }
        val pl = App.db.playlists().first { it.id == id }
        val e = syncNow(pl)
        if (xt == null) {
            if (e != null) { dropTrial(id); return null to (e.message ?: t(R.string.wz_failed_sub)) }
            return Checked(s, App.db.playlists().firstOrNull { it.id == id } ?: pl, null) to null
        }
        if (e == null && App.db.counts(id).first > 0) return Checked(s, App.db.playlists().firstOrNull { it.id == id } ?: pl, xt) to null
        dropTrial(id)
        return check(s, tryXtream = false)
    }

    /** A Jellyfin account typed on the phone: the server checked and signed in to as on the TV, then downloaded. */
    private fun checkJellyfin(s: PhoneSource): Pair<Checked?, String?> {
        val acc = try {
            val (server, name, _) = JellyfinSync.probe(s.url)
            val old = if (s.pass.isNotEmpty()) Jellyfin.Account.unpack(s.pass) else null
            val a = JellyfinSync.guest(server, old?.deviceId?.ifEmpty { null } ?: Jellyfin.newDeviceId()).signIn(s.user, s.secret.orEmpty())
            server to a.copy(serverName = name, skip = old?.skip ?: emptySet(), transcode = old?.transcode ?: false)
        } catch (e: Throwable) {
            val why = if (e is Jellyfin.Failure && e.code == Jellyfin.Failure.AUTH) t(R.string.jf_refused) else if (e is Jellyfin.Failure) JellyfinSync.message(e) else e.message.orEmpty()
            return null to t(R.string.jf_sign_in_failed, why)
        }
        val (server, a) = acc
        val name = "${a.serverName} · ${a.userName}"
        // the account of a playlist that is there: its rows hold the playlist's id and cannot be moved to it from a trial. The
        // server accepted the sign-in, its library is read once, in place
        if (s.id != null) return Checked(s, Playlist(0, name, Playlist.TYPE_JELLYFIN, server, a.userName, a.pack(), "", "", 0, 0, "", Playlist.OPT_VOD), null) to null
        val id = trial(App.db.addPlaylist(name, Playlist.TYPE_JELLYFIN, server, a.userName, a.pack(), "", Playlist.OPT_VOD))
        val pl = App.db.playlists().first { it.id == id }
        val e = syncNow(pl)
        if (e != null) { dropTrial(id); return null to (e.message ?: t(R.string.wz_failed_sub)) }
        return Checked(s, App.db.playlists().firstOrNull { it.id == id } ?: pl, null) to null
    }

    private fun run(parsed: PhoneParsed, all: List<Playlist>, h: Host?): Pair<Int, Map<String, Any?>> {
        val byId = all.associateBy { it.id }
        val checked = ArrayList<Checked>()
        val errors = ArrayList<Pair<String, String>>()
        val loadedBefore = Repo.playlist?.id
        // 1. every new or changed account, checked as the assistant does; nothing is kept unless all of them pass
        for (s in parsed.sources) {
            val old = s.id?.let { byId[it] }
            if (old != null && !PhoneSources.loginChanged(old, s)) continue
            val (c, err) = check(s)
            if (c != null) checked += c else errors += s.ref to err.orEmpty()
        }
        if (errors.isNotEmpty()) {
            for (c in checked) dropTrial(c.tmp.id)
            // a scratch playlist may have been loaded (first start): back to what was shown
            App.main.post { if (Repo.playlist?.id != loadedBefore) Repo.load(App.prefs.playlistId) }
            return 422 to fail(errors)
        }
        // 2. applied: deletions, new playlists (their scratch copy is kept), changed ones (they take the lists of theirs)
        val kept = parsed.sources.mapNotNull { it.id }.toSet()
        for (p in all) if (p.id !in kept) App.db.deletePlaylist(p.id)
        val ids = HashMap<String, Long>()
        val added = ArrayList<Playlist>()
        val results = ArrayList<Map<String, Any?>>()
        for (s in parsed.sources) {
            val c = checked.firstOrNull { it.src === s }
            val old = s.id?.let { byId[it] }
            if (old == null) {
                val pl = c!!.tmp
                pl.name = s.name.ifBlank { pl.name }
                if (s.type == Playlist.TYPE_M3U) pl.epg = PhoneSources.mergeEpg(pl.epg, s.epg)
                App.db.setPlaylistUser(pl)
                noTrial(pl.id)
                ids[s.ref] = pl.id; added += pl
            } else {
                ids[s.ref] = old.id
                if (c != null) {
                    val type = if (c.xtream != null) Playlist.TYPE_XTREAM else old.type
                    App.db.updatePlaylistType(old.id, type)
                    if (c.xtream != null) {
                        App.db.updatePlaylistLogin(old.id, c.xtream.server, c.xtream.user, c.xtream.pass, s.opts)
                        c.xtream.output?.let { App.prefs.setXtFormat(old.id, it) }
                    }
                    // Jellyfin: the account the check signed in
                    else if (old.type == Playlist.TYPE_JELLYFIN) App.db.updatePlaylistLogin(old.id, c.tmp.url, c.tmp.user, c.tmp.pass, c.tmp.opts)
                    else App.db.updatePlaylistLogin(old.id, s.url, s.user, s.pass, s.opts)
                }
                val fresh = App.db.playlists().first { it.id == old.id }
                fresh.name = s.name.ifBlank { old.name }; fresh.epg = s.epg
                App.db.setPlaylistUser(fresh)
                if (c != null) {
                    syncNow(fresh, from = c.tmp.id)?.let { e -> errors += s.ref to (e.message ?: t(R.string.wz_failed_sub)) }
                    dropTrial(c.tmp.id)
                }
            }
        }
        // 3. order, playlists switched on (a new one becomes the one shown, as with the assistant)
        val p = App.prefs
        val order = parsed.sources.mapNotNull { ids[it.ref] }
        if (parsed.reordered) { p.playlistOrder = order; p.playlistSort = 1 }
        else if (p.playlistSort == 1) p.playlistOrder = p.playlistOrder.filter { it in order } + order.filter { it !in p.playlistOrder }
        val on = parsed.sources.filter { it.enabled }.mapNotNull { ids[it.ref] }.ifEmpty { order.take(1) }
        val primary = added.firstOrNull { it.id in on }?.id ?: p.playlistId.takeIf { it in on } ?: on.firstOrNull() ?: -1L
        p.playlistId = primary
        p.enabledPlaylists = on.toSet() - primary
        val now = App.db.playlists()
        for (s in parsed.sources) {
            val id = ids[s.ref] ?: continue
            val pl = now.firstOrNull { it.id == id } ?: continue
            val (ch, mv, se) = App.db.counts(id)
            results += mapOf("ref" to s.ref, "id" to id, "name" to pl.name, "type" to PhoneSources.typeName(pl.type),
                "asked" to PhoneSources.typeName(s.type), "counts" to listOf(ch, mv, se))
        }
        // 4. the TV follows: the assistant shows what was loaded then finishes as with "Apply" (also the first start, when
        // the playlists came through Settings), Settings shows the new list
        val finish = (h?.wizard == true || loadedBefore == null) && now.isNotEmpty()
        val changed = checked.mapNotNull { c -> ids[c.src.ref] }.toSet()
        val total = changed.map { App.db.counts(it) }.fold(Triple(0, 0, 0)) { a, c -> Triple(a.first + c.first, a.second + c.second, a.third + c.third) }
        App.main.post { h?.onChecked(total) }
        // the assistant shows those counts a moment before the guide replaces it
        App.main.postDelayed({
            Repo.load(primary) {
                // the activity on screen now (the one of the host may have been recreated meanwhile)
                val a = MainActivity.current?.takeIf { !it.isDestroyed } ?: h?.act?.takeIf { !it.isDestroyed }
                if (finish || now.isEmpty()) a?.restartUi() else a?.refreshPanels()
                epgOneByOne(added)
            }
        }, if (finish && h?.wizard == true) 1500L else 0L)
        if (errors.isNotEmpty()) return 422 to fail(errors) // only a changed account whose lists could not be put in place
        return 200 to mapOf("ok" to true, "message" to t(if (finish) R.string.ps_done_wizard else R.string.ps_done), "finished" to finish, "results" to results)
    }

    private fun epgOneByOne(l: List<Playlist>) {
        val pl = l.firstOrNull() ?: return
        Repo.syncEpgOnly(pl) { epgOneByOne(l.drop(1)) }
    }
}
