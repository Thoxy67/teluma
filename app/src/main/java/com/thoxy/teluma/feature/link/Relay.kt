package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.util.Http
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * One live channel served again on the local network: the device that plays it reads it once from the provider and
 * hands it to every linked device that asks (and to its own player, through 127.0.0.1), so a single connection of the
 * account feeds several screens of the home.
 *
 * - a continuous stream (MPEG-TS, what Xtream live channels are): one reader fills a ring of the last [RING] bytes;
 *   each viewer starts [BACKLOG] bytes back, on a packet boundary, and follows the writer.
 * - HLS: the playlists are fetched again at most once a second and their addresses rewritten to this server; each
 *   segment is fetched once and kept a little ([SEG_CACHE] bytes) for the viewers behind.
 *
 * Nothing here is reachable from outside: the server answers on the local network only, and a session's [token] is
 * random, handed only to the devices of the group.
 */
internal class RelaySession(override val token: String, val channelKey: String, private val url: String, private val headers: Map<String, String>) : Relayed {
    @Volatile var hls = false; private set
    @Volatile override var closed = false; private set
    @Volatile override var lastUse = System.currentTimeMillis(); private set
    /** viewers connected right now (the host's own player among them) */
    @Volatile override var viewers = 0; private set

    /** the address of the stream on this server, after [open] */
    override val path get() = "/r/$token/" + if (hls) "index.m3u8" else "live.ts"

    // ---- opening: what the address gives decides the kind

    private var firstConn: HttpURLConnection? = null
    private var firstBytes = ByteArray(0)
    private var rootUrl = url

    /** Reads the start of the stream; false when it cannot be opened (or is something this relay does not serve). */
    override fun open(): Boolean = try {
        // never beside a connection of this device that is still closing (the player's own, let go for this one)
        ConnGate.settle(hostOf(url))
        val c = Http.open(url, 20_000, headers, compressed = false, landed = { rootUrl = it })
        val inp = c.inputStream
        val head = ByteArray(4096)
        var n = 0
        while (n < 7) { val r = inp.read(head, n, head.size - n); if (r < 0) break; n += r }
        // a playlist may start with a byte-order mark (as UTF-8 bytes, read as Latin-1 here) and blank lines
        val start = String(head, 0, n.coerceAtMost(64), Charsets.ISO_8859_1).trimStart { it == BOM || it == ' ' || it == '\r' || it == '\n' || it == '\u00EF' || it == '\u00BB' || it == '\u00BF' }
        LinkLog.i { "relay open ${if (start.startsWith("#EXTM3U")) "hls" else "ts"} code=${c.responseCode}" }
        if (start.startsWith("#EXTM3U")) {
            hls = true
            val rest = inp.readBytes()
            c.disconnect()
            playlists[rootUrl] = System.currentTimeMillis() to (head.copyOf(n) + rest)
        } else {
            ring = ByteArray(RING)
            firstConn = c; firstBytes = head.copyOf(n)
            reading = true
            Thread({ readTs() }, "relay-ts").apply { isDaemon = true }.start()
        }
        true
    } catch (e: Throwable) { LinkLog.i { "relay open failed $e" }; false }

    override fun close() {
        LinkLog.i { "relay close" }
        ahead.shutdownNow()
        synchronized(this) {
            if (closed) return
            closed = true
            // the reader lets the provider's connection go on its own thread, a moment later: what opens next to the
            // same server (this device's player, back to the provider) waits for it
            if (reading) ConnGate.leaving(hostOf(url))
        }
        synchronized(lock) { lock.notifyAll() }
    }

    /** Answers a request under /r/[token]/; the connection is the caller's to close. */
    override fun serve(rest: String, out: OutputStream, head: Boolean, range: String?) {
        lastUse = System.currentTimeMillis()
        if (!hls && rest == "live.ts") return serveTs(out, head)
        if (hls && rest == "index.m3u8") return servePlaylist(rootUrl, out, head)
        if (hls && rest.startsWith("u/")) {
            val id = rest.substring(2).substringBefore('.').toIntOrNull() ?: return notFound(out)
            val target = synchronized(uris) { uris[id] } ?: return notFound(out)
            return if (rest.endsWith(".m3u8")) servePlaylist(target, out, head) else serveSegment(target, out, head)
        }
        notFound(out)
    }

    // ---- MPEG-TS

    /** the last [RING] bytes of a continuous stream (none for HLS) */
    private var ring = ByteArray(0)
    private val lock = Object()
    /** the reader's thread runs (a continuous stream) */
    @Volatile private var reading = false
    /** bytes written into the ring since the start */
    @Volatile private var written = 0L
    @Volatile private var ended = false

    private fun put(b: ByteArray, off: Int, len: Int) = synchronized(lock) {
        var o = off; var l = len
        while (l > 0) {
            val at = (written % RING).toInt()
            val n = minOf(l, RING - at)
            System.arraycopy(b, o, ring, at, n)
            o += n; l -= n; written += n
        }
        lock.notifyAll()
    }

    private fun readTs() {
        var fails = 0
        var idle = false
        var conn = firstConn
        var inp: InputStream? = conn?.inputStream
        if (firstBytes.isNotEmpty()) put(firstBytes, 0, firstBytes.size)
        val buf = ByteArray(64 * 1024)
        while (!closed) {
            try {
                if (inp == null) {
                    conn = Http.open(url, 20_000, headers, compressed = false)
                    inp = conn.inputStream
                }
                val n = inp!!.read(buf)
                if (n < 0) throw java.io.EOFException()
                if (n > 0) {
                    val now = System.currentTimeMillis()
                    // the provider paused its stream: what makes every viewer stall (told, to tell it from a slow viewer)
                    if (lastData > 0 && now - lastData > 800) LinkLog.i { "relay ts upstream gap ${now - lastData} ms" }
                    lastData = now
                    if (rateFrom == 0L) rateFrom = now
                    put(buf, 0, n); fails = 0
                }
                // nobody watches any more: the provider's connection is let go
                if (viewers == 0 && System.currentTimeMillis() - lastUse > IDLE_MS) { idle = true; break }
            } catch (e: Throwable) {
                LinkLog.i { "relay ts upstream lost ($e), fails=${fails + 1}" }
                try { conn?.disconnect() } catch (_: Throwable) {}
                inp = null; conn = null
                if (closed || ++fails > 5) break
                try { Thread.sleep(1000L * fails) } catch (_: InterruptedException) { break }
            }
        }
        try { conn?.disconnect() } catch (_: Throwable) {}
        ended = true
        // given up or left idle: the relay is over (the player goes back to the provider, the viewers are told)
        val asked = synchronized(this) { closed.also { closed = true; reading = false } }
        if (asked) ConnGate.left(hostOf(url)) else RelayHub.ended(this, idle)
        synchronized(lock) { lock.notifyAll() }
    }

    @Volatile private var lastData = 0L
    /** when the first bytes came: the stream's rate is measured from there */
    @Volatile private var rateFrom = 0L

    /**
     * how far back a viewer joining now starts: [BACKLOG_S] seconds of the stream at its measured rate (2 to 10 MB),
     * the margin each player has against the provider's jolts; [BACKLOG] until the rate is known
     */
    private fun backlog(): Long {
        val secs = (System.currentTimeMillis() - rateFrom) / 1000.0
        if (rateFrom == 0L || secs < 3) return BACKLOG
        return (written / secs * BACKLOG_S).toLong().coerceIn(2L * 1024 * 1024, 10L * 1024 * 1024)
    }

    /** where a viewer joining now starts: [backlog] back, on a 188-byte packet start (0x47 three times in a row) */
    private fun startPos(): Long = synchronized(lock) {
        val oldest = maxOf(0L, written - RING + 1)
        val back = backlog()
        var p = maxOf(oldest, written - back)
        val limit = minOf(written - 188 * 3, p + 188 * 64)
        while (p < limit) {
            if (ring[(p % RING).toInt()] == 0x47.toByte() && ring[((p + 188) % RING).toInt()] == 0x47.toByte() && ring[((p + 376) % RING).toInt()] == 0x47.toByte()) return p
            p++
        }
        maxOf(oldest, written - back)
    }

    private fun serveTs(out: OutputStream, head: Boolean) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
        if (head) return
        synchronized(this) { viewers++ }
        LinkLog.i { "relay ts viewer +1 = $viewers" }
        try {
            // a viewer that comes before the first bytes waits for them
            synchronized(lock) { while (written == 0L && !closed && !ended) lock.wait(500) }
            var pos = startPos()
            val chunk = ByteArray(64 * 1024)
            while (!closed) {
                var n: Int
                synchronized(lock) {
                    while (written <= pos && !closed && !ended) lock.wait(1000)
                    if (written <= pos) return
                    // too far behind (the ring went round): back to near the writer
                    if (written - pos > RING - 64 * 1024) { LinkLog.i { "relay ts viewer too slow: skipped ahead" }; pos = startPos() }
                    n = minOf(chunk.size.toLong(), written - pos).toInt()
                    val at = (pos % RING).toInt()
                    val first = minOf(n, RING - at)
                    System.arraycopy(ring, at, chunk, 0, first)
                    if (first < n) System.arraycopy(ring, 0, chunk, first, n - first)
                }
                out.write(chunk, 0, n)
                pos += n
                lastUse = System.currentTimeMillis()
            }
        } catch (_: Throwable) {
        } finally {
            synchronized(this) { viewers-- }
            LinkLog.i { "relay ts viewer -1 = $viewers" }
            lastUse = System.currentTimeMillis()
        }
    }

    // ---- HLS

    /**
     * addresses the rewritten playlists point to, by their number in /r/<token>/u/<n>.<ext>: the last [URIS] of them
     * (a live playlist names new segments for ever)
     */
    private val uris = object : LinkedHashMap<Int, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?): Boolean {
            if (size <= URIS) return false
            eldest?.value?.let { uriIds.remove(it) }
            return true
        }
    }
    private val uriIds = HashMap<String, Int>()
    private var nextUri = 0
    /** playlist address -> (fetched at, body) */
    private val playlists = HashMap<String, Pair<Long, ByteArray>>()
    private val segments = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {}
    private var segBytes = 0L
    private val loading = HashMap<String, Object>()

    private fun idOf(u: String): Int = synchronized(uris) { uriIds[u] ?: (nextUri++).also { uriIds[u] = it; uris[it] = u } }

    /** one request to the provider at a time for this relay (playlists, segments, the ones fetched ahead) */
    private val upstream = Any()

    private fun fetch(u: String): ByteArray = synchronized(upstream) {
        val c = Http.open(u, 20_000, headers, compressed = false)
        try { c.inputStream.readBytes() } finally { c.disconnect() }
    }

    private fun servePlaylist(u: String, out: OutputStream, head: Boolean) {
        val body = try {
            val cached = synchronized(playlists) { playlists[u] }
            val fresh = cached == null || System.currentTimeMillis() - cached.first >= 1000
            val raw = if (!fresh) cached!!.second
                else fetch(u).also { b -> synchronized(playlists) { playlists[u] = System.currentTimeMillis() to b } }
            val text = String(raw, Charsets.UTF_8)
            if (fresh) prefetch(u, text)
            rewrite(u, text).toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) { return error(out) }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        if (!head) out.write(body)
        out.flush()
    }

    private val attrUri = Regex("URI=\"([^\"]+)\"")

    /** every address of the playlist [base] made absolute, then one of this server's */
    private fun rewrite(base: String, text: String): String {
        val b = URL(base)
        fun local(ref: String): String {
            val abs = URL(b, ref.trim()).toString()
            val ext = if (abs.substringBefore('?').endsWith(".m3u8", true) || abs.substringBefore('?').endsWith(".m3u", true)) "m3u8" else "ts"
            return "/r/$token/u/${idOf(abs)}.$ext"
        }
        val sb = StringBuilder()
        for (line in text.lineSequence()) {
            val l = line.trimEnd('\r')
            when {
                l.isBlank() -> sb.append(l)
                l.startsWith("#") -> sb.append(attrUri.replace(l) { m -> "URI=\"" + local(m.groupValues[1]) + "\"" })
                else -> sb.append(local(l))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** fetches the segments ahead of the viewers, one at a time (the provider sees one more request, never two streams) */
    private val ahead = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "relay-hls-ahead").apply { isDaemon = true } }

    /**
     * A live media playlist just fetched: its last [PREFETCH] segments are fetched now, before a viewer asks. Without
     * it every viewer waited for the whole segment to come from the provider when it asked for it, at each segment: the
     * picture stalled at the live edge.
     */
    private fun prefetch(base: String, text: String) {
        if (!text.contains("#EXTINF") || closed) return
        val b = try { URL(base) } catch (_: Throwable) { return }
        val segs = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList().takeLast(PREFETCH)
        for (ref in segs) {
            val abs = try { URL(b, ref).toString() } catch (_: Throwable) { continue }
            if (abs.substringBefore('?').endsWith(".m3u8", true)) continue
            val known = synchronized(segments) { segments.containsKey(abs) } || synchronized(loading) { loading.containsKey(abs) }
            if (!known) try { ahead.execute { if (!closed) try { segment(abs) } catch (_: Throwable) {} } } catch (_: Throwable) {}
        }
    }

    /** a segment fetched once: the viewers that ask for it meanwhile wait for that fetch */
    private fun segment(u: String): ByteArray {
        synchronized(segments) { segments[u]?.let { return it } }
        val lock = synchronized(loading) { loading.getOrPut(u) { Object() } }
        synchronized(lock) {
            try {
                synchronized(segments) { segments[u]?.let { return it } }
                val t0 = System.currentTimeMillis()
                val data = fetch(u)
                LinkLog.i { "relay hls segment ${data.size / 1024} KB in ${System.currentTimeMillis() - t0} ms" }
                synchronized(segments) {
                    segments[u] = data; segBytes += data.size
                    val it = segments.entries.iterator()
                    while (segBytes > SEG_CACHE && it.hasNext()) { val e = it.next(); if (e.key == u) continue; segBytes -= e.value.size; it.remove() }
                }
                return data
            } finally { synchronized(loading) { loading.remove(u) } }
        }
    }

    private fun serveSegment(u: String, out: OutputStream, head: Boolean) {
        val data = try { segment(u) } catch (_: Throwable) { return error(out) }
        // a playlist under a segment's name (some panels): rewritten like the others
        if (data.size >= 7 && String(data, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U") {
            val body = rewrite(u, String(data, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            if (!head) out.write(body)
            out.flush(); return
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        if (!head) out.write(data)
        out.flush()
    }

    private fun notFound(out: OutputStream) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush() }
    private fun error(out: OutputStream) { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush() }

    companion object {
        const val RING = 12 * 1024 * 1024
        const val URIS = 4096
        fun hostOf(url: String): String = try { URL(url).host.orEmpty() } catch (_: Throwable) { "" }
        private val BOM = 0xFEFF.toChar()
        const val BACKLOG = 3L * 1024 * 1024
        /** seconds of the stream a viewer starts behind the provider (its buffer against jolts) */
        const val BACKLOG_S = 6
        const val SEG_CACHE = 48L * 1024 * 1024
        /** live segments fetched ahead of the viewers */
        const val PREFETCH = 2
        /** a stream nobody reads for this long is closed */
        const val IDLE_MS = 30_000L
    }
}

/** A stream this device serves again on the local network: a live channel ([RelaySession]) or a file ([FileRelay]). */
internal interface Relayed {
    val token: String
    /** its address on this server */
    val path: String
    val closed: Boolean
    val viewers: Int
    val lastUse: Long
    fun open(): Boolean
    fun close()
    /** a request under /r/<token>/ ([range]: its Range header) */
    fun serve(rest: String, out: OutputStream, head: Boolean, range: String?)
}

/**
 * The relays this device runs: at most one per channel, for the channel it plays. The player tells [upstream] the
 * address and headers it opens (main thread); a device of the group asks [share]; the player then plays the channel
 * through its own relay ([route]), so that the provider sees a single connection: the player lets its own go before
 * the relay opens ([Player.halt]), and takes the relay's place again when the relay ends.
 */
object RelayHub {
    /** What the relays need of the player (set by it, main thread). */
    interface Player {
        /** lets the provider's connection go, what plays staying the item (the relay opens in its place) */
        fun halt()
        /** opens what plays again: through the relay when there is one, else straight */
        fun reopen()
        /** where it is in a film (ms) */
        val position: Long
    }
    @Volatile var player: Player? = null

    private class Up(val ch: String, val url: String, val headers: Map<String, String>, val vod: Boolean)
    @Volatile private var up: Up? = null
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Relayed>()
    /** the relays being opened, and who waits for each (main thread) */
    private val opening = HashMap<String, ArrayList<(String?) -> Unit>>()

    /** What the player opens now: [ch] the key of the channel, or of the film / episode ([vod]); null: nothing to share. */
    fun upstream(ch: String?, url: String?, headers: Map<String, String>, vod: Boolean = false) {
        up = if (ch != null && url != null) Up(ch, url, headers, vod) else null
    }

    /** The address the player should open for channel [ch] at [url]: this device's relay when one serves it. */
    fun route(ch: String?, url: String): String? {
        ch ?: return null
        val s = sessions[ch]?.takeIf { !it.closed } ?: return null
        val port = LinkLan.port.takeIf { it > 0 } ?: return null
        return "http://127.0.0.1:$port${s.path}"
    }

    /**
     * Devices watch through a relay of this device and the player moves on to [ch], which can be served too: they are
     * about to ask for it ([Link.relayEnded] tells them), so it opens through its relay from the start.
     */
    fun followed(ch: String): Boolean = Link.watched && LinkLan.port > 0 && sessions.any { (k, s) -> k != ch && !s.closed }

    /** Serves channel [ch] (the one playing) to the network; [then] gets its path, or null (main thread). */
    fun share(ch: String, then: (String?) -> Unit) {
        LinkLog.i { "share $ch" }
        sessions[ch]?.takeIf { !it.closed }?.let { then(it.path); return }
        val u = up?.takeIf { it.ch == ch } ?: return then(null)
        if (LinkLan.port <= 0) return then(null)
        // one opening for all who ask meanwhile: never two connections for the same channel
        opening[ch]?.let { it += then; return }
        val waiters = arrayListOf(then)
        opening[ch] = waiters
        // the player's own connection first let go: the relay's takes its place, never beside it
        player?.halt()
        App.io.execute {
            val token = LinkCrypto.hex(LinkCrypto.randomBytes(12))
            // a film or an episode: a file read by ranges (an HLS one is relayed as playlists and segments, like a channel)
            val s: Relayed = if (u.vod && !u.url.substringBefore('?').endsWith(".m3u8", true)) FileRelay(token, u.url, u.headers)
                else RelaySession(token, ch, u.url, u.headers)
            val ok = s.open()
            App.main.post {
                opening.remove(ch)
                val good = ok && up === u
                if (good) sessions[ch] = s else s.close()
                waiters.forEach { it(if (good) s.path else null) }
                // this device's player: through the relay now, one connection for all (or straight again, the relay failed)
                if (up === u) player?.reopen()
            }
        }
    }

    fun serve(token: String, rest: String, out: java.io.OutputStream, head: Boolean, range: String? = null) {
        val s = sessions.values.firstOrNull { it.token == token && !it.closed }
        if (s == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush(); return }
        s.serve(rest, out, head, range)
    }

    /**
     * Ends the relays of every channel but [ch] (the player moved on); the devices watching them are told, with what
     * plays now when it can be served too (they follow).
     */
    fun keepOnly(ch: String?) {
        val next = up?.takeIf { it.ch == ch }
        for ((k, s) in sessions) if (k != ch) { s.close(); sessions.remove(k); Link.relayEnded(k, next?.ch) }
    }

    fun closeAll() = keepOnly(null)

    /**
     * A relay ended by itself: its stream could not be read any more (the player opens the channel straight again),
     * or nobody read it for a while ([idle]: a film left paused goes on straight when it plays again).
     */
    internal fun ended(s: Relayed, idle: Boolean) = App.main.post {
        val k = sessions.entries.firstOrNull { it.value === s }?.key ?: return@post
        sessions.remove(k)
        Link.relayEnded(k, null)
        if (!idle && up?.ch == k) player?.reopen()
    }

    /** Relays nobody has read for a while (HLS has no reader of its own to notice). */
    fun sweep() {
        val now = System.currentTimeMillis()
        for ((k, s) in sessions) if (s.closed || s.viewers == 0 && now - s.lastUse > RelaySession.IDLE_MS) { s.close(); sessions.remove(k) }
    }

    /** What a film's relay left on disk when the app was stopped before its end (once, when the group starts). */
    fun clean() {
        if (cleaned) return
        cleaned = true
        App.io.execute { try { java.io.File(App.app.cacheDir, "relay").deleteRecursively() } catch (_: Throwable) {} }
    }
    private var cleaned = false
}
