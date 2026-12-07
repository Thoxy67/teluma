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

    /** An HTTP error status, kept so that callers (the player's loaders) can tell a 404 from a broken link. */
    class Status(val code: Int, val url: String) : IOException("HTTP $code")

    /**
     * GET with redirects followed across http/https (HttpURLConnection refuses that on its own). [compressed] asks
     * for a compressed response (lists, guides, JSON, images); media (video streams and segments) asks for none,
     * where compression is of no use and some servers get it wrong. Read the body with [body].
     */
    fun open(url: String, readTimeout: Int = 60_000, headers: Map<String, String>? = null, connectTimeout: Int = 15_000, compressed: Boolean = true,
             /** told the address the answer came from, after the redirects (what its relative addresses are read against) */
             landed: ((String) -> Unit)? = null): HttpURLConnection {
        val tries = (ctx.get()?.retries ?: 0).coerceAtLeast(0)
        var attempt = 0
        while (true) {
            try { return openOnce(url, readTimeout, headers, connectTimeout, compressed, landed) } catch (e: IOException) {
                val again = when (e) {
                    is Status -> retryable(e.code)
                    is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.NoRouteToHostException,
                    is java.net.UnknownHostException, is java.net.SocketException -> true
                    else -> false
                }
                if (!again || attempt >= tries) throw e
                sleeper(backoffMs[attempt.coerceAtMost(backoffMs.size - 1)])
                attempt++
            }
        }
    }

    private fun openOnce(url: String, readTimeout: Int, headers: Map<String, String>?, connectTimeout: Int, compressed: Boolean, landed: ((String) -> Unit)?): HttpURLConnection {
        var u = url
        repeat(6) {
            // IPv4 first on a name with both kinds of address (a broken IPv6 route would cost the whole timeout)
            val t = Ipv4First.target(u, connectTimeout)
            val c = URL(t.url).openConnection() as HttpURLConnection
            c.connectTimeout = t.connectTimeout
            c.readTimeout = readTimeout
            c.instanceFollowRedirects = false
            t.host?.let { c.setRequestProperty("Host", it) }
            // the request's own user agent (a stream's) set below; the playlist's otherwise
            if (headers?.keys?.any { it.equals("User-Agent", true) } != true) c.setRequestProperty("User-Agent", ua())
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Encoding", if (compressed) ACCEPT_ENCODING else "identity")
            headers?.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val code = c.responseCode
            // not modified: the answer to a conditional request ([ifChanged]), no body
            if (code == 304) { landed?.invoke(u); return c }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("HTTP $code")
                c.disconnect()
                u = URL(URL(u), loc).toString()
                return@repeat
            }
            if (code >= 400) { c.disconnect(); throw Status(code, u) }
            landed?.invoke(u)
            return c
        }
        throw IOException("Too many redirects")
    }

    /** The body of [c] with its Content-Encoding undone. */
    fun body(c: HttpURLConnection): InputStream = decode(c.inputStream, c.getHeaderField("Content-Encoding"))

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
                "gzip", "x-gzip" -> GZIPInputStream(s, 64 * 1024)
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
    fun stream(src: String, headers: Map<String, String>? = null, media: Boolean = false): InputStream =
        if (media) raw(src, headers, false) else Unpack.open { raw(src, headers, true) }

    /** What [ifChanged] got: [body] null when the server says the copy kept is still current (304). */
    class Fetched(val body: InputStream?, val etag: String?, val lastModified: String?)

    /**
     * [stream] asked conditionally: with the ETag / Last-Modified of the last complete download, a server that
     * has nothing new answers 304 and nothing is downloaded or parsed. Files and content:// always come whole.
     */
    fun ifChanged(src: String, etag: String?, lastModified: String?): Fetched {
        if (!src.startsWith("http://", true) && !src.startsWith("https://", true) || etag == null && lastModified == null) {
            val c = if (src.startsWith("http", true)) open(src) else null
            return Fetched(if (c != null) Unpack.open { if (firstUse(c)) body(c) else body(open(src)) } else stream(src),
                c?.getHeaderField("ETag"), c?.getHeaderField("Last-Modified"))
        }
        val h = LinkedHashMap<String, String>()
        etag?.let { h["If-None-Match"] = it }
        lastModified?.let { h["If-Modified-Since"] = it }
        val c = open(src, headers = h)
        if (c.responseCode == 304) { c.disconnect(); return Fetched(null, etag, lastModified) }
        return Fetched(Unpack.open { if (firstUse(c)) body(c) else body(open(src)) }, c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"))
    }

    private val used = java.util.Collections.newSetFromMap(java.util.WeakHashMap<HttpURLConnection, Boolean>())
    /** the connection's body is read once; Unpack may ask a second time (a zip without .xml): a new request then */
    private fun firstUse(c: HttpURLConnection) = synchronized(used) { used.add(c) }

    private fun raw(src: String, headers: Map<String, String>?, compressed: Boolean): InputStream = when {
        src.startsWith("http://", true) || src.startsWith("https://", true) -> body(open(src, headers = headers, compressed = compressed))
        src.startsWith("content://") || src.startsWith("file://") ->
            App.app.contentResolver.openInputStream(Uri.parse(src)) ?: throw IOException("Cannot open $src")
        else -> java.io.FileInputStream(src)
    }

    fun text(src: String): String = stream(src).use { it.readBytes().toString(Charsets.UTF_8) }

    private fun warn(m: String) { try { android.util.Log.w("Teluma", m) } catch (_: Throwable) {} }

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
