package com.thoxy.teluma.feature.link

import android.content.Context
import android.net.wifi.WifiManager
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.feature.PhoneHttp
import com.thoxy.teluma.feature.PhoneLan
import com.thoxy.teluma.util.LocalNet
import java.io.BufferedInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The local network side of the linked devices: every device announces itself by UDP broadcast ([DISCOVERY_PORT],
 * every 15 s) and runs a small HTTP server:
 * - `POST /m`: a message of the group, sealed with its key (the same messages as through the server, faster at home);
 * - `GET /r/<token>/...`: a channel served again ([RelaySession]);
 * - `GET /p/<token>`: playlists given to a device, once ([gift]);
 * - `POST /join`, `POST /join/wait`: a device of the network joins the group without typing its code (both screens
 *   show the same 6 digits, someone accepts on the member's).
 *
 * Android 17 keeps apps off the local network until the user allows it (ACCESS_LOCAL_NETWORK, [LocalNet]): none of
 * this starts without it; the group then still works through the server and the direct links.
 */
object LinkLan {
    const val DISCOVERY_PORT = 47833
    const val SERVER_PORT = 47834
    private const val ANNOUNCE_MS = 15_000L

    @Volatile private var running = false
    @Volatile private var lastReply = 0L
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null
    private var lock: WifiManager.MulticastLock? = null

    /** A device seen on this network: its id, name, "ip:port", the hint of its group (null: in none) and when. */
    class Nearby(val id: String, val name: String, val addr: String, val group: String?, val at: Long)
    val nearby = ConcurrentHashMap<String, Nearby>()

    val port get() = server?.localPort ?: 0

    /** "ip:port" of this device's server on its network, null when there is none */
    fun address(): String? {
        val s = server ?: return null
        val ip = PhoneLan.address() ?: return null
        return "${ip.hostAddress}:${s.localPort}"
    }

    /** Starts what was not running (the local network allowed); safe to call again. */
    @Synchronized
    fun start() {
        if (running) return
        if (!LocalNet.granted(App.app)) return
        running = true
        val g = ++gen
        try {
            lock = (App.app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("teluma-link")?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {}
        linkThread("link-http") { keepUp("server", g) { serve(g) } }.start()
        linkThread("link-udp") { keepUp("discovery", g) { listen(g) } }.start()
        App.main.removeCallbacks(announcer); App.main.post(announcer)
    }

    /** which [start] the threads work for: those of one that was stopped end, even when another came at once */
    @Volatile private var gen = 0
    private fun live(g: Int) = running && gen == g

    /** Runs [part] again a moment after it ended, until [stop]: a socket the system closed (a Wi-Fi gone, no file handle left) is no end. */
    private fun keepUp(what: String, g: Int, part: () -> Unit) {
        while (live(g)) {
            try { part() } catch (t: Throwable) { LinkLog.i { "local network $what: $t" } }
            if (live(g)) { LinkLog.i { "local network $what ended: again in ${RESTART_MS / 1000} s" }; Thread.sleep(RESTART_MS) }
        }
    }
    private const val RESTART_MS = 3_000L

    /**
     * Stops everything of the local network (the group was left): the server, the discovery, and the multicast lock,
     * which costs a phone its battery. [start] brings it back.
     */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        App.main.removeCallbacks(announcer)
        val s = server; val u = udp
        server = null; udp = null
        // sockets are closed off the thread that asks (the main one)
        linkThread("link-stop") { try { s?.close() } catch (_: Throwable) {}; try { u?.close() } catch (_: Throwable) {} }.start()
        try { lock?.release() } catch (_: Throwable) {}
        lock = null
        nearby.clear()
    }

    /** The devices of our group heard on this network before its keys were there (the app starting): taken as [onAnnounce] does. */
    fun adopt() {
        val now = System.currentTimeMillis()
        for (n in nearby.values) if (now - n.at < Link.ONLINE_MS) onAnnounce(n.id, n.addr, n.group, true)
    }

    private val announcer = object : Runnable {
        override fun run() { announce(); RelayHub.sweep(); dropStalledViewers(); App.main.postDelayed(this, ANNOUNCE_MS) }
    }

    /**
     * A relay viewer's connection, its writes timed: a device that walked out of the Wi-Fi leaves a write blocked until
     * TCP gives up (a quarter of an hour), keeping its thread, one of [MAX_CONNS], and the relay busy for nobody.
     */
    private class Viewer(val so: Socket, private val o: java.io.OutputStream) : java.io.OutputStream() {
        /** when the write under way started (0: none) */
        @Volatile var since = 0L
        override fun write(b: Int) { since = System.currentTimeMillis(); try { o.write(b) } finally { since = 0 } }
        override fun write(b: ByteArray, off: Int, len: Int) { since = System.currentTimeMillis(); try { o.write(b, off, len) } finally { since = 0 } }
        override fun flush() { since = System.currentTimeMillis(); try { o.flush() } finally { since = 0 } }
    }
    private val viewers = ConcurrentHashMap.newKeySet<Viewer>()

    /** viewers whose write has not moved for [STALLED_MS] are cut (their relay may then go idle) */
    private fun dropStalledViewers() {
        val now = System.currentTimeMillis()
        val gone = viewers.filter { it.since != 0L && now - it.since > STALLED_MS }
        if (gone.isNotEmpty()) linkThread("link-cut") { for (v in gone) { LinkLog.i { "relay viewer stalled: cut" }; try { v.so.close() } catch (_: Throwable) {} } }.start()
    }
    private const val STALLED_MS = 20_000L

    /** Says who we are to the network (and the hint of our group, which only its members recognise). */
    fun announce() {
        if (!running || server == null) return
        val msg = Json.write(linkedMapOf("teluma" to 1L, "id" to Link.deviceId, "name" to Link.deviceName, "port" to port.toLong(),
            "g" to Link.keys?.lanHint)).toString().toByteArray(Charsets.UTF_8)
        App.io.execute {
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    for (target in broadcastTargets()) runCatching { s.send(DatagramPacket(msg, msg.size, target, DISCOVERY_PORT)) }
                }
            } catch (_: Throwable) {}
        }
    }

    /** "ip:port" is on the network of one of this device's own IPv4 addresses */
    fun near(addr: String?): Boolean {
        val ip = addr?.substringBeforeLast(':')?.takeIf { Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(it) } ?: return false
        return try {
            val a = InetAddress.getByName(ip)
            a.isSiteLocalAddress && java.net.NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }.flatMap { it.interfaceAddresses }
                .any { it.address is java.net.Inet4Address && it.address != a && sameNet(it.address.address, a.address, it.networkPrefixLength.toInt()) }
        } catch (_: Throwable) { false }
    }

    internal fun sameNet(a: ByteArray, b: ByteArray, bits: Int): Boolean =
        bits in 8..30 && a.size == b.size && (0 until bits).all { ((a[it / 8].toInt() xor b[it / 8].toInt()) shr (7 - it % 8)) and 1 == 0 }

    /** 255.255.255.255 and the broadcast address of each local interface (some routers drop the first) */
    private fun broadcastTargets(): List<InetAddress> {
        val l = arrayListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        try {
            for (ni in java.net.NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { l += it }
            }
        } catch (_: Throwable) {}
        return l.distinct()
    }

    /** devices kept in [nearby] at most, and new or changed ones looked at in a second (anyone on the network can send announces) */
    private const val MAX_NEARBY = 64
    private const val NEWS_PER_S = 20

    private fun listen(g0: Int) {
        val s = DatagramSocket(null)
        try {
            s.reuseAddress = true; s.broadcast = true; s.bind(InetSocketAddress(DISCOVERY_PORT))
            udp = s
            val buf = ByteArray(2048)
            // the second under way, the news in it
            var second = 0L; var news = 0
            while (live(g0) && udp === s) {
                val pk = DatagramPacket(buf, buf.size)
                s.receive(pk)
                if (!PhoneLan.isLan(pk.address)) continue
                val m = runCatching { Json.parse(String(pk.data, 0, pk.length, Charsets.UTF_8)) }.getOrNull() as? Map<*, *> ?: continue
                if (m["teluma"] == null) continue
                val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: continue
                if (id == Link.deviceId) continue
                val port = (m["port"] as? Number)?.toInt() ?: continue
                val addr = "${pk.address.hostAddress}:$port"
                val g = m["g"] as? String
                val now = System.currentTimeMillis()
                val was = nearby[id]
                val n = Nearby(id, (m["name"] as? String).orEmpty().take(40), addr, g, now)
                // the same device says the same every 15 s: the main thread is woken only for what changes something
                val new = isNews(was, n)
                if (new) {
                    if (now / 1000 != second) { second = now / 1000; news = 0 }
                    if (++news > NEWS_PER_S) continue
                }
                if (was == null && nearby.size >= MAX_NEARBY) {
                    nearby.values.removeAll { now - it.at > 60_000 }
                    if (nearby.size >= MAX_NEARBY) continue
                }
                nearby[n.id] = n
                // (one of our group not yet heard on this network is greeted, at each of its announces)
                if (new || g != null && g == Link.keys?.lanHint && Link.peers[id]?.onLan != true) App.main.post { onAnnounce(id, addr, g, new) }
                // a device without a group looks for one to join: the members say so at once (at most every 2 s)
                if (g == null && Link.keys != null && now - lastReply > 2_000) { lastReply = now; announce() }
            }
        } finally { try { s.close() } catch (_: Throwable) {}; if (udp === s) udp = null }
    }

    /** [n] says something [was] (what its device said before, if anything) did not: another address, group or name, or it is back */
    internal fun isNews(was: Nearby?, n: Nearby): Boolean =
        was == null || was.addr != n.addr || was.group != n.group || was.name != n.name || n.at - was.at > 60_000

    /**
     * A device that says it is of our group on this network. A broadcast proves nothing (anyone may repeat the group's
     * hint and the ids it heard): the device only counts as on this network once a sealed message of its own came
     * from that address ([Link.receive]). Here our status (asking for its own) goes straight to the address it gave.
     */
    private fun onAnnounce(id: String, addr: String, g: String?, new: Boolean) {
        val k = Link.keys
        if (k != null && g == k.lanHint && Link.peers[id]?.onLan != true) Link.greet(addr)
        if (new) Link.changed()
    }

    /**
     * One thread per device's address for the messages sent to it: they leave in order (a remote's presses), and a
     * device that went to sleep (2 s of connect timeout per message) delays nobody else's.
     */
    private val posters = ConcurrentHashMap<String, java.util.concurrent.ExecutorService>()

    /**
     * Sends a sealed message to a device's server; [done] (on that thread) true once it answered that it took it (204),
     * false when it could not be reached or refused it: the caller then sends it another way ([Link.sendTo]).
     */
    fun post(addr: String, sealed: ByteArray, done: (Boolean) -> Unit = {}) {
        if (posters.size > 32) posters.entries.removeIf { (k, e) -> if (k != addr) { e.shutdown(); true } else false }
        val ex = posters.getOrPut(addr) { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "link-post").apply { isDaemon = true } } }
        try {
            ex.execute {
                val ok = try {
                    val c = URL("http://$addr/m").openConnection() as HttpURLConnection
                    c.connectTimeout = 2_000; c.readTimeout = 3_000
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setFixedLengthStreamingMode(sealed.size)
                    c.outputStream.use { it.write(sealed) }
                    (c.responseCode == 204).also { c.disconnect() }
                } catch (_: Throwable) { false }
                try { done(ok) } catch (_: Throwable) {}
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { done(false) }
    }

    // ---- the server

    private fun serve(g: Int) {
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(SERVER_PORT)) } }
            catch (_: Throwable) { ServerSocket(0) }
        try {
            if (!live(g)) return
            server = s
            App.main.post { announce(); Link.publish() }
            while (live(g) && server === s) take(s.accept())
        } finally { try { s.close() } catch (_: Throwable) {}; if (server === s) server = null }
    }

    /** A connection: answered on a thread of its own, or refused. */
    private fun take(sock: Socket) {
        // a thread each (a relay's viewer stays for hours); past what a household's devices can open, refused; and
        // a few at a time from one address (one device cannot take every thread)
        val from = sock.inetAddress?.hostAddress ?: ""
        fun over() { conns.decrementAndGet(); perAddr.computeIfPresent(from) { _, n -> (n - 1).takeIf { it > 0 } }; try { sock.close() } catch (_: Throwable) {} }
        val all = conns.incrementAndGet(); val its = perAddr.merge(from, 1, Int::plus) ?: 0
        if (all > MAX_CONNS || its > PER_ADDR) { over(); return }
        // (no thread to be had: this connection is refused, the server goes on)
        try { linkThread("link-conn") { try { handle(sock) } finally { over() } }.start() } catch (t: Throwable) { LinkLog.i { "connection refused: $t" }; over() }
    }

    private val conns = java.util.concurrent.atomic.AtomicInteger()
    private const val MAX_CONNS = 48
    /** connections at once from one address, relay viewers included (HLS asks a few at a time) */
    private val perAddr = ConcurrentHashMap<String, Int>()
    private const val PER_ADDR = 12

    private fun handle(sock: Socket) {
        sock.use { so ->
            try {
                val from = so.inetAddress
                val loop = from.isLoopbackAddress
                // nobody outside the household's network: the router does not forward this port, and this checks it
                if (!loop && !PhoneLan.isLan(from)) return
                // the request itself comes at once (a silent connection holds a thread for nothing)
                so.soTimeout = 5_000
                val inp = BufferedInputStream(so.getInputStream())
                val out = so.getOutputStream()
                val r = PhoneHttp.read(inp) ?: return
                val path = r.path.substringBefore('?')
                when {
                    path.startsWith("/r/") -> {
                        so.soTimeout = 0
                        // a burst of several MB at the join leaves in a few writes; a blocked viewer is seen sooner
                        try { so.sendBufferSize = 512 * 1024 } catch (_: Throwable) {}
                        val token = path.removePrefix("/r/").substringBefore('/')
                        val rest = path.removePrefix("/r/$token/")
                        val v = Viewer(so, out)
                        viewers += v
                        try { RelayHub.serve(token, rest, v, r.method == "HEAD", r.headers["range"]) } finally { viewers -= v }
                    }
                    r.method == "GET" && path.startsWith("/p/") -> give(path.removePrefix("/p/"), out)
                    r.method == "POST" && path == "/m" -> {
                        val k = Link.keys
                        val text = if (k != null) runCatching { LinkCrypto.unseal(k.key, r.body) }.getOrNull() else null
                        if (text != null) App.main.post { Link.receive(text, LinkTransport.From("lan", lan = from.hostAddress)) }
                        reply(out, if (text != null) 204 else 403)
                    }
                    r.method == "GET" && path.startsWith("/j/") -> qrPage(path.removePrefix("/j/"), out)
                    r.method == "POST" && path == "/join" -> joinAsked(r.body, out, from.hostAddress ?: "")
                    r.method == "POST" && path == "/join/open" -> joinOpen(r.body, out, from.hostAddress ?: "")
                    r.method == "POST" && path == "/join/wait" -> joinWait(r.body, out, so)
                    else -> reply(out, 404)
                }
            } catch (_: Throwable) {}
        }
    }

    /** A request that came over a direct link ([Direct]): what is watched, what is given, the orders of that device; nothing else of this server. */
    fun serveDirect(input: java.io.InputStream, out: java.io.OutputStream) {
        try {
            val r = PhoneHttp.read(BufferedInputStream(input)) ?: return
            val path = r.path.substringBefore('?')
            when {
                path.startsWith("/r/") -> {
                    val token = path.removePrefix("/r/").substringBefore('/')
                    RelayHub.serve(token, path.removePrefix("/r/$token/"), out, r.method == "HEAD", r.headers["range"])
                }
                r.method == "GET" && path.startsWith("/p/") -> give(path.removePrefix("/p/"), out)
                // an order of that device, signed and judged like one that came by the server
                r.method == "POST" && path == "/m" -> {
                    val text = Link.keys?.let { k -> runCatching { LinkCrypto.unseal(k.key, r.body) }.getOrNull() }
                    if (text != null) App.main.post { Link.receive(text, LinkTransport.From("direct")) }
                    reply(out, if (text != null) 204 else 403)
                }
                else -> reply(out, 404)
            }
        } catch (_: Throwable) {}
    }

    // ---- what is given to one device, once

    private val gifts = ConcurrentHashMap<String, Pair<ByteArray, Long>>()
    private const val GIFT_MS = 60_000L

    /** [sealed] can be read once, within a minute, at the path returned. */
    fun gift(sealed: ByteArray): String {
        gifts.values.removeIf { LinkClock.since(it.second) > GIFT_MS }
        val t = LinkCrypto.hex(LinkCrypto.randomBytes(16))
        gifts[t] = sealed to LinkClock.now()
        return "/p/$t"
    }

    private fun give(token: String, out: java.io.OutputStream) {
        val b = gifts.remove(token)?.takeIf { LinkClock.since(it.second) <= GIFT_MS }?.first ?: return reply(out, 404)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(b); out.flush()
    }

    /** what another device gives at [url] (not on the main thread) */
    fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4_000; c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            c.inputStream.use { i ->
                val o = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
                while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); if (o.size() > 8 shl 20) throw java.io.IOException("too long") }
                return o.toByteArray()
            }
        } finally { c.disconnect() }
    }

    private fun reply(out: java.io.OutputStream, code: Int, body: String = "") {
        val b = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(b); out.flush()
    }

    // ---- joining by a QR code

    /**
     * The secret of the QR code on screen ("Link a phone or tablet"): the address it holds opens, in the phone's
     * browser, a page with the group's link for the app. Only while the code is shown, never longer than 10 minutes.
     */
    @Volatile private var qrToken: String? = null
    @Volatile private var qrUntil = 0L

    /** The address for the QR code (a new secret each time), null without a server on the network. */
    fun qrUrl(): String? {
        val a = address() ?: return null
        val t = LinkCrypto.hex(LinkCrypto.randomBytes(12))
        qrToken = t; qrUntil = System.currentTimeMillis() + 10 * 60_000
        return "http://$a/j/$t"
    }

    fun qrClosed() { qrToken = null }

    /** What the interface writes on the page: (title, button, the code's line, the get-the-app line) */
    @Volatile var qrTexts: ((String) -> List<String>)? = null

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun qrPage(token: String, out: java.io.OutputStream) {
        val t = qrToken
        val code = Link.code
        if (t == null || token != t || System.currentTimeMillis() > qrUntil || code == null) return reply(out, 404)
        val texts = qrTexts?.invoke(Link.display(code)) ?: return reply(out, 404)
        val name = esc(Link.deviceName)
        val link = "teluma://link/" + Link.display(code) + "?from=" + java.net.URLEncoder.encode(Link.deviceName, "UTF-8")
        // Chrome opens an app from an intent: link tapped; other browsers take the plain teluma: link
        val intent = "intent://link/" + Link.display(code) + "?from=" + java.net.URLEncoder.encode(Link.deviceName, "UTF-8") +
            "#Intent;scheme=teluma;package=com.thoxy.teluma;S.browser_fallback_url=" + java.net.URLEncoder.encode(RELEASES, "UTF-8") + ";end"
        val html = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Teluma</title><style>body{margin:0;background:#131619;color:#e6e8eb;font:16px/1.5 sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
main{max-width:420px;padding:32px 24px;text-align:center}h1{font-size:22px;font-weight:600;margin:0 0 24px}
a.b{display:block;background:#e9ecf1;color:#0e1013;text-decoration:none;font-weight:600;padding:16px;border-radius:28px;margin:0 0 20px}
p{color:#9aa1ab;margin:8px 0}code{color:#e6e8eb;font-size:18px;letter-spacing:1px}a{color:#90caf9}</style></head><body><main>
<h1>${esc(texts[0]).replace("%NAME%", name)}</h1><a class="b" href="${esc(intent)}" onclick="setTimeout(function(){location.href='${esc(link)}'},1500)">${esc(texts[1])}</a>
<p>${esc(texts[2])}</p><p><code>${esc(Link.display(code))}</code></p><p><a href="${esc(RELEASES)}">${esc(texts[3])}</a></p></main></body></html>"""
        // once: the page carries the group's code in clear over the network (a home network: acceptable, but not twice)
        qrToken = null
        val b = html.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(b); out.flush()
    }

    private const val RELEASES = "https://git.thoxy.xyz/thoxy/teluma/releases"

    // ---- joining from the network

    /** A device asking to join, on the member's side: the 6 digits, the key, and the answer once given. */
    private class Asking(val name: String, @Volatile var digits: String, @Volatile var key: ByteArray) {
        @Volatile var answer: Boolean? = null; val lock = Object(); val at = System.currentTimeMillis()
        /** commit-then-reveal: the joining device's commitment, and this member's keys until the reveal */
        var commit: String? = null; var mine: JoinKeys? = null
    }
    private val asking = ConcurrentHashMap<String, Asking>()

    /** Shows "<name> asks to join, digits" with Accept / Refuse (set by the interface, main thread). */
    @Volatile var onJoinAsk: ((name: String, digits: String, answer: (Boolean) -> Unit) -> Unit)? = null
        // the screen the question was on is gone, and the question with it: refused, not left to hold up the next one
        set(v) { field = v; asking.values.forEach { a -> if (a.digits.isNotEmpty()) synchronized(a.lock) { if (a.answer == null) a.answer = false; a.lock.notifyAll() } } }

    /** a question on screen, not answered yet: the next one waits its turn (429), two would cover each other */
    private fun onScreen() = asking.values.any { it.digits.isNotEmpty() && it.answer == null }

    private fun joinAsked(body: ByteArray, out: java.io.OutputStream, fromAddr: String) {
        val m = runCatching { Json.parse(String(body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *>
        val id = m?.get("id") as? String
        val pub = (m?.get("pub") as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        val ask = onJoinAsk
        val commit = (m?.get("commit") as? String)?.takeIf { it.length == 64 }
        if (id == null || (pub == null && commit == null) || Link.code == null || ask == null) return reply(out, 404)
        // one question on screen at a time for each device that asks, and only a few in all: anything on the network
        // can ask, and each asking is a dialog here (keyed by id and address: another device cannot block a real one by its
        // id; one for each address: made-up ids give no more). One that says nothing after its commitment goes sooner
        val now = System.currentTimeMillis()
        asking.values.removeAll { now - it.at > if (it.digits.isEmpty()) 15_000 else 130_000 }
        val slot = "$id@$fromAddr"
        if (asking.keys.any { it.endsWith("@$fromAddr") } || asking.size >= 3 || commit == null && onScreen()) return reply(out, 429)
        val mine = JoinKeys()
        if (commit != null) {
            // its key comes after ours, checked against what it committed to: no digits, no dialog before that
            asking[slot] = Asking((m["name"] as? String).orEmpty().take(40).ifBlank { "?" }, "", ByteArray(0)).also { it.commit = commit; it.mine = mine }
            return reply(out, 200, Json.write(mapOf("pub" to Base64.getEncoder().encodeToString(mine.publicKey), "v" to 2L)).toString())
        }
        pub!!
        val (digits, key) = try { mine.agree(pub) } catch (_: Throwable) { return reply(out, 400) }
        val a = Asking((m["name"] as? String).orEmpty().take(40).ifBlank { "?" }, digits, key)
        asking[slot] = a
        App.main.post { ask(a.name, a.digits) { ok -> synchronized(a.lock) { a.answer = ok; a.lock.notifyAll() } } }
        reply(out, 200, Json.write(mapOf("pub" to Base64.getEncoder().encodeToString(mine.publicKey))).toString())
    }

    /** The joining device reveals the key it committed to: checked, the digits are shown here. */
    private fun joinOpen(body: ByteArray, out: java.io.OutputStream, fromAddr: String) {
        val m = runCatching { Json.parse(String(body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *>
        val id = m?.get("id") as? String ?: return reply(out, 404)
        val a = asking["$id@$fromAddr"] ?: return reply(out, 404)
        val pub = (m["pub"] as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        val nonce = (m["nonce"] as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        val mine = a.mine
        if (pub == null || nonce == null || mine == null || a.commit == null || !Join.verify(a.commit!!, pub, nonce) || a.digits.isNotEmpty()) {
            asking.remove("$id@$fromAddr"); return reply(out, 403)
        }
        val (digits, key) = try { mine.agree(pub, Join.transcript(pub, mine.publicKey)) } catch (_: Throwable) { asking.remove("$id@$fromAddr"); return reply(out, 400) }
        val ask = onJoinAsk
        if (ask == null || onScreen()) { asking.remove("$id@$fromAddr"); return reply(out, if (ask == null) 404 else 429) }
        a.key = key; a.digits = digits
        App.main.post { ask(a.name, a.digits) { ok -> synchronized(a.lock) { a.answer = ok; a.lock.notifyAll() } } }
        reply(out, 200, "{}")
    }

    private fun joinWait(body: ByteArray, out: java.io.OutputStream, so: Socket) {
        val id = (runCatching { Json.parse(String(body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *>)?.get("id") as? String
        val k = "$id@${so.inetAddress?.hostAddress}"
        val a = id?.let { asking[k] }?.takeIf { it.digits.isNotEmpty() } ?: return reply(out, 404)
        so.soTimeout = 0
        val end = System.currentTimeMillis() + 120_000
        synchronized(a.lock) { while (a.answer == null && System.currentTimeMillis() < end) a.lock.wait(1000) }
        asking.remove(k)
        val code = Link.code
        if (a.answer != true || code == null) return reply(out, 403)
        reply(out, 200, Json.write(mapOf("data" to Base64.getEncoder().encodeToString(LinkCrypto.seal(a.key, code)))).toString())
    }

    /**
     * Asks the member at [addr] to let this device in: [digits] gets the 6 digits to compare (main thread), [done] the
     * group's code once accepted, or null (refused, unreachable, two minutes passed).
     */
    fun requestJoin(addr: String, digits: (String) -> Unit, done: (String?) -> Unit) {
        linkThread("link-join") {
            val code = try {
                val mine = JoinKeys()
                val nonce = LinkCrypto.randomBytes(16)
                val b64 = Base64.getEncoder()
                // our key is committed to first; a member of 1.2 does not know that (404): the key as before
                val first = try {
                    postJson("http://$addr/join", mapOf("id" to Link.deviceId, "name" to Link.deviceName, "commit" to Join.commit(mine.publicKey, nonce)), 8_000)
                } catch (_: java.io.IOException) { null }
                val (d, key) = if (first != null && first["v"] == 2L) {
                    val pub = Base64.getDecoder().decode(first["pub"] as String)
                    postJson("http://$addr/join/open", mapOf("id" to Link.deviceId, "pub" to b64.encodeToString(mine.publicKey), "nonce" to b64.encodeToString(nonce)), 8_000)
                    mine.agree(pub, Join.transcript(mine.publicKey, pub))
                } else {
                    val old = postJson("http://$addr/join", mapOf("id" to Link.deviceId, "name" to Link.deviceName, "pub" to b64.encodeToString(mine.publicKey)), 8_000)
                    mine.agree(Base64.getDecoder().decode(old["pub"] as String))
                }
                App.main.post { digits(d) }
                val second = postJson("http://$addr/join/wait", mapOf("id" to Link.deviceId), 130_000)
                Link.parse(LinkCrypto.unseal(key, Base64.getDecoder().decode(second["data"] as String)))
            } catch (_: Throwable) { null }
            App.main.post { done(code) }
        }.start()
    }

    private fun postJson(url: String, body: Map<String, Any?>, timeout: Int): Map<*, *> {
        val b = Json.write(body).toString().toByteArray(Charsets.UTF_8)
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4_000; c.readTimeout = timeout
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setFixedLengthStreamingMode(b.size)
        c.outputStream.use { it.write(b) }
        if (c.responseCode != 200) { c.disconnect(); throw java.io.IOException("HTTP ${c.responseCode}") }
        val text = c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        c.disconnect()
        return Json.parse(text) as Map<*, *>
    }
}
