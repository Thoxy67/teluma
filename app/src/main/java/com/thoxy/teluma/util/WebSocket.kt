package com.thoxy.teluma.util

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A WebSocket client (RFC 6455): what the device link needs to speak to an MQTT server, without a
 * library. [connect] starts it on a thread of its own; [listener] hears it open, each message and its end (once).
 * It pings every 20 s: the proxies in front of a server close quiet sockets ([pings] false: what is spoken over
 * it has a ping of its own). [protocol]: the subprotocol asked for.
 */
class WebSocket(private val url: String, private val listener: Listener, private val protocol: String? = null, private val pings: Boolean = true) {
    interface Listener {
        fun opened(ws: WebSocket)
        fun message(ws: WebSocket, text: String) {}
        /** a binary message */
        fun data(ws: WebSocket, data: ByteArray) {}
        /** the end, whatever it was: refused, dropped, or closed by either side */
        fun closed(ws: WebSocket)
    }

    @Volatile private var socket: Socket? = null
    private var out: OutputStream? = null
    private val writeLock = Any()
    @Volatile private var done = false
    private val random = SecureRandom()

    fun connect() { Thread({ run() }, "ws").apply { isDaemon = true }.start() }

    private fun run() {
        try {
            val u = URI(url)
            val tls = u.scheme.equals("wss", true)
            val port = if (u.port > 0) u.port else if (tls) 443 else 80
            val plain = Socket().apply { connect(InetSocketAddress(u.host, port), 10_000); soTimeout = 45_000; tcpNoDelay = true }
            // closed by [end] whatever comes next (a handshake that fails)
            socket = plain
            // a bare TLS socket does not check whose certificate it gets: asked for here, as HTTPS does
            val s = if (tls) (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, u.host, port, true).also {
                it as SSLSocket
                it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.startHandshake()
            } else plain
            socket = s
            if (done) { s.close(); return }
            val o = s.getOutputStream(); out = o
            val inp = BufferedInputStream(s.getInputStream())
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
            val path = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
            o.write(("GET $path HTTP/1.1\r\nHost: ${u.host}${if (u.port > 0) ":${u.port}" else ""}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n${protocol?.let { "Sec-WebSocket-Protocol: $it\r\n" }.orEmpty()}\r\n").toByteArray(Charsets.ISO_8859_1))
            o.flush()
            val status = line(inp) ?: throw java.io.IOException("no answer")
            if (!status.contains(" 101")) throw java.io.IOException(status)
            while (true) { val l = line(inp) ?: throw java.io.IOException("cut"); if (l.isEmpty()) break }
            if (pings) pinger()
            listener.opened(this)
            read(inp)
        } catch (_: Throwable) {
        } finally {
            end()
        }
    }

    private fun line(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw java.io.IOException("line too long")
            sb.append(c.toChar())
        }
    }

    private fun readFully(i: InputStream, b: ByteArray) {
        var at = 0
        while (at < b.size) { val n = i.read(b, at, b.size - at); if (n < 0) throw java.io.EOFException(); at += n }
    }

    private fun read(i: InputStream) {
        val msg = ByteArrayOutputStream()
        var msgText = false
        val head = ByteArray(2)
        while (!done) {
            readFully(i, head)
            val fin = head[0].toInt() and 0x80 != 0
            val op = head[0].toInt() and 0x0F
            var len = (head[1].toInt() and 0x7F).toLong()
            val masked = head[1].toInt() and 0x80 != 0
            if (len == 126L) { val b = ByteArray(2); readFully(i, b); len = ((b[0].toLong() and 0xFF) shl 8) or (b[1].toLong() and 0xFF) }
            else if (len == 127L) { val b = ByteArray(8); readFully(i, b); len = 0; for (x in b) len = (len shl 8) or (x.toLong() and 0xFF) }
            if (len > MAX) throw java.io.IOException("frame too large")
            val mask = if (masked) ByteArray(4).also { readFully(i, it) } else null
            val payload = ByteArray(len.toInt()).also { readFully(i, it) }
            if (mask != null) for (k in payload.indices) payload[k] = (payload[k].toInt() xor mask[k % 4].toInt()).toByte()
            when (op) {
                0x0, 0x1, 0x2 -> {
                    if (op != 0) { msg.reset(); msgText = op == 1 }
                    msg.write(payload)
                    if (msg.size() > MAX) throw java.io.IOException("message too large")
                    if (fin) { if (msgText) listener.message(this, msg.toString("UTF-8")) else listener.data(this, msg.toByteArray()); msg.reset() }
                }
                0x8 -> { frame(0x8, payload); return }
                0x9 -> frame(0xA, payload)
                else -> {}
            }
        }
    }

    private fun pinger() {
        Thread({
            while (!done) {
                try { Thread.sleep(20_000) } catch (_: InterruptedException) { return@Thread }
                if (!done) try { frame(0x9, ByteArray(0)) } catch (_: Throwable) { end() }
            }
        }, "ws-ping").apply { isDaemon = true }.start()
    }

    /**
     * Sends a message, from any thread (the main thread may not touch a socket: the frame is written by a thread
     * of this socket's own); false when the socket is not open (the message is lost).
     */
    fun send(text: String): Boolean = send(0x1, text.toByteArray(Charsets.UTF_8))

    /** the same, a binary message */
    fun send(data: ByteArray): Boolean = send(0x2, data)

    private fun send(op: Int, data: ByteArray): Boolean {
        if (done || out == null) return false
        // the socket may end between the look above and here: its writer then takes nothing more
        try { writer.execute { try { frame(op, data) } catch (_: Throwable) { end() } } } catch (_: java.util.concurrent.RejectedExecutionException) { return false }
        return true
    }

    /** writes the frames sent with [send], in order */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ws-write").apply { isDaemon = true } }

    private fun frame(op: Int, data: ByteArray) {
        val o = out ?: throw java.io.IOException("not open")
        val mask = ByteArray(4).also(random::nextBytes)
        val h = ByteArrayOutputStream(14)
        h.write(0x80 or op)
        when {
            data.size < 126 -> h.write(0x80 or data.size)
            data.size < 65536 -> { h.write(0x80 or 126); h.write(data.size ushr 8); h.write(data.size and 0xFF) }
            else -> { h.write(0x80 or 127); for (k in 7 downTo 0) h.write(((data.size.toLong() ushr (8 * k)) and 0xFF).toInt()) }
        }
        h.write(mask)
        val body = ByteArray(data.size) { (data[it].toInt() xor mask[it % 4].toInt()).toByte() }
        synchronized(writeLock) { o.write(h.toByteArray()); o.write(body); o.flush() }
    }

    fun close() {
        if (done) return
        try { writer.execute { try { frame(0x8, byteArrayOf(0x03, 0xE8.toByte())) } catch (_: Throwable) {}; end() } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun end() {
        val first = synchronized(this) { if (done) false else { done = true; true } }
        try { socket?.close() } catch (_: Throwable) {}
        writer.shutdown()
        if (first) listener.closed(this)
    }

    private companion object { const val MAX = 1L shl 20 }
}
