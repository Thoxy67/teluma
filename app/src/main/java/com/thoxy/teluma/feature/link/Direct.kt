package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.feature.PhoneLan
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

/**
 * The direct links to the devices away from home ([UdpLink]): the video of a relay and the playlists go there and
 * nowhere else. The server only introduces the two devices (`dc` → `dcr`: a fresh public key and the addresses each may
 * be reached at, sealed like every message); it carries none of what follows, and when no direct path is found there is
 * no other: the user is told so.
 *
 * The device that watches sees the other's server ([LinkLan]) at a port of its own on 127.0.0.1: what plays a relay of
 * the home network plays this one unchanged. The other side answers `/r/`, `/p/` and `/m` there, nothing else.
 *
 * Addresses: this device's own, the one it is seen at (STUN: the group's server when it answers there, and a public
 * one, which learns an IP address and nothing more), and a port of the home's router ([Upnp]). Main thread, except
 * what is said otherwise.
 */
internal object Direct {
    /** asked who we are seen as, beside the group's own server (port [STUN_PORT] there) */
    private const val STUN = "stun.cloudflare.com"
    private const val STUN_PORT = 3478
    private const val FIND_MS = 12_000L
    /** a link nobody uses is closed after this long */
    private const val IDLE_MS = 60_000L
    private const val AGAIN_MS = 5 * 60_000L

    /** a link this device asked for: [port] on 127.0.0.1 is the other's server */
    private class Out(val link: UdpLink, val door: ServerSocket) { val base get() = "127.0.0.1:${door.localPort}" }
    private val outs = java.util.concurrent.ConcurrentHashMap<String, Out>()
    /** the links the others asked for */
    private val ins = java.util.concurrent.ConcurrentHashMap<String, UdpLink>()
    private val waiting = HashMap<String, ArrayList<(String?) -> Unit>>()
    /** devices no direct path was found to, the last time (what the screens say then) */
    private val failed = HashSet<String>()
    private var gen = 0

    /** no direct path to [id] was found the last time */
    fun failed(id: String) = id in failed

    /** [id] is linked straight to this device, and may be given what goes over a direct link */
    fun linked(id: String) = ins[id]?.let { !it.closed && it.path != null } == true

    /** the address of [id]'s server over a link already made, null: none */
    fun baseOf(id: String): String? = outs[id]?.takeIf { !it.link.closed }?.base

    private val warmed = HashMap<String, Long>()
    /** Makes a link to [peer] ahead of its use (its remote is open here): not again for a while when there is no path. */
    fun warm(peer: Link.Peer) {
        if (peer.onLan || !peer.direct || !peer.online || baseOf(peer.id) != null || peer.id in waiting) return
        if (failed(peer.id) && LinkClock.since(warmed[peer.id] ?: 0L) < AGAIN_MS) return
        warmed[peer.id] = LinkClock.now()
        reach(peer) {}
    }

    /** the device whose server is at [hostPort] here (any thread) */
    fun peerAt(hostPort: String): String? = doors[hostPort]
    /** the ports given here, with their device: also those closed since (what plays there asks that device again) */
    private val doors = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** "127.0.0.1:port", where [peer]'s server answers, or null: no direct path */
    fun reach(peer: Link.Peer, then: (String?) -> Unit) {
        outs[peer.id]?.takeIf { !it.link.closed }?.let { return then(it.base) }
        waiting[peer.id]?.let { it += then; return }
        waiting[peer.id] = arrayListOf(then)
        val g = gen
        val key = Link.keys?.key ?: return done(peer, null)
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return done(peer, null)
        fun fail() { socket.close(); App.main.post { done(peer, null) } }
        linkThread("direct-find", failed = ::fail) {
            val mine = JoinKeys()
            val me = Found(socket)
            App.main.post {
                if (g != gen) return@post fail()
                Link.askDirect(peer, offer(mine, me)) { m ->
                    if (g != gen || m == null) { me.close(); return@askDirect fail() }
                    linkThread("direct-join", failed = { me.close(); fail() }) {
                        val (send, recv) = keys(mine, m, key, asker = true)
                        val link = UdpLink(socket, send, recv, true, addresses(m), onClosed = { me.close(); App.main.post { outs.entries.removeIf { it.value.link.closed } } })
                        link.start()
                        if (!link.await(FIND_MS)) { link.close(); LinkLog.i { "direct to ${peer.name}: no path" }; App.main.post { done(peer, null) }; return@linkThread }
                        LinkLog.i { "direct to ${peer.name}: linked" }
                        val out = Out(link, ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")))
                        App.main.post { if (g != gen) { link.close(); out.door.close(); done(peer, null) } else { if (doors.size > 64) doors.clear(); doors[out.base] = peer.id; outs[peer.id] = out; done(peer, out.base) } }
                        serve(out)
                    }.start()
                }
            }
        }.start()
    }

    private fun done(peer: Link.Peer, base: String?) {
        if (base == null) failed += peer.id else failed -= peer.id
        waiting.remove(peer.id)?.forEach { it(base) }
    }

    /** [peer] asks for a link: this device's addresses are answered, and looked for the other's */
    fun asked(peer: Link.Peer, m: Map<*, *>, answer: (Map<String, Any?>?) -> Unit) {
        val key = Link.keys?.key ?: return answer(null)
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return answer(null)
        val g = gen
        linkThread("direct-find", failed = { socket.close(); App.main.post { answer(null) } }) {
            val mine = JoinKeys()
            val (send, recv) = keys(mine, m, key, asker = false)
            val me = Found(socket)
            val link = UdpLink(socket, send, recv, false, addresses(m), onStream = { s -> LinkLan.serveDirect(s.input, s.output) }, onClosed = { me.close() })
            App.main.post {
                if (g != gen) { me.close(); socket.close(); return@post answer(null) }
                ins.put(peer.id, link)?.close()
                ins.values.removeIf { it.closed }
                link.start()
                answer(offer(mine, me))
            }
        }.start()
    }

    /** the links die with the network they were made on */
    fun networkChanged() = closeAll()

    fun closeAll() {
        gen++
        outs.values.forEach { it.link.close(); runCatching { it.door.close() } }; outs.clear()
        ins.values.forEach { it.close() }; ins.clear()
        failed.clear()
        waiting.values.toList().also { waiting.clear() }.forEach { l -> l.forEach { it(null) } }
    }

    // ---- the introduction

    private fun offer(mine: JoinKeys, me: Found): Map<String, Any?> =
        mapOf("pub" to Base64.getEncoder().encodeToString(mine.publicKey), "ways" to me.list.map { "${it.address.hostAddress!!.substringBefore('%')} ${it.port}" })

    /** the keys of a link, one each way: from two fresh key pairs and the group's key, so that neither alone opens anything */
    private fun keys(mine: JoinKeys, m: Map<*, *>, group: ByteArray, asker: Boolean): Pair<ByteArray, ByteArray> {
        val k = LinkCrypto.labelled("direct", mine.agree(Base64.getDecoder().decode(m["pub"] as String)).second + group)
        val a = LinkCrypto.labelled("direct-a", k); val b = LinkCrypto.labelled("direct-b", k)
        return if (asker) a to b else b to a
    }

    /** the addresses the other device gave: numbers only (nothing is looked up), a port anyone may use */
    fun addresses(m: Map<*, *>): List<InetSocketAddress> = (m["ways"] as? List<*>).orEmpty().take(10).mapNotNull { e ->
        val (ip, port) = (e as? String)?.split(' ')?.takeIf { it.size == 2 } ?: return@mapNotNull null
        val p = port.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return@mapNotNull null
        if (!Regex("[0-9a-fA-F:.]{3,45}").matches(ip) || (':' !in ip && !Regex("\\d+(\\.\\d+){3}").matches(ip))) return@mapNotNull null
        val a = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return@mapNotNull null
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress || a.address.all { it.toInt() == -1 }) null else InetSocketAddress(a, p)
    }

    /** where this device's [socket] may be reached (takes a second or two: not on the main thread) */
    private class Found(socket: DatagramSocket) {
        private var port: Upnp.Port? = null
        val list: List<InetSocketAddress>

        init {
            val here = ArrayList<InetSocketAddress>()
            runCatching {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) if (!a.isLinkLocalAddress && !a.isLoopbackAddress) here += InetSocketAddress(a, socket.localPort)
                }
            }
            val asking = Thread { port = Upnp.open(socket.localPort) }.apply { isDaemon = true; start() }
            // (a server of the user's own is asked alone when it answers: whoever runs their own may trust no other)
            val own = Link.server.host
            val seen = (if (Link.serverText.isNotEmpty()) stun(socket, listOf(own), rounds = 2) else emptyList())
                .ifEmpty { stun(socket, if (Link.serverText.isNotEmpty()) listOf(STUN) else listOf(own, STUN)) }
            asking.join(3_000)
            // the addresses of the Internet first: only so many are tried
            list = (seen + listOfNotNull(port?.at) + here.sortedBy { PhoneLan.isLan(it.address) }).distinct().take(10)
            LinkLog.i { "direct: ${seen.size} address(es) seen, router port ${port != null}, ${here.size} here" }
        }

        fun close() { val p = port ?: return; port = null; linkThread("direct-port") { p.close() }.start() }
    }

    /** the addresses [socket] is seen at by [servers] (RFC 8489, a binding request) */
    fun stun(socket: DatagramSocket, servers: List<String>, at: Int = STUN_PORT, rounds: Int = 5): List<InetSocketAddress> {
        val to = servers.distinct().mapNotNull { h -> runCatching { InetAddress.getAllByName(h).firstOrNull { it is java.net.Inet4Address } }.getOrNull()?.let { InetSocketAddress(it, at) } }
        if (to.isEmpty()) return emptyList()
        val ask = ByteArray(20).also { it[1] = 1; it[4] = 0x21; it[5] = 0x12; it[6] = 0xA4.toByte(); it[7] = 0x42; LinkCrypto.randomBytes(12).copyInto(it, 8) }
        val seen = LinkedHashSet<InetSocketAddress>(); val answered = HashSet<Any>()
        val p = DatagramPacket(ByteArray(1500), 1500)
        socket.soTimeout = 100
        for (round in 0 until rounds) {
            for (s in to) if (s.address !in answered) runCatching { socket.send(DatagramPacket(ask, ask.size, s)) }
            val end = System.nanoTime() + 350_000_000L
            while (System.nanoTime() < end && answered.size < to.size) {
                p.length = 1500
                try { socket.receive(p) } catch (_: java.io.IOException) { continue }
                stunAnswer(p.data, p.length, ask)?.let { seen += it; answered += p.address }
            }
            // one is enough once the others had their time
            if (answered.size == to.size || seen.isNotEmpty() && round >= 1) break
        }
        return seen.toList()
    }

    /** the address in the answer to [ask], null when it is not one */
    fun stunAnswer(b: ByteArray, len: Int, ask: ByteArray): InetSocketAddress? {
        if (len < 20 || b[0].toInt() != 1 || b[1].toInt() != 1 || (4 until 20).any { b[it] != ask[it] }) return null
        fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        var i = 20
        while (i + 4 <= len) {
            val n = u16(i + 2)
            if (i + 4 + n > len) return null
            if (u16(i) == 0x0020 && n >= 8) {
                val size = if (b[i + 5].toInt() == 1) 4 else 16
                if (n < 4 + size) return null
                return InetSocketAddress(InetAddress.getByAddress(ByteArray(size) { k -> (b[i + 8 + k].toInt() xor ask[4 + k].toInt()).toByte() }), u16(i + 6) xor 0x2112)
            }
            i += 4 + (n + 3) / 4 * 4
        }
        return null
    }

    // ---- the other's server, at a port here

    private fun serve(out: Out) {
        out.door.soTimeout = 2_000
        var used = LinkClock.now()
        try {
            while (!out.link.closed) {
                val c = try { out.door.accept() } catch (_: java.net.SocketTimeoutException) {
                    if (out.link.busy) used = LinkClock.now() else if (LinkClock.since(used) > IDLE_MS) break
                    continue
                }
                used = LinkClock.now()
                val s = try { out.link.open() } catch (_: java.io.IOException) { c.close(); break }
                linkThread("direct-up", failed = { s.close(); shut(c) }) { copy(c.getInputStream(), s.output, false); s.close() }.start()
                linkThread("direct-down", failed = { s.close(); shut(c) }) { copy(s.input, c.getOutputStream(), true); s.close(); shut(c) }.start()
            }
        } catch (_: java.io.IOException) {} finally { out.link.close(); runCatching { out.door.close() }; App.main.post { Link.onDirectLost?.invoke(out.base) } }
    }

    private fun shut(c: Socket) { try { c.close() } catch (_: java.io.IOException) {} }

    private fun copy(from: java.io.InputStream, to: java.io.OutputStream, flush: Boolean) {
        val b = ByteArray(64 * 1024)
        while (true) { val n = from.read(b); if (n < 0) return; to.write(b, 0, n); if (flush) to.flush() }
    }
}
