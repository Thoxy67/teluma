package com.thoxy.teluma.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The address of an MQTT server as the user types it: `wss://host/path`, `mqtts://host:8883` (`ws://` and `mqtt://`
 * without TLS, for a server at home), with `user:password@` when it asks for them. Without a scheme: `mqtts://`.
 */
class MqttAddress private constructor(val scheme: String, val host: String, val port: Int, val path: String, val user: String?, val pass: String?) {
    val web get() = scheme == "wss" || scheme == "ws"
    val tls get() = scheme == "wss" || scheme == "mqtts"
    private val usual get() = port == PORTS[scheme]
    /** the server, for the screens: neither the login nor what is usual */
    val shown get() = host + if (usual) "" else ":$port"
    /** what tells it from another server, whoever logs in ([host] and [port] and where on it) */
    val place get() = "$scheme://$host:$port$path"
    /** the address of the WebSocket: the login goes in the MQTT session, not there */
    val url get() = "$scheme://$host:$port$path"
    /** as typed again: this address, whole */
    val text get() = "$scheme://" + (user?.let { enc(it) + (pass?.let { p -> ":" + enc(p) } ?: "") + "@" } ?: "") + shown + path

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        private val PORTS = mapOf("wss" to 443, "ws" to 80, "mqtts" to 8883, "mqtt" to 1883)

        fun parse(typed: String): MqttAddress? {
            val t = typed.trim().let { if ("://" in it) it else "mqtts://$it" }
            if (t.length > 300) return null
            val u = runCatching { URI(t) }.getOrNull() ?: return null
            val scheme = u.scheme?.lowercase()?.takeIf { it in PORTS } ?: return null
            val host = u.host?.lowercase()?.ifEmpty { null } ?: return null
            if (u.rawQuery != null || u.rawFragment != null || u.port == 0 || u.port > 65535) return null
            val web = scheme.startsWith("ws")
            val path = u.rawPath.orEmpty().let { if (web) it.ifEmpty { "/" } else if (it.isEmpty() || it == "/") "" else return null }
            val login = u.rawUserInfo?.split(':', limit = 2)?.map { dec(it) ?: return null }
            return MqttAddress(scheme, host, if (u.port > 0) u.port else PORTS.getValue(scheme), path, login?.get(0)?.ifEmpty { null }, login?.getOrNull(1))
        }

        private fun dec(s: String) = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrNull()
    }
}

/** The packets of MQTT 5 the device link uses, written and read by hand (no library). */
internal object MqttWire {
    const val CONNACK = 2
    const val PUBLISH = 3
    const val PUBACK = 4
    const val SUBACK = 9
    const val PINGRESP = 13
    const val DISCONNECT = 14
    /** the largest packet taken from a server */
    const val MAX = 1 shl 20

    class Packet(val type: Int, val flags: Int, val body: ByteArray)
    class Message(val topic: String, val data: ByteArray, val retained: Boolean, val qos: Int, val id: Int)

    /** Packets out of a stream cut anywhere (a WebSocket message may hold a part of one, or several). */
    class Reader {
        private var left = ByteArray(0)

        fun feed(data: ByteArray): List<Packet> {
            val b = if (left.isEmpty()) data else left + data
            val out = ArrayList<Packet>()
            var at = 0
            while (true) {
                var len = 0; var shift = 0; var p = at + 1; var whole = false
                while (p < b.size) {
                    val x = b[p++].toInt() and 0xFF
                    len = len or ((x and 0x7F) shl shift); shift += 7
                    if (x and 0x80 == 0) { whole = true; break }
                    if (shift > 21) throw IOException("bad length")
                }
                if (len > MAX) throw IOException("packet too large")
                if (!whole || p + len > b.size) break
                val head = b[at].toInt() and 0xFF
                out += Packet(head ushr 4, head and 0x0F, b.copyOfRange(p, p + len))
                at = p + len
            }
            left = b.copyOfRange(at, b.size)
            return out
        }
    }

    private class Out { val o = ByteArrayOutputStream()
        fun u8(v: Int) = apply { o.write(v) }
        fun u16(v: Int) = u8(v ushr 8 and 0xFF).u8(v and 0xFF)
        fun u32(v: Long) = u16((v ushr 16).toInt() and 0xFFFF).u16(v.toInt() and 0xFFFF)
        fun bin(b: ByteArray) = apply { require(b.size <= 0xFFFF); u16(b.size); o.write(b) }
        fun str(s: String) = bin(s.toByteArray(Charsets.UTF_8))
        fun raw(b: ByteArray) = apply { o.write(b) }
        fun packet(head: Int): ByteArray {
            val body = o.toByteArray(); val r = ByteArrayOutputStream(body.size + 5); r.write(head)
            var n = body.size
            do { var x = n and 0x7F; n = n ushr 7; if (n > 0) x = x or 0x80; r.write(x) } while (n > 0)
            r.write(body); return r.toByteArray()
        }
    }

    /** a session of its own each time (nothing is kept for a client that left) */
    fun connect(client: String, user: String?, pass: String?, keepAliveS: Int): ByteArray =
        Out().str("MQTT").u8(5).u8(0x02 or (if (user != null) 0x80 else 0) or (if (pass != null) 0x40 else 0)).u16(keepAliveS).u8(0)
            .str(client).apply { user?.let { str(it) }; pass?.let { str(it) } }.packet(0x10)

    /** [filter] at QoS 0 (the connection keeps the order and loses nothing while it holds), without this client's own messages */
    fun subscribe(id: Int, filter: String): ByteArray = Out().u16(id).u8(0).str(filter).u8(0x04).packet(0x82)

    /** [id] 0: QoS 0, nobody answers; else QoS 1, the server says it took it. [expiryS]: how long the server may keep it. */
    fun publish(topic: String, data: ByteArray, id: Int, retain: Boolean, expiryS: Long): ByteArray =
        Out().str(topic).apply { if (id > 0) u16(id) }.apply { if (expiryS > 0) u8(5).u8(0x02).u32(expiryS) else u8(0) }.raw(data)
            .packet(0x30 or (if (id > 0) 0x02 else 0) or (if (retain) 0x01 else 0))

    fun puback(id: Int): ByteArray = Out().u16(id).packet(0x40)
    val PING = byteArrayOf(0xC0.toByte(), 0)
    val BYE = byteArrayOf(0xE0.toByte(), 0)

    /** a CONNACK's answer: 0 taken, else why not */
    fun connackReason(p: Packet): Int = if (p.body.size < 2) 0x80 else p.body[1].toInt() and 0xFF

    /** the message acknowledged and the answer (a PUBACK without one: taken) */
    fun ack(p: Packet): Pair<Int, Int>? = if (p.body.size < 2) null else u16(p.body, 0) to (if (p.body.size > 2) p.body[2].toInt() and 0xFF else 0)

    /** a SUBACK's answer for the one filter asked */
    fun subackReason(p: Packet): Int = if (p.body.size < 4) 0x80 else p.body.last().toInt() and 0xFF

    fun message(p: Packet): Message? {
        val b = p.body
        if (b.size < 3) return null
        val n = u16(b, 0); var at = 2 + n
        if (at > b.size) return null
        val topic = String(b, 2, n, Charsets.UTF_8)
        val qos = p.flags ushr 1 and 3
        var id = 0
        if (qos > 0) { if (at + 2 > b.size) return null; id = u16(b, at); at += 2 }
        var len = 0; var shift = 0
        while (true) { if (at >= b.size || shift > 21) return null; val x = b[at++].toInt() and 0xFF; len = len or ((x and 0x7F) shl shift); shift += 7; if (x and 0x80 == 0) break }
        at += len
        if (at > b.size) return null
        return Message(topic, b.copyOfRange(at, b.size), p.flags and 1 == 1, qos, id)
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
}

/** The bytes to a server and back, over a WebSocket or a bare socket. Its [Listener] is called on a thread of its own. */
internal interface BytePipe {
    interface Listener { fun opened(); fun data(b: ByteArray); /** the end, once */ fun closed() }
    fun open()
    /** any thread; false when it is not open */
    fun write(b: ByteArray): Boolean
    fun close()

    companion object {
        fun to(a: MqttAddress, l: Listener): BytePipe = if (a.web) Web(a, l) else Tcp(a, l)
    }

    private class Web(a: MqttAddress, l: Listener) : BytePipe {
        private val ws = WebSocket(a.url, object : WebSocket.Listener {
            override fun opened(ws: WebSocket) = l.opened()
            override fun data(ws: WebSocket, data: ByteArray) = l.data(data)
            override fun closed(ws: WebSocket) = l.closed()
        }, protocol = "mqtt", pings = false)
        override fun open() = ws.connect()
        override fun write(b: ByteArray) = ws.send(b)
        override fun close() = ws.close()
    }

    private class Tcp(private val a: MqttAddress, private val l: Listener) : BytePipe {
        @Volatile private var socket: Socket? = null
        @Volatile private var ready = false
        private val ended = java.util.concurrent.atomic.AtomicBoolean()
        private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mqtt-write").apply { isDaemon = true } }

        override fun open() { Thread({ run() }, "mqtt-read").apply { isDaemon = true }.start() }

        private fun run() {
            try {
                val plain = Socket().also { socket = it }
                plain.connect(InetSocketAddress(a.host, a.port), 10_000); plain.soTimeout = 45_000; plain.tcpNoDelay = true
                val s = if (a.tls) (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, a.host, a.port, true).also {
                    it as SSLSocket
                    // a bare TLS socket does not check whose certificate it gets
                    it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    it.startHandshake()
                } else plain
                socket = s
                if (ended.get()) { s.close(); return }
                ready = true
                l.opened()
                val b = ByteArray(8192); val i = s.getInputStream()
                while (true) { val n = i.read(b); if (n < 0) break; l.data(b.copyOf(n)) }
            } catch (_: Throwable) {
            } finally { end() }
        }

        override fun write(b: ByteArray): Boolean {
            val s = socket
            if (!ready || ended.get() || s == null) return false
            return try { writer.execute { try { s.getOutputStream().run { write(b); flush() } } catch (_: Throwable) { end() } }; true } catch (_: java.util.concurrent.RejectedExecutionException) { false }
        }

        override fun close() { try { writer.execute { end() } } catch (_: java.util.concurrent.RejectedExecutionException) {} }

        private fun end() {
            val first = ended.compareAndSet(false, true)
            try { socket?.close() } catch (_: Throwable) {}
            writer.shutdown()
            if (first) l.closed()
        }
    }
}
