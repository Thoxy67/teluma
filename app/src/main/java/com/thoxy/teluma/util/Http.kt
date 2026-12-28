package com.thoxy.teluma.util

import android.net.Uri
import com.thoxy.teluma.App
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

object Http {
    const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"

    /**
     * The user agent of the requests made on this thread: the one of the playlist being updated while [syncing] runs,
     * else the one of the playlist on screen ([uaFor]).
     */
    fun ua(): String = ctx.get()?.ua ?: uaFor(com.thoxy.teluma.data.Repo.playlist)

    /** Playlist user agent, else the one of a MAG box for a Stalker portal, else the general one, else a browser one. */
    fun uaFor(pl: com.thoxy.teluma.data.Playlist?): String =
        pl?.let { App.prefs.plStr(it.id, "ua") }?.ifBlank { null }
            ?: com.thoxy.teluma.data.Stalker.MAG_UA.takeIf { pl?.type == com.thoxy.teluma.data.Playlist.TYPE_STALKER }
            ?: App.prefs.userAgent.ifBlank { DEFAULT_UA }

    /** What the requests of one thread use while a playlist or a guide is downloaded: its user agent, retries. */
    private class Ctx(val ua: String, val retries: Int)
    private val ctx = ThreadLocal<Ctx?>()

    /**
     * Runs [block] (a playlist or guide update, on its own thread) with the user agent [ua] of the playlist that is
     * updated, whatever playlist is on screen, and with [retries] more attempts for every request that cannot connect,
     * times out or gets a 5xx / 429 answer (1 s, then 3 s, then 6 s apart).
     */
    fun <T> syncing(ua: String, retries: Int = 2, block: () -> T): T {
        val old = ctx.get()
        ctx.set(Ctx(ua, retries))
        try { return block() } finally { ctx.set(old) }
    }

    /** Whether the requests of this thread are already tried again by [open] (inside [syncing]): callers then do not add their own retry. */
    fun retrying(): Boolean = (ctx.get()?.retries ?: 0) > 0

    /** Waits between two attempts of a request (tests make it instant). */
    @Volatile var sleeper: (Long) -> Unit = { Thread.sleep(it) }
    private val backoffMs = longArrayOf(1_000, 3_000, 6_000)

    /** Answers worth asking again: the server is overloaded or restarting, not refusing. */
    fun retryable(code: Int) = code == 429 || code == 502 || code == 503 || code == 504 || code == 500 || code == 520 || code == 521 || code == 522 || code == 524

    /**
     * What Teluma's own requests accept: every response compression a server may offer, decoded by [body].
     * Setting the header turns off the transparent gzip of Android's HttpURLConnection, which would otherwise
     * ask for gzip alone and drop Content-Encoding and Content-Length from the response.
     */
    const val ACCEPT_ENCODING = "zstd, br, gzip, deflate"

    /**
     * An HTTP error status, kept so that callers (the player's loaders) can tell a 404 from a broken link.
     * [retryAfterS]: the server's Retry-After in seconds, when it gave one as a number.
     */
    class Status(val code: Int, val url: String, val retryAfterS: Long? = null) : IOException("HTTP $code")

    /**
     * How long to wait before the next attempt after [e] at [attempt] (0-based); null: not asked again. A 429 asked the
     * client to slow down: its Retry-After is honoured up to 30 s (asked longer: not retried), else the longest step,
     * never the first second, which would only add to the load of a server that asked for less.
     */
    internal fun retryDelay(e: IOException, attempt: Int): Long? {
        if (e is Status && e.code == 429) return when (val s = e.retryAfterS) {
            null -> backoffMs.last()
            in 0L..30L -> s * 1000L
            else -> null
        }
        return backoffMs[attempt.coerceAtMost(backoffMs.size - 1)]
    }

    /**
     * GET with redirects followed across http/https (HttpURLConnection refuses that on its own). [compressed] asks
     * for a compressed response (lists, guides, JSON, images); media (video streams and segments) asks for none,
     * where compression is of no use and some servers get it wrong. Read the body with [body].
     */
    fun open(url: String, readTimeout: Int = 60_000, headers: Map<String, String>? = null, connectTimeout: Int = 15_000, compressed: Boolean = true,
             /** told the address the answer came from, after the redirects (what its relative addresses are read against) */
             landed: ((String) -> Unit)? = null,
             /** told each connection before it connects: what cuts it from another thread needs it (an exception gives up) */
             made: ((HttpURLConnection) -> Unit)? = null): HttpURLConnection {
        val tries = (ctx.get()?.retries ?: 0).coerceAtLeast(0)
        var attempt = 0
        while (true) {
            // (a playlist's backup server may take the place of the one in the address)
            val at = com.thoxy.teluma.data.Servers.now(url)
            try { return openOnce(at, readTimeout, headers, connectTimeout, compressed, landed, made) } catch (e: IOException) {
                if ((connectFailed(e) || e is java.net.UnknownHostException) && com.thoxy.teluma.data.Servers.failed(url, at)) continue
                val again = when (e) {
                    is Status -> retryable(e.code)
                    is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.NoRouteToHostException,
                    is java.net.UnknownHostException, is java.net.SocketException -> true
                    else -> false
                }
                if (!again || attempt >= tries) throw e
                sleeper(retryDelay(e, attempt) ?: throw e)
                attempt++
            }
        }
    }

    private val SECRET_HEADERS = setOf("authorization", "cookie", "proxy-authorization", "x-emby-authorization", "x-emby-token")

    /**
     * The headers a redirect from [from] to [to] takes on: all of them on the same server (host and port); to another one, or from
     * https down to http, never the credentials (a portal's MAC cookie and token, a list's Authorization).
     */
    internal fun keptAcross(from: String, to: String, headers: Map<String, String>?): Map<String, String>? {
        if (headers == null) return null
        val a = try { URL(from) } catch (_: Exception) { return headers }
        val b = try { URL(to) } catch (_: Exception) { return headers }
        // another port is another server; the same host going from http to its https port (80 to 443, Jellyfin's 8096 to 8920) is not
        val port = a.port.takeIf { it != -1 } ?: a.defaultPort
        val port2 = b.port.takeIf { it != -1 } ?: b.defaultPort
        val same = a.host.equals(b.host, true) && !(a.protocol == "https" && b.protocol == "http") &&
            (port == port2 || a.protocol == "http" && b.protocol == "https")
        return if (same) headers else headers.filterKeys { it.lowercase() !in SECRET_HEADERS }
    }

    private fun openOnce(url: String, readTimeout: Int, headers0: Map<String, String>?, connectTimeout: Int, compressed: Boolean, landed: ((String) -> Unit)?,
                         made: ((HttpURLConnection) -> Unit)?): HttpURLConnection {
        val h = netLog.begin(url, Thread.currentThread().name + if (compressed) "" else " (stream)")
        try { return openHops(h, url, readTimeout, headers0, connectTimeout, compressed, landed, made) } catch (e: Throwable) { netLog.end(h, e); throw e }
    }

    /** No connection could be made at all (refused, no route, connect timeout), as opposed to a server that answered badly. */
    internal fun connectFailed(e: IOException): Boolean = e is java.net.ConnectException || e is java.net.NoRouteToHostException ||
        e is java.net.SocketTimeoutException && e.message?.contains("connect", true) == true

    private fun openHops(h: Any?, url: String, readTimeout: Int, headers0: Map<String, String>?, connectTimeout: Int, compressed: Boolean, landed: ((String) -> Unit)?,
                         made: ((HttpURLConnection) -> Unit)?): HttpURLConnection {
        var u = url
        var headers = headers0
        var hops = 0
        repeat(6) {
            // IPv4 first on a name with both kinds of address (a broken IPv6 route would cost the whole timeout)
            val t0 = System.nanoTime()
            val t = Ipv4First.target(u, connectTimeout)
            if (hops == 0) netLog.resolved(h, (System.nanoTime() - t0) / 1_000_000)
            fun connect(t: Ipv4First.Target): HttpURLConnection {
                // an address or a redirect to something else (rtsp, ftp, file): refused, not followed
                val c = URL(t.url).takeIf { it.protocol.equals("http", true) || it.protocol.equals("https", true) }?.openConnection() as? HttpURLConnection
                    ?: throw IOException("Not an http address")
                made?.invoke(c)
                netLog.bind(h, c)
                c.connectTimeout = t.connectTimeout
                c.readTimeout = readTimeout
                c.instanceFollowRedirects = false
                t.host?.let { c.setRequestProperty("Host", it) }
                // the request's own user agent (a stream's) set below; the playlist's otherwise
                if (headers?.keys?.any { it.equals("User-Agent", true) } != true) c.setRequestProperty("User-Agent", ua())
                c.setRequestProperty("Accept", "*/*")
                c.setRequestProperty("Accept-Encoding", if (compressed) ACCEPT_ENCODING else "identity")
                headers?.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.responseCode
                return c
            }
            // the one IPv4 address picked cannot be reached: the name itself, once, with the system's choice of address
            // among all of them (the other A records, IPv6)
            val c = try { connect(t) } catch (e: IOException) {
                if (t.url == u || !connectFailed(e)) throw e
                connect(Ipv4First.Target(u, null, connectTimeout))
            }
            val code = c.responseCode
            // not modified: the answer to a conditional request ([ifChanged]), no body
            if (code == 304) { netLog.answered(h, code, u, hops); netLog.end(h); landed?.invoke(u); return c }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("HTTP $code")
                c.disconnect()
                val next = com.thoxy.teluma.data.Servers.now(URL(URL(u), loc).toString())
                headers = keptAcross(u, next, headers)
                u = next
                hops++
                return@repeat
            }
            netLog.answered(h, code, u, hops)
            if (code >= 400) {
                val after = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                c.disconnect(); throw Status(code, u, after)
            }
            landed?.invoke(u)
            return c
        }
        throw IOException("Too many redirects")
    }

    /** The body of [c] with its Content-Encoding undone. */
    fun body(c: HttpURLConnection): InputStream = decode(input(c), c.getHeaderField("Content-Encoding"))

    /** The body of [c] as it comes (no encoding undone): what the relays and recordings pass on. */
    fun input(c: HttpURLConnection): InputStream = netLog.body(netLog.of(c), c.inputStream)

    /** Closes [c]'s connection (any thread; never throws). */
    fun close(c: HttpURLConnection?) {
        if (c == null) return
        netLog.end(netLog.of(c))
        try { c.disconnect() } catch (_: Throwable) {}
    }

    /**
     * Undoes an HTTP Content-Encoding ([encoding] as the header gives it): gzip, deflate (zlib-wrapped or raw),
     * br (Brotli), zstd, identity, and several of them stacked ("gzip, br": the last one applied is undone first).
     * This is the transfer's compression only: what the file itself is packed in (an .xml.gz guide) is [Unpack]'s.
     */
    fun decode(input: InputStream, encoding: String?): InputStream {
        if (encoding.isNullOrBlank()) return input
        var s = input
        for (e in encoding.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.asReversed()) {
            s = when (e) {
                "identity" -> s
                // a body said to be gzip that is not (or empty): read as it is, as the comment below says of misconfigured servers
                "gzip", "x-gzip" -> BufferedInputStream(s, 64 * 1024).let { b ->
                    b.mark(2); val m0 = b.read(); val m1 = b.read(); b.reset()
                    if (m0 == 0x1F && m1 == 0x8B) GZIPInputStream(b, 64 * 1024) else { if (m0 >= 0) warn("Content-Encoding gzip on a plain body"); b }
                }
                "deflate" -> deflate(s)
                "br" -> com.thoxy.teluma.util.brotli.BrotliInputStream(s, 64 * 1024)
                "zstd" -> ZstdInputStream(BufferedInputStream(s, 64 * 1024))
                // LZW (compress) is a real compression this app does not undo: the body would be noise
                "compress", "x-compress" -> { s.close(); throw IOException("Unsupported Content-Encoding: $e") }
                // "none", "UTF-8", "binary", "text"...: misconfigured servers; the body is plain (a real gzip body is
                // still found by its magic bytes in Unpack), so it is read as it is instead of failing the download
                else -> { warn("unknown Content-Encoding \"$e\", read as identity"); s }
            }
        }
        return s
    }

    /** deflate is meant zlib-wrapped (RFC 9110), but servers send it raw as often: the two first bytes tell. */
    private fun deflate(input: InputStream): InputStream {
        val b = BufferedInputStream(input, 64 * 1024)
        b.mark(2)
        val cmf = b.read(); val flg = b.read()
        b.reset()
        val zlib = cmf >= 0 && flg >= 0 && cmf and 0x0F == 8 && (cmf shr 4) <= 7 && (cmf * 256 + flg) % 31 == 0
        return InflaterInputStream(b, Inflater(!zlib), 64 * 1024)
    }

    /**
     * Opens an http(s) URL, a content:// URI or a file path. Whatever it is packed in is undone on the way
     * (gzip, xz, zip: guides are served in all of them), see [Unpack], after the transfer's own compression.
     * [media] (a video segment) asks for no compression and is given as it is.
     */
    fun stream(src: String, headers: Map<String, String>? = null, media: Boolean = false, readTimeout: Int = 60_000): InputStream =
        if (media) raw(src, headers, false, readTimeout) else Unpack.open { raw(src, headers, true, readTimeout) }

    /** What [ifChanged] got: [body] null when the server says the copy kept is still current (304). */
    class Fetched(val body: InputStream?, val etag: String?, val lastModified: String?,
                  /** the address the answer came from, after the redirects (what its relative addresses are read against) */
                  val url: String? = null)

    /**
     * [stream] asked conditionally: with the ETag / Last-Modified of the last complete download, a server that
     * has nothing new answers 304 and nothing is downloaded or parsed. Files and content:// always come whole.
     */
    fun ifChanged(src: String, etag: String?, lastModified: String?): Fetched {
        if (!src.startsWith("http://", true) && !src.startsWith("https://", true) || etag == null && lastModified == null) {
            var at: String? = null
            val c = if (src.startsWith("http", true)) open(src, landed = { at = it }) else null
            return Fetched(if (c != null) Unpack.open { if (firstUse(c)) body(c) else body(open(src)) } else stream(src),
                c?.getHeaderField("ETag"), c?.getHeaderField("Last-Modified"), at)
        }
        val h = LinkedHashMap<String, String>()
        etag?.let { h["If-None-Match"] = it }
        lastModified?.let { h["If-Modified-Since"] = it }
        var at: String? = null
        val c = open(src, headers = h, landed = { at = it })
        if (c.responseCode == 304) { c.disconnect(); return Fetched(null, etag, lastModified, at) }
        return Fetched(Unpack.open { if (firstUse(c)) body(c) else body(open(src)) }, c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"), at)
    }

    private val used = java.util.Collections.newSetFromMap(java.util.WeakHashMap<HttpURLConnection, Boolean>())
    /** the connection's body is read once; Unpack may ask a second time (a zip without .xml): a new request then */
    private fun firstUse(c: HttpURLConnection) = synchronized(used) { used.add(c) }

    private fun raw(src: String, headers: Map<String, String>?, compressed: Boolean, readTimeout: Int = 60_000): InputStream = when {
        src.startsWith("http://", true) || src.startsWith("https://", true) -> body(open(src, readTimeout, headers = headers, compressed = compressed))
        src.startsWith("content://") || src.startsWith("file://") ->
            App.app.contentResolver.openInputStream(Uri.parse(src)) ?: throw IOException("Cannot open $src")
        else -> java.io.FileInputStream(src)
    }

    /**
     * A whole answer as text, at most [max] bytes (a list sent where a short answer was asked, a gzip bomb): beyond, an
     * IOException. [readTimeout]: how long the server may stay silent (shorter for the many small requests of a guide).
     */
    fun text(src: String, max: Int = 8 shl 20, readTimeout: Int = 60_000): String =
        stream(src, readTimeout = readTimeout).use { readCapped(it, max) }.toString(Charsets.UTF_8)

    internal fun readCapped(i: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = i.read(buf); if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw IOException("answer too large")
        }
        return out.toByteArray()
    }

    private fun warn(m: String) { try { android.util.Log.w("Teluma", m) } catch (_: Throwable) {} }

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
