package com.thoxy.teluma.feature

import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.player.HlsSeal
import com.thoxy.teluma.util.Http
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What an HLS playlist says, as far as a recording needs it (RFC 8216). */
internal object Hls {
    data class Part(val uri: String, val offset: Long = 0, val length: Long = -1)
    class Key(val method: String, val uri: String?, val iv: ByteArray?)
    class Segment(val part: Part, val seq: Long, val ms: Long, val key: Key?, val map: Part?, val mapKey: Key?, val disc: Long)
    /** [numbered]: the playlist numbers its segments (EXT-X-MEDIA-SEQUENCE) */
    class Media(val segments: List<Segment>, val targetMs: Long, val ended: Boolean, val numbered: Boolean)
    /** the variant to record, and the playlist of its sound when it has one of its own */
    class Pick(val video: String, val audio: String?)

    fun isPlaylist(head: String) = head.trimStart('\uFEFF', '\u00EF', '\u00BB', '\u00BF', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")

    private val ATTR = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^\",]*)")
    private fun attrs(l: String): Map<String, String> = ATTR.findAll(l.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim().trim('"') }
    private fun at(base: String, uri: String) = URL(URL(base), uri).toString()

    /** The variant with the highest bandwidth of a master playlist (null: none). */
    fun pick(text: String, base: String): Pick? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var best = -1L; var uri: String? = null; var group: String? = null
        for ((i, l) in lines.withIndex()) if (l.startsWith("#EXT-X-STREAM-INF:")) {
            val a = attrs(l)
            val u = lines.drop(i + 1).firstOrNull { !it.startsWith("#") } ?: continue
            val bw = a["BANDWIDTH"]?.toLongOrNull() ?: 0
            if (bw >= best) { best = bw; uri = u; group = a["AUDIO"] }
        }
        val sounds = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map { attrs(it) }.filter { it["TYPE"] == "AUDIO" && it["GROUP-ID"] == group }
        // a sound without an address is the one inside the variant
        val sound = sounds.firstOrNull { it["DEFAULT"] == "YES" } ?: sounds.firstOrNull { it["AUTOSELECT"] == "YES" } ?: sounds.firstOrNull()
        return Pick(at(base, uri ?: return null), sound?.get("URI")?.let { at(base, it) })
    }

    fun media(text: String, base: String): Media {
        val out = ArrayList<Segment>()
        var seq = 0L; var numbered = false; var disc = 0L; var target = 6_000L; var ended = false
        var ms = 0L
        var key: Key? = null
        var map: Part? = null; var mapKey: Key? = null
        var range: String? = null
        var last: Part? = null
        fun part(uri: String, r: String?): Part {
            if (r == null) return Part(uri)
            val n = r.substringBefore('@').trim().toLongOrNull() ?: return Part(uri)
            // without its start, a range follows the one before in the same file
            val from = r.substringAfter('@', "").trim().toLongOrNull() ?: last?.takeIf { it.uri == uri && it.length >= 0 }?.let { it.offset + it.length } ?: 0
            return Part(uri, from, n)
        }
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            val v = l.substringAfter(':', "").trim()
            when {
                l.isEmpty() -> {}
                l.startsWith("#EXTINF:") -> ms = ((v.substringBefore(',').trim().toDoubleOrNull() ?: 0.0) * 1000).toLong()
                l.startsWith("#EXT-X-TARGETDURATION:") -> v.toDoubleOrNull()?.let { target = (it * 1000).toLong().coerceAtLeast(500) }
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> v.toLongOrNull()?.let { seq = it; numbered = true }
                l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> v.toLongOrNull()?.let { disc = it }
                l == "#EXT-X-DISCONTINUITY" -> disc++
                l == "#EXT-X-ENDLIST" -> ended = true
                l.startsWith("#EXT-X-BYTERANGE:") -> range = v
                l.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(l)
                    val plain = a["KEYFORMAT"].let { it == null || it == "identity" }
                    val method = a["METHOD"] ?: "NONE"
                    if (method == "NONE") key = null
                    else if (plain) key = Key(method, a["URI"]?.let { at(base, it) }, a["IV"]?.let { hex(it) })
                    // the same key for a DRM system: only when it is the only one
                    else if (key == null) key = Key("DRM", null, null)
                }
                l.startsWith("#EXT-X-MAP:") -> { val a = attrs(l); a["URI"]?.let { map = part(at(base, it), a["BYTERANGE"]); mapKey = key } }
                l.startsWith("#") -> {}
                else -> {
                    val p = part(at(base, l), range)
                    out += Segment(p, seq++, if (ms > 0) ms else target, key, map, mapKey, disc)
                    last = p; range = null; ms = 0
                }
            }
        }
        return Media(out, target, ended, numbered)
    }

    private fun hex(s: String): ByteArray? {
        val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return if (h.length == 32 && h.all { it.digitToIntOrNull(16) != null }) ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() } else null
    }
}

/**
 * The stream of a recording, copied to [out] until [until]: MPEG-TS as it comes, connected again when it is cut, or HLS
 * segment by segment (AES-128 undone, fragmented MP4 and a sound of its own put into one file: [Mux]). One connection at
 * a time, on the thread that calls [run]; [cut] ends it from another one. [address] is asked before each connection (a
 * portal's link is good for one). Nothing here needs Android: tests run it against a local server.
 */
internal class RecordStream(
    private val address: () -> String, private val headers: Map<String, String>?, private val out: OutputStream, private val until: Long,
    /** where this stream starts in the recording, when it goes on in a file begun before */
    private val startMs: Long = 0,
    /** the kind of file, told before its first byte ("ts", "mp4") */
    private val kind: (String) -> Unit = {},
    /** called now and then while it is written */
    private val progress: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    /** how the waits between two requests are made (tests shorten them) */
    private val waits: (Long) -> Long = { it },
    /** what is written next does not follow what was (connected again, a segment missed): its times start anew */
    private val broken: () -> Unit = {},
    /**
     * a programme of the archive, of this length: the end of the stream is its end, and after a cut [address] is asked
     * for what follows [receivedMs]; 0: a live stream
     */
    private val wholeMs: Long = 0,
) {
    private val clock = TsClock()
    /** how much of the programme has come, by the stream's own clock */
    val receivedMs get() = clock.ms
    enum class End { /** its time was over */ TIME, /** [cut] */ CUT, /** the channel said it was over */ OVER,
        /** the provider refused it for good */ REFUSED, /** the file could not be written */ WRITE, /** a protection this app does not undo */ UNSUPPORTED }

    /** [missedMs]: how much of the programme was not received; [mute]: its sound could not be put in the file */
    class Result(val end: End, val missedMs: Long, val bytes: Long, val mute: Boolean, val error: Exception?)

    private class Unsupported(m: String) : IOException(m)

    @Volatile private var stopped = false
    @Volatile private var conn: Conn? = null
    private val lock = Object()
    private var missed = 0L
    private var bytes = 0L
    private var sinceProgress = 0L
    private var lastData = now()
    private var mute = false
    private var error: Exception? = null

    /** Ends it now, from any thread: the wait or the read in progress too. */
    fun cut() {
        stopped = true
        synchronized(lock) { lock.notifyAll() }
        conn?.cut()
    }

    fun run(): Result {
        val end = try { plain() ?: hls() } catch (e: WriteFailed) { error = e; End.WRITE } catch (e: Unsupported) { error = e; End.UNSUPPORTED }
        val e = if (stopped) End.CUT else end
        // nothing came for a while before the end: missed too
        if (wholeMs > 0) { if (e != End.CUT && clock.ms > 0) missed = (wholeMs - clock.ms).coerceAtLeast(0) }
        else if (e != End.CUT && e != End.OVER) (now() - lastData).let { if (it > TAIL_MS) missed += it }
        return Result(e, missed, bytes, mute, error)
    }

    private fun alive() = !stopped && now() < until && !full

    /** the programme of the archive is all there: some servers go on into what follows it, without an end */
    private val full get() = wholeMs > 0 && clock.ms >= wholeMs + PAST_END_MS

    private fun pause(ms: Long) {
        var left = minOf(waits(ms), until - now())
        val end = System.nanoTime() + left * 1_000_000
        synchronized(lock) { while (left > 0 && !stopped) { lock.wait(left); left = (end - System.nanoTime()) / 1_000_000 } }
    }

    /** what goes into the file, counted */
    private val file = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            if (wholeMs > 0) clock.feed(b, off, len)
            bytes += len; sinceProgress += len
            lastData = now()
            if (sinceProgress > PROGRESS_BYTES) { sinceProgress = 0; progress() }
        }
    }

    // ---- connections

    /** One connection to the provider; its closing is said to the gate that holds the next stream of that server back. */
    private inner class Conn(private val host: String) {
        private var c: HttpURLConnection? = null
        private var leaving = false
        private var over = false

        fun made(x: HttpURLConnection) { synchronized(this) { c = x }; if (stopped) throw IOException("stopped") }

        fun cut() {
            val x = synchronized(this) { if (leaving || over) return; leaving = true; c }
            ConnGate.leaving(host)
            // closing a secure socket writes to the network: not on the UI thread
            Thread({ Http.close(x) }, "rec-cut").apply { isDaemon = true }.start()
        }

        fun end(close: Boolean) {
            val (x, l) = synchronized(this) { if (over) return; over = true; c to leaving }
            if (!close && !l) return
            if (!l) ConnGate.leaving(host)
            Http.close(x)
            ConnGate.left(host)
        }
    }

    private fun hostOf(url: String) = try { URL(url).host.orEmpty() } catch (_: Exception) { "" }

    /**
     * [use] gets the body, the connection and the address it came from. [stream]: a connection of its own that ends
     * with it, never beside one this device is closing to that server (the player that gave its place to this recording,
     * or this recording's own last one).
     */
    private fun <T> fetch(url: String, h: Map<String, String>?, compressed: Boolean, stream: Boolean, use: (InputStream, HttpURLConnection, String) -> T): T {
        val host = hostOf(url)
        if (stream) ConnGate.settle(host, ConnGate.SCARCE_WAIT_MS)
        val k = Conn(host)
        conn = k
        var whole = false
        var at = url
        try {
            if (stopped) throw IOException("stopped")
            val c = Http.open(url, READ_MS, h, compressed = compressed, landed = { at = it }, made = { k.made(it) })
            val i = Http.body(c)
            val r = use(i, c, at)
            // a segment read to its end leaves its connection to the next one
            if (!stream) { i.close(); whole = true }
            return r
        } finally { conn = null; k.end(!whole) }
    }

    // ---- MPEG-TS

    /** Copies the stream until the end of the recording; null, with nothing written, when it is an HLS playlist. */
    private fun plain(): End? {
        val buf = ByteArray(188 * 512)
        var attempt = 0
        while (alive()) {
            var got = 0L
            try {
                val url = address()
                if (url.substringBefore('?').endsWith(".m3u8", true)) return null
                val list = fetch(url, headers, compressed = false, stream = true) { i, _, _ ->
                    var n = 0
                    while (n < 16) { val k = i.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                    if (Hls.isPlaylist(String(buf, 0, minOf(n, 64), Charsets.ISO_8859_1))) return@fetch true
                    if (n > 0) { val gap = now() - lastData; if (gap > GAP_MS) missed += gap; if (bytes > 0) { broken(); clock.cut() } }
                    while (n > 0) {
                        file.write(buf, 0, n)
                        got += n
                        if (got >= Recorder.GOOD_BYTES) attempt = 0
                        if (!alive()) break
                        n = i.read(buf)
                    }
                    false
                }
                if (list) return null
                // an archive that ended: whole, or cut on the way (then asked for the rest)
                if (wholeMs > 0 && got > 0 && (clock.ms == 0L || clock.ms >= wholeMs - ARCHIVE_SHORT_MS || got < Recorder.GOOD_BYTES && attempt >= 2)) return End.OVER
                if (alive()) pause(Recorder.endDelay(got, ++attempt))
            } catch (e: WriteFailed) { throw e } catch (e: Exception) {
                if (!alive()) break
                error = e
                pause(Recorder.nextDelay((e as? Http.Status)?.code, ++attempt) ?: return End.REFUSED)
            }
        }
        return End.TIME
    }

    // ---- HLS

    /** One playlist followed: which of its segments are new. */
    private inner class Track(val url: String) {
        private var next = -1L
        private val seen = LinkedHashSet<Hls.Part>()
        var map: Hls.Part? = null

        /** the segments not taken yet; [joinMs]: how far from the end it starts the first time */
        fun fresh(m: Hls.Media, joinMs: Long): List<Hls.Segment> {
            val l = m.segments
            if (l.isEmpty()) return l
            if (next < 0) return if (m.ended) l else edge(l, joinMs)
            if (!m.numbered) return l.filter { it.part !in seen }
            // numbered again from the start (the provider's encoder restarted): joined again at its end
            if (l.last().seq < next - 1 - l.size) return edge(l, joinMs)
            return l.filter { it.seq >= next }
        }

        private fun edge(l: List<Hls.Segment>, ms: Long): List<Hls.Segment> {
            var i = l.size; var sum = 0L
            while (i > 0 && (sum < ms || i == l.size)) { i--; sum += l[i].ms }
            return l.subList(i, l.size)
        }

        fun taken(s: Hls.Segment, m: Hls.Media, sound: Boolean) {
            // the playlist moved on without this recording (slow or cut off for a while)
            if (m.numbered && next >= 0 && s.seq > next && !sound) { missed += (s.seq - next) * m.targetMs; torn = true }
            next = s.seq + 1
            seen += s.part
            while (seen.size > 2_000) seen.remove(seen.first())
        }
    }

    private var mux: Mux? = null
    private var mp4 = false
    private val keys = HashMap<String, ByteArray>()
    /** segments missed in a row: the account may be refused, it is asked less often */
    private var failedRow = 0
    /** a segment is missing before the next one */
    private var torn = false
    /** the part of the timeline being written (EXT-X-DISCONTINUITY), -1: none yet */
    private var part = -1L

    private fun playlist(url: String, first: Boolean): Pair<String, String> = fetch(url, headers, compressed = true, stream = first) { i, _, at ->
        val head = ByteArray(16)
        var n = 0
        while (n < head.size) { val k = i.read(head, n, head.size - n); if (k < 0) break; n += k }
        // said to be a playlist and is not (a stream, an error page): not read to its end
        if (!Hls.isPlaylist(String(head, 0, n, Charsets.ISO_8859_1))) throw IOException("not a playlist")
        String(head.copyOf(n) + Http.readCapped(i, HlsSeal.MAX_BYTES), Charsets.UTF_8) to at
    }

    private fun hls(): End {
        var video = Track(address())
        var audio: Track? = null
        var attempt = 0; var masters = 0; var first = true; var noSound = 0; var late = 0
        while (alive()) {
            val v: Hls.Media = try {
                val (text, at) = playlist(video.url, first)
                first = false
                if ("#EXT-X-STREAM-INF" in text) {
                    if (++masters > 3) throw IOException("a playlist of playlists of playlists")
                    val p = Hls.pick(text, at) ?: throw IOException("no variant")
                    video = Track(p.video); audio = p.audio?.let { Track(it) }
                    continue
                }
                Hls.media(text, at)
            } catch (e: Exception) {
                if (!alive()) break
                error = e; first = true
                pause(Recorder.nextDelay((e as? Http.Status)?.code, ++attempt) ?: return End.REFUSED)
                continue
            }
            attempt = 0
            val vs = video.fresh(v, 3 * v.targetMs)
            var a: Hls.Media? = null
            audio?.let { t ->
                try { val (text, at) = playlist(t.url, false); a = Hls.media(text, at); noSound = 0 } catch (e: Exception) {
                    if (!alive()) return@let
                    error = e
                    // the picture goes on without a sound that cannot be read
                    if (++noSound >= 5) { audio = null; mute = true }
                }
            }
            var sounds = a?.let { m -> audio?.fresh(m, vs.sumOf { it.ms }.coerceAtLeast(m.targetMs)) }.orEmpty()
            if (mux == null && !mp4 && vs.isNotEmpty() && bytes == 0L) {
                // the tracks of the file are written once, at its start: the sound's have to be known
                if (audio != null && sounds.isEmpty() && ++late < 5) { pause(1_000); continue }
                mp4 = vs[0].map != null
                if (audio != null && sounds.isNotEmpty() && (sounds[0].map != null) != mp4) { audio = null; sounds = emptyList(); mute = true }
                mux = if (mp4) Mp4Mux(file, startMs) else if (audio != null) TsMux(file) else null
                kind(if (mp4) "mp4" else "ts")
            }
            // in the order of time, the sound first
            var i = 0; var j = 0; var tv = 0L; var ta = 0L
            while ((i < vs.size || j < sounds.size) && alive()) {
                if (j < sounds.size && (i >= vs.size || ta <= tv)) { val s = sounds[j++]; ta += s.ms; audio?.let { segment(it, s, a!!, true) } }
                else { val s = vs[i++]; tv += s.ms; segment(video, s, v, false) }
            }
            progress()
            if (v.ended && i >= vs.size) return End.OVER
            pause((v.targetMs / 2).coerceIn(500, 10_000))
        }
        return End.TIME
    }

    /** One segment into the file, asked again when it fails: from where it stopped, nothing is written twice. */
    private fun segment(t: Track, s: Hls.Segment, m: Hls.Media, sound: Boolean) {
        for (k in listOfNotNull(s.key, s.mapKey)) if (k.method != "AES-128" || k.uri == null) throw Unsupported("encryption ${k.method}")
        t.taken(s, m, sound)
        // (the MP4 has one timeline of its own; the sound may still be in the part before the picture's)
        if (!mp4 && (torn || part >= 0 && (s.disc > part || s.disc < part && !sound))) broken()
        torn = false
        if (!sound || s.disc > part) part = s.disc
        val x = mux
        var done = 0L
        var whole = false
        x?.begin(sound, s.disc)
        for (n in 1..SEGMENT_TRIES) {
            if (!alive()) break
            try {
                if (x != null && s.map != null && s.map != t.map) {
                    val o = java.io.ByteArrayOutputStream()
                    body(s.map, s.mapKey, s.seq, 0) { b, off, len -> if (o.size() + len > MAX_INIT) throw IOException("initialization section too large"); o.write(b, off, len) }
                    x.init(sound, o.toByteArray())
                    t.map = s.map
                }
                body(s.part, s.key, s.seq, done) { b, off, len -> if (x != null) x.write(sound, b, off, len) else file.write(b, off, len); done += len }
                whole = true
                break
            } catch (e: WriteFailed) { throw e } catch (e: Exception) {
                if (!alive()) break
                error = e
                // gone from the server: once more, no longer
                val gone = (e as? Http.Status)?.code in GONE
                if (n == SEGMENT_TRIES || gone && n == 2) break
                pause(1_000L * n)
            }
        }
        x?.end(sound, s.ms)
        if (whole) { failedRow = 0; return }
        if (!alive()) return
        missed += s.ms
        torn = true
        if (++failedRow >= 3) pause(Recorder.nextDelay(null, failedRow - 2) ?: 60_000L)
    }

    /** The bytes of [p] after the first [skip], deciphered. */
    private fun body(p: Hls.Part, key: Hls.Key?, seq: Long, skip: Long, to: (ByteArray, Int, Int) -> Unit) {
        val cipher = key?.let { cipher(it, seq) }
        val h = if (p.length < 0) headers else headers.orEmpty() + ("Range" to "bytes=${p.offset}-${p.offset + p.length - 1}")
        fetch(p.uri, h, compressed = false, stream = false) { i, c, _ ->
            // a server that knows no ranges sends the whole file
            var drop = if (p.length >= 0 && c.responseCode != 206) p.offset else 0L
            var left = if (p.length >= 0) p.length else Long.MAX_VALUE
            var pass = skip
            fun give(b: ByteArray, off: Int, n: Int) {
                val k = minOf(pass, n.toLong()).toInt()
                pass -= k
                if (n > k) to(b, off + k, n - k)
            }
            val said = c.getHeaderFieldLong("Content-Length", -1)
            var read = 0L
            val buf = ByteArray(64 * 1024)
            while (left > 0) {
                val n = i.read(buf)
                if (n < 0) break
                // the last segment is finished, but not one that never ends
                if (stopped || now() > until + OVERRUN_MS) throw IOException("stopped")
                read += n
                val o = minOf(drop, n.toLong()).toInt()
                drop -= o
                val k = minOf(left, (n - o).toLong()).toInt()
                left -= k
                if (k == 0) continue
                if (cipher == null) give(buf, o, k) else cipher.update(buf, o, k)?.let { give(it, 0, it.size) }
            }
            if (p.length >= 0 && left > 0 || p.length < 0 && read < said && c.getHeaderField("Content-Encoding") == null) throw EOFException("segment cut short")
            if (cipher != null) {
                val end = try { cipher.doFinal() } catch (e: GeneralSecurityException) { throw IOException("segment cut short", e) }
                if (end != null) give(end, 0, end.size)
            }
        }
    }

    private fun cipher(k: Hls.Key, seq: Long): Cipher {
        val uri = k.uri ?: throw IOException("no key")
        val raw = keys[uri] ?: fetch(uri, headers, compressed = true, stream = false) { i, _, _ -> Http.readCapped(i, 1024) }.also {
            if (it.size != 16) throw IOException("a key of ${it.size} bytes")
            if (keys.size > 16) keys.clear()
            keys[uri] = it
        }
        // without one of its own, a segment's vector is its number
        val iv = k.iv ?: java.nio.ByteBuffer.allocate(16).putLong(0).putLong(seq).array()
        return Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(raw, "AES"), IvParameterSpec(iv)) }
    }

    companion object {
        private const val READ_MS = 30_000
        private const val SEGMENT_TRIES = 3
        private const val MAX_INIT = 8 shl 20
        private const val PROGRESS_BYTES = 8L shl 20
        private const val GAP_MS = 5_000L
        private const val TAIL_MS = 60_000L
        private const val OVERRUN_MS = 60_000L
        /** an archive this near its end is over */
        private const val ARCHIVE_SHORT_MS = 90_000L
        /** kept after the end the guide gives */
        private const val PAST_END_MS = 60_000L
        private val GONE = setOf(401, 403, 404, 410)
    }
}
