package com.thoxy.teluma.bridge

import com.thoxy.teluma.util.NetLog
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The request log of a debug build ([NetLog], the bridge's `net_log`): each request to a server with its timings
 * (name resolution, connect, TLS handshake, first byte, total), status, bytes, redirects and who asked ("exo g3": the
 * player's gate generation, "mpv 2", else the thread, "(stream)" for media), and the connections open right now with
 * the most streams open at once per server since the log was cleared (an account of one connection must never see two).
 *
 * What HttpURLConnection does not tell is measured around it: the handshake through a socket factory set as the
 * default ([install]); connect only on https (the TLS socket is layered over the connected one); a connection taken
 * again from the pool has neither. mpv's connections are seen from its events (load → file loaded → end).
 */
object NetRecorder : NetLog {
    class Rec(val id: Long, val url: String, val via: String) {
        val t = System.currentTimeMillis()
        val t0 = System.nanoTime()
        val host: String = try { java.net.URI(url).host ?: "" } catch (_: Throwable) { "" }
        @Volatile var dnsMs: Long? = null
        @Volatile var connectMs: Long? = null
        @Volatile var tlsMs: Long? = null
        @Volatile var ttfbMs: Long? = null
        @Volatile var totalMs: Long? = null
        @Volatile var status: Int? = null
        @Volatile var landed: String? = null
        @Volatile var redirects = 0
        @Volatile var bytes = 0L
        @Volatile var error: String? = null
        @Volatile var ended = false
        @Volatile var lastRead = 0L
        /** what else was open to the same server when this one opened */
        @Volatile var beside = 0
        /** a stream (a player's, a relay's, a recording's), not a list, a guide or a panel request: what a provider counts */
        val stream = via.startsWith("exo") || via.startsWith("mpv") || via.endsWith("(stream)")
        fun ms() = (System.nanoTime() - t0) / 1_000_000
    }

    private const val KEEP = 400
    private var seq = 0L
    private val open = LinkedHashMap<Long, Rec>()
    private val done = ArrayDeque<Rec>()
    /** host -> the most connections open at once since [clear] */
    private val peak = HashMap<String, Int>()
    private val byConn = java.util.WeakHashMap<HttpURLConnection, Rec>()
    private val current = ThreadLocal<Rec?>()
    @Volatile private var installed = false

    /** the TLS timing: every HttpsURLConnection made from now on gets a factory that times its handshake */
    fun install() {
        if (installed) return
        installed = true
        try { HttpsURLConnection.setDefaultSSLSocketFactory(Timed(HttpsURLConnection.getDefaultSSLSocketFactory())) } catch (_: Throwable) {}
    }

    override fun begin(url: String, via: String): Any? {
        // the player's request that goes through Http (CompressedDataSource): one request, already logged by its gate
        current.get()?.let { if (!it.ended && it.via.startsWith("exo")) return it }
        val r = synchronized(this) {
            val r = Rec(++seq, url, via)
            open[r.id] = r
            if (r.stream) {
                // the other streams open to that server (the connections of one stream, an HLS playlist beside its segment, are one)
                r.beside = open.values.filter { it.stream && it.host == r.host && it.via != r.via }.map { it.via }.distinct().size
                val n = r.beside + 1
                if (n > (peak[r.host] ?: 0)) peak[r.host] = n
            }
            r
        }
        current.set(r)
        if (r.beside > 0) Events.add("ev.net", 'W', "${r.beside + 1} streams open to ${r.host} (${r.via})", linkedMapOf("id" to r.id))
        return r
    }

    override fun resolved(h: Any?, ms: Long) { (h as? Rec)?.let { if (it.dnsMs == null) it.dnsMs = ms } }

    override fun answered(h: Any?, code: Int, url: String, redirects: Int) {
        val r = h as? Rec ?: return
        if (r.ttfbMs == null) r.ttfbMs = r.ms()
        r.status = code
        if (url.isNotEmpty() && url != r.url) r.landed = url
        if (redirects >= 0) r.redirects = redirects
    }

    override fun bind(h: Any?, c: HttpURLConnection) { (h as? Rec)?.let { synchronized(byConn) { byConn[c] = it } } }
    override fun of(c: HttpURLConnection): Any? = synchronized(byConn) { byConn[c] }

    override fun body(h: Any?, s: InputStream): InputStream {
        val r = h as? Rec ?: return s
        return object : FilterInputStream(s) {
            override fun read(): Int = super.read().also { if (it >= 0) count(r, 1) else end(r) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(r, it.toLong()) else if (it < 0) end(r) }
            override fun close() { try { super.close() } finally { end(r) } }
        }
    }

    private fun count(r: Rec, n: Long) { r.bytes += n; r.lastRead = System.currentTimeMillis() }
    override fun read(h: Any?, n: Int) { (h as? Rec)?.let { count(it, n.toLong()) } }

    override fun end(h: Any?, error: Throwable?) {
        val r = h as? Rec ?: return
        synchronized(this) {
            if (r.ended) return
            r.ended = true
            r.totalMs = r.ms()
            if (error != null) r.error = error.toString().take(160)
            open.remove(r.id)
            done.addLast(r)
            while (done.size > KEEP) done.removeFirst()
        }
        if (current.get() === r) current.remove()
    }

    @Synchronized fun clear() {
        done.clear(); peak.clear()
        for (r in open.values) if (r.stream) peak[r.host] = maxOf(peak[r.host] ?: 0, open.values.filter { it.stream && it.host == r.host }.map { it.via }.distinct().size)
    }

    fun json(r: Rec, reveal: Boolean): Map<String, Any?> = linkedMapOf(
        "id" to r.id, "t" to r.t, "via" to r.via, "url" to Mask.url(r.url, reveal), "landed" to r.landed?.let { Mask.url(it, reveal) },
        "status" to r.status, "dns" to r.dnsMs, "connect" to r.connectMs, "tls" to r.tlsMs, "ttfb" to r.ttfbMs, "total" to r.totalMs,
        "ageMs" to (if (r.ended) null else r.ms()), "bytes" to r.bytes, "redirects" to r.redirects.takeIf { it > 0 },
        "idleMs" to (if (!r.ended && r.lastRead > 0) System.currentTimeMillis() - r.lastRead else null), "beside" to r.beside.takeIf { it > 0 }, "error" to r.error,
    )

    /** the log after request [since] (at most [n], newest last), the open connections, and the peaks per server */
    fun state(since: Long, n: Int, host: String?, reveal: Boolean): Map<String, Any?> = synchronized(this) {
        fun keep(r: Rec) = host == null || r.host.contains(host, true)
        val log = (done + open.values).filter { it.id > since && keep(it) }.sortedBy { it.id }.takeLast(n)
        linkedMapOf(
            "cursor" to seq,
            "open" to open.values.filter { keep(it) }.map { json(it, reveal) },
            "openPerHost" to open.values.groupingBy { it.host }.eachCount(),
            "streamsPerHost" to open.values.filter { it.stream }.groupBy { it.host }.mapValues { (_, l) -> l.map { it.via }.distinct().size },
            "peakPerHost" to peak.filterKeys { host == null || it.contains(host, true) },
            "log" to log.map { json(it, reveal) },
        )
    }

    // ---- the TLS handshake, timed

    private class Timed(private val d: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = d.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = d.supportedCipherSuites
        private fun <T : Socket> watch(s: T, connectedAfterBegin: Boolean): T {
            val r = current.get() ?: return s
            val at = System.nanoTime()
            if (connectedAfterBegin && r.connectMs == null) r.connectMs = ((at - r.t0) / 1_000_000 - (r.dnsMs ?: 0)).coerceAtLeast(0)
            (s as? SSLSocket)?.addHandshakeCompletedListener { if (r.tlsMs == null) r.tlsMs = (System.nanoTime() - at) / 1_000_000 }
            return s
        }
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = watch(d.createSocket(s, host, port, autoClose), true)
        override fun createSocket(host: String, port: Int): Socket = watch(d.createSocket(host, port), false)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = watch(d.createSocket(host, port, local, localPort), false)
        override fun createSocket(host: InetAddress, port: Int): Socket = watch(d.createSocket(host, port), false)
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = watch(d.createSocket(address, port, local, localPort), false)
        override fun createSocket(): Socket = watch(d.createSocket(), false)
    }

    fun register() {
        install()
        Bridge.command("net_log", "requests to servers (lists, guides, streams of ExoPlayer, mpv, relays, recordings): timings dns/connect/tls/ttfb/total ms, status, bytes, " +
            "redirects, who asked (exo g<gate generation>, mpv <load>, thread; (stream) for media); the connections open now and the most streams open at once per server",
            arg("since", "int", "only requests after this cursor"), arg("n", "int", "at most (default 60)"), arg("host", "string", "only this server"),
            arg("open", "bool", "only the open connections"), arg("clear", "bool", "forget the log and restart the peaks (after reading)")) { r ->
            val s = state(r.long("since") ?: 0, r.int("n") ?: 60, r.str("host"), r.reveal)
            if (r.bool("clear") == true) clear()
            if (r.bool("open") == true) linkedMapOf("open" to s["open"], "openPerHost" to s["openPerHost"], "streamsPerHost" to s["streamsPerHost"], "peakPerHost" to s["peakPerHost"]) else s
        }
        Bridge.provide("net", "connections open to servers now, per host, and the most at once since net_log clear", main = false) { _ ->
            synchronized(this) { linkedMapOf("open" to open.values.groupingBy { it.host }.eachCount(), "peak" to HashMap(peak)) }
        }
    }

    private fun arg(name: String, type: String, help: String) = Bridge.arg(name, type, help)
}
