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
 * - `POST /m`: a message of the group, sealed with its key (the same messages as through Nostr, faster at home);
 * - `GET /r/<token>/...`: a channel served again ([RelaySession]);
 * - `POST /join`, `POST /join/wait`: a device of the network joins the group without typing its code (both screens
 *   show the same 6 digits, someone accepts on the member's).
 *
 * Android 17 keeps apps off the local network until the user allows it (ACCESS_LOCAL_NETWORK, [LocalNet]): none of
 * this starts without it; the group then still works through Nostr, without the relay.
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
        try {
            lock = (App.app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("teluma-link")?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {}
        Thread({ serve() }, "link-http").apply { isDaemon = true }.start()
        Thread({ listen() }, "link-udp").apply { isDaemon = true }.start()
        App.main.removeCallbacks(announcer); App.main.post(announcer)
    }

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
        Thread({ try { s?.close() } catch (_: Throwable) {}; try { u?.close() } catch (_: Throwable) {} }, "link-stop").apply { isDaemon = true }.start()
        try { lock?.release() } catch (_: Throwable) {}
        lock = null
        nearby.clear()
    }

    /** The devices of our group heard on this network before its keys were there (the app starting): taken as [onAnnounce] does. */
    fun adopt() {
        val now = System.currentTimeMillis()
        for (n in nearby.values) if (now - n.at < Link.ONLINE_MS) onAnnounce(n.id, n.addr, n.group, n.name, n.at)
    }

    private val announcer = object : Runnable {
        override fun run() { announce(); RelayHub.sweep(); App.main.postDelayed(this, ANNOUNCE_MS) }
    }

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

    private fun listen() {
        var mine: DatagramSocket? = null
        try {
            val s = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(DISCOVERY_PORT)) }
            udp = s; mine = s
            val buf = ByteArray(2048)
            while (running && udp === s) {
                val pk = DatagramPacket(buf, buf.size)
                s.receive(pk)
                if (!PhoneLan.isLan(pk.address)) continue
                val m = runCatching { Json.parse(String(pk.data, 0, pk.length, Charsets.UTF_8)) }.getOrNull() as? Map<*, *> ?: continue
                if (m["teluma"] == null) continue
                val id = m["id"] as? String ?: continue
                if (id == Link.deviceId) continue
                val port = (m["port"] as? Number)?.toInt() ?: continue
                val addr = "${pk.address.hostAddress}:$port"
                val g = m["g"] as? String
                nearby[id] = Nearby(id, (m["name"] as? String).orEmpty().take(40), addr, g, System.currentTimeMillis())
                App.main.post { onAnnounce(id, addr, g, (m["name"] as? String).orEmpty().take(40), System.currentTimeMillis()) }
                // a device without a group looks for one to join: the members say so at once (at most every 2 s)
                if (g == null && Link.keys != null && System.currentTimeMillis() - lastReply > 2_000) { lastReply = System.currentTimeMillis(); announce() }
            }
        } catch (_: Throwable) {
        } finally { mine?.close(); if (udp === mine) udp = null }
    }

    /** A device of our group on this network: its address, and our status for it if it is new to us. */
    private fun onAnnounce(id: String, addr: String, g: String?, name: String, at: Long) {
        val k = Link.keys
        if (k != null && g == k.lanHint) {
            val fresh = !Link.peers.containsKey(id) || Link.peers[id]?.onLan != true
            val peer = Link.peers.getOrPut(id) { Link.Peer(id).also { it.name = name } }
            peer.lan = addr; peer.lanSeen = at
            // a way to it that needs no relay: our status goes to it, and its own is asked for
            if (fresh) { announce(); Link.wayUp() }
        }
        Link.changed()
    }

    /** Sends a sealed message to a device's server; lost if it cannot be reached (Nostr carries it too). */
    /** one thread for the messages sent: they leave in order (a remote's presses) */
    private val poster = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "link-post").apply { isDaemon = true } }

    fun post(addr: String, sealed: ByteArray) = poster.execute {
        try {
            val c = URL("http://$addr/m").openConnection() as HttpURLConnection
            c.connectTimeout = 2_000; c.readTimeout = 3_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(sealed.size)
            c.outputStream.use { it.write(sealed) }
            c.responseCode; c.disconnect()
        } catch (_: Throwable) {}
    }

    // ---- the server

    private fun serve() {
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(SERVER_PORT)) } }
            catch (_: Throwable) { try { ServerSocket(0) } catch (_: Throwable) { running = false; return } }
        if (!running) { try { s.close() } catch (_: Throwable) {}; return }
        server = s
        App.main.post { announce(); Link.publish() }
        while (running && server === s) {
            val sock = try { s.accept() } catch (_: Throwable) { break }
            // a thread each (a relay's viewer stays for hours); past what a household's devices can open, refused
            if (conns.incrementAndGet() > MAX_CONNS) { conns.decrementAndGet(); try { sock.close() } catch (_: Throwable) {}; continue }
            Thread({ try { handle(sock) } finally { conns.decrementAndGet() } }, "link-conn").apply { isDaemon = true }.start()
        }
        try { s.close() } catch (_: Throwable) {}
    }

    private val conns = java.util.concurrent.atomic.AtomicInteger()
    private const val MAX_CONNS = 48

    private fun handle(sock: Socket) {
        sock.use { so ->
            try {
                val from = so.inetAddress
                val loop = from.isLoopbackAddress
                // nobody outside the household's network: the router does not forward this port, and this checks it
                if (!loop && !PhoneLan.isLan(from)) return
                so.soTimeout = 15_000
                val inp = BufferedInputStream(so.getInputStream())
                val out = so.getOutputStream()
                val r = PhoneHttp.read(inp) ?: return
                val path = r.path.substringBefore('?')
                when {
                    path.startsWith("/r/") -> {
                        so.soTimeout = 0
                        val token = path.removePrefix("/r/").substringBefore('/')
                        val rest = path.removePrefix("/r/$token/")
                        RelayHub.serve(token, rest, out, r.method == "HEAD", r.headers["range"])
                    }
                    r.method == "POST" && path == "/m" -> {
                        val k = Link.keys
                        val text = if (k != null) runCatching { LinkCrypto.unseal(k.key, r.body) }.getOrNull() else null
                        if (text != null) App.main.post { Link.receive(text, from.hostAddress) }
                        reply(out, if (text != null) 204 else 403)
                    }
                    r.method == "GET" && path.startsWith("/j/") -> qrPage(path.removePrefix("/j/"), out)
                    r.method == "POST" && path == "/join" -> joinAsked(r.body, out)
                    r.method == "POST" && path == "/join/wait" -> joinWait(r.body, out, so)
                    else -> reply(out, 404)
                }
            } catch (_: Throwable) {}
        }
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
        val b = html.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(b); out.flush()
    }

    private const val RELEASES = "https://git.thoxy.xyz/thoxy/teluma/releases"

    // ---- joining from the network

    /** A device asking to join, on the member's side: the 6 digits, the key, and the answer once given. */
    private class Asking(val name: String, val digits: String, val key: ByteArray) { @Volatile var answer: Boolean? = null; val lock = Object(); val at = System.currentTimeMillis() }
    private val asking = ConcurrentHashMap<String, Asking>()

    /** Shows "<name> asks to join, digits" with Accept / Refuse (set by the interface, main thread). */
    @Volatile var onJoinAsk: ((name: String, digits: String, answer: (Boolean) -> Unit) -> Unit)? = null

    private fun joinAsked(body: ByteArray, out: java.io.OutputStream) {
        val m = runCatching { Json.parse(String(body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *>
        val id = m?.get("id") as? String
        val pub = (m?.get("pub") as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        val ask = onJoinAsk
        if (id == null || pub == null || Link.code == null || ask == null) return reply(out, 404)
        // one question on screen at a time for each device that asks, and only a few in all: anything on the network
        // can ask, and each asking is a dialog here
        val now = System.currentTimeMillis()
        asking.values.removeAll { now - it.at > 130_000 }
        if (asking.containsKey(id) || asking.size >= 3) return reply(out, 429)
        val mine = JoinKeys()
        val (digits, key) = try { mine.agree(pub) } catch (_: Throwable) { return reply(out, 400) }
        val a = Asking((m["name"] as? String).orEmpty().take(40).ifBlank { "?" }, digits, key)
        asking[id] = a
        App.main.post { ask(a.name, a.digits) { ok -> synchronized(a.lock) { a.answer = ok; a.lock.notifyAll() } } }
        reply(out, 200, Json.write(mapOf("pub" to Base64.getEncoder().encodeToString(mine.publicKey))).toString())
    }

    private fun joinWait(body: ByteArray, out: java.io.OutputStream, so: Socket) {
        val id = (runCatching { Json.parse(String(body, Charsets.UTF_8)) }.getOrNull() as? Map<*, *>)?.get("id") as? String
        val a = id?.let { asking[it] } ?: return reply(out, 404)
        so.soTimeout = 0
        val end = System.currentTimeMillis() + 120_000
        synchronized(a.lock) { while (a.answer == null && System.currentTimeMillis() < end) a.lock.wait(1000) }
        asking.remove(id)
        val code = Link.code
        if (a.answer != true || code == null) return reply(out, 403)
        reply(out, 200, Json.write(mapOf("data" to Base64.getEncoder().encodeToString(LinkCrypto.seal(a.key, code)))).toString())
    }

    /**
     * Asks the member at [addr] to let this device in: [digits] gets the 6 digits to compare (main thread), [done] the
     * group's code once accepted, or null (refused, unreachable, two minutes passed).
     */
    fun requestJoin(addr: String, digits: (String) -> Unit, done: (String?) -> Unit) {
        Thread({
            val code = try {
                val mine = JoinKeys()
                val first = postJson("http://$addr/join", mapOf("id" to Link.deviceId, "name" to Link.deviceName, "pub" to Base64.getEncoder().encodeToString(mine.publicKey)), 8_000)
                val pub = Base64.getDecoder().decode(first["pub"] as String)
                val (d, key) = mine.agree(pub)
                App.main.post { digits(d) }
                val second = postJson("http://$addr/join/wait", mapOf("id" to Link.deviceId), 130_000)
                Link.parse(LinkCrypto.unseal(key, Base64.getDecoder().decode(second["data"] as String)))
            } catch (_: Throwable) { null }
            App.main.post { done(code) }
        }, "link-join").apply { isDaemon = true }.start()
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
