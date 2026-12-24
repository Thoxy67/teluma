package com.thoxy.teluma.feature

import com.thoxy.teluma.feature.link.linkThread
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Watching the channel being recorded (Teluma addition): on an account of one stream the recording holds the only one,
 * so the player reads what the recording writes, a few seconds behind it, from a server only this device can reach. The
 * provider sees nothing of it, and the player holds no place among the account's streams.
 */
internal object RecordWatch {
    private class Session(val pl: Long, val ch: String, val file: RecordFile, val turn: Int)
    private val sessions = ConcurrentHashMap<String, Session>()

    /** The recording of channel [ch] has its stream, and writes it to [file]: it can be watched until [end]. */
    fun begin(pl: Long, ch: String, file: RecordFile): String {
        val token = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        sessions[token] = Session(pl, ch, file, file.tail.open())
        return token
    }

    /** That stream is over and its place is free: who watches comes to the end of what was written. */
    fun end(token: String) { sessions.remove(token)?.let { it.file.tail.close(it.turn) } }

    /** The address that plays the channel [ch] of playlist [pl] from its recording; null when it is not being recorded now. */
    fun url(pl: Long, ch: String): String? {
        val (token, s) = sessions.entries.firstOrNull { it.value.pl == pl && it.value.ch == ch } ?: return null
        val port = listening() ?: return null
        return "$HOST$port$PATH$token/live.${s.file.ext}"
    }

    fun isUrl(u: String) = u.startsWith(HOST) && PATH in u
    /** the recording behind [u] still goes on */
    fun runs(u: String) = isUrl(u) && sessions.containsKey(u.substringAfter(PATH).substringBefore('/'))

    @Volatile private var server: ServerSocket? = null

    @Synchronized private fun listening(): Int? {
        server?.let { return it.localPort }
        val s = try { ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) } catch (_: IOException) { return null }
        server = s
        linkThread("record-watch", failed = { down(s) }) {
            try { while (true) { val c = s.accept(); linkThread("record-viewer", failed = { try { c.close() } catch (_: IOException) {} }) { answer(c) }.start() } } catch (_: IOException) {}
            down(s)
        }.start()
        return s.localPort
    }

    @Synchronized private fun down(s: ServerSocket) { try { s.close() } catch (_: IOException) {}; if (server === s) server = null }

    private fun answer(c: Socket) = c.use { so ->
        try {
            so.soTimeout = 5_000
            val r = PhoneHttp.read(so.getInputStream().buffered()) ?: return@use
            val out = so.getOutputStream()
            val s = sessions[r.path.substringAfter(PATH, "").substringBefore('/')]
            if (s == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); return@use }
            // no length: it grows
            val type = if (s.file.ext == "mp4") "video/mp4" else "video/mp2t"
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            if (r.method != "HEAD") s.file.tail.follow(s.turn, ::open, out)
        } catch (_: IOException) {} catch (_: HttpError) {}
    }

    /** a file of a recording, here or on a network storage (a connection of its own beside the one that writes) */
    private fun open(place: String): RecordTail.Source {
        if (!NetStorage.isNet(place)) {
            val f = RandomAccessFile(place, "r")
            return object : RecordTail.Source {
                override fun read(at: Long, b: ByteArray, len: Int): Int { f.seek(at); return f.read(b, 0, len) }
                override fun close() = f.close()
            }
        }
        val fs: RemoteFs = NetStorage.open(NetStorage.serverOf(place) ?: throw FileNotFoundException(place))
        val path = NetStorage.pathOf(place)
        return object : RecordTail.Source {
            override fun read(at: Long, b: ByteArray, len: Int) = fs.read(path, at, b, 0, len)
            override fun close() = fs.close()
        }
    }

    private const val HOST = "http://127.0.0.1:"
    private const val PATH = "/rec/"
}

/**
 * What is known of a recording while it is written: how far it is, in which files, and where a player can start in it
 * (a keyframe of the transport stream, a fragment of the MP4). Fed by the thread that writes ([wrote]); [follow] reads
 * the files behind it, on any thread. [base]: bytes of the recording before the process was started again.
 */
internal class RecordTail(base: Long, private val clock: () -> Long = System::currentTimeMillis) {
    interface Source : Closeable {
        /** at most [len] bytes at [at]; 0 or below: none there yet */
        fun read(at: Long, b: ByteArray, len: Int): Int
    }
    private class Part(val place: String, val from: Long)
    private class Point(val pos: Long, val at: Long)

    private val lock = Object()
    private val parts = ArrayList<Part>()
    private val points = ArrayDeque<Point>()
    /** where the stream was joined again: its times start anew, a player reads up to there and starts again */
    private val breaks = ArrayDeque<Long>()
    private var written = base
    private var viewers = 0
    private var turns = 0
    /** the stream being written now ([open]), 0: none */
    private var turn = 0
    private var lastAt = 0L
    /** the longest wait between two writes: an HLS channel comes one segment at a time */
    private var rest = 0L

    /** somebody reads what is written: it must not stay in a buffer */
    val watched get() = synchronized(lock) { viewers > 0 }

    fun open(): Int = synchronized(lock) { broken(); turn = ++turns; turn }
    fun close(t: Int) = synchronized(lock) { if (turn == t) turn = 0; lock.notifyAll() }

    /** The recording goes on in [place] from its byte [from] on. */
    fun part(place: String, from: Long) = synchronized(lock) { parts += Part(place, from) }

    /** What comes next does not follow what came before (connected again, a segment missed). */
    fun broken() = synchronized(lock) {
        if (breaks.lastOrNull() != written) breaks.addLast(written)
        while (breaks.size > 64) breaks.removeFirst()
        points.clear()
        rest = 0; lastAt = 0
        inPacket = 0; pat = -1; keyed = false; since = 0
        inHead = 0; left = 0; kept = false; box.reset()
        lock.notifyAll()
    }

    /** [len] more bytes are in the files. */
    fun wrote(b: ByteArray, off: Int, len: Int, mp4: Boolean) = synchronized(lock) {
        val now = clock()
        if (lastAt > 0) rest = maxOf(rest, now - lastAt)
        lastAt = now
        if (mp4) boxes(b, off, len, now) else packets(b, off, len, now)
        written += len
        lock.notifyAll()
    }

    private fun point(pos: Long, now: Long) {
        // one a second is enough: [KEPT] of them then cover the longest way back
        if (points.lastOrNull()?.let { now - it.at < 1_000 } == true) return
        points.addLast(Point(pos, now))
        while (points.size > KEPT) points.removeFirst()
    }

    // ---- MPEG-TS: the program table before a keyframe

    /** bytes read of the packet being written, and its first ones */
    private var inPacket = 0
    private val start = ByteArray(6)
    private var pat = -1L
    /** the stream says where its keyframes are; one that does not (a radio) is started at any program table */
    private var keyed = false
    private var since = 0L

    private fun packets(b: ByteArray, off: Int, len: Int, now: Long) {
        if (since == 0L) since = now
        var i = off
        val end = off + len
        while (i < end) {
            // lost: the next packet start is looked for
            if (inPacket == 0 && b[i] != 0x47.toByte()) { pat = -1; i++; continue }
            if (inPacket < start.size) {
                start[inPacket++] = b[i++]
                if (inPacket == start.size) packet(written + (i - off) - start.size, now)
                continue
            }
            val k = minOf(188 - inPacket, end - i)
            i += k; inPacket += k
            if (inPacket == 188) inPacket = 0
        }
    }

    private fun packet(at: Long, now: Long) {
        fun u(i: Int) = start[i].toInt() and 0xFF
        val table = u(1) and 0x5F == 0x40 && u(2) == 0
        if (table) pat = at
        val key = u(3) shr 4 and 3 >= 2 && u(4) > 0 && u(5) and 0x40 != 0
        if (key) keyed = true
        if (pat >= 0 && (key || table && !keyed && now - since > UNKEYED_MS)) point(pat, now)
    }

    // ---- fragmented MP4: any fragment, after the header

    private val boxHead = ByteArray(16)
    private var inHead = 0
    private var left = 0L
    private var type = ""
    /** the box being read is part of the header */
    private var kept = false
    private val box = ByteArrayOutputStream()
    /** what every player has to read first */
    private var header: ByteArray? = null

    private fun boxes(b: ByteArray, off: Int, len: Int, now: Long) {
        var i = off
        val end = off + len
        while (i < end) {
            if (left > 0) {
                val k = minOf(left, (end - i).toLong()).toInt()
                if (kept) box.write(b, i, k)
                i += k; left -= k
                if (left == 0L) boxEnd()
                continue
            }
            boxHead[inHead++] = b[i++]
            if (inHead < 8) continue
            val short = Mp4Mux.u32(boxHead, 0)
            if (short == 1L && inHead < 16) continue
            val size = if (short == 1L) Mp4Mux.u64(boxHead, 8) else short
            val h = inHead
            inHead = 0
            type = String(boxHead, 4, 4, Charsets.ISO_8859_1)
            kept = (type == "ftyp" || type == "moov") && size in h..MAX_HEADER
            if (type == "ftyp") box.reset()
            if (kept) box.write(boxHead, 0, h)
            if (type == "moof" && header != null) point(written + (i - off) - h, now)
            // (a box without a size goes on to the end)
            left = if (size < h) Long.MAX_VALUE else size - h
            if (left == 0L) boxEnd()
        }
    }

    private fun boxEnd() {
        if (type != "moov" || !kept) return
        // the fragments before it are not described by it
        header = box.toByteArray(); box.reset(); points.clear()
    }

    // ---- reading

    /** far enough behind the writer that the player does not run dry until the next bytes */
    private fun startPoint(): Point? {
        val want = clock() - BEHIND_MS - minOf(rest, REST_MAX_MS)
        return points.lastOrNull { it.at <= want } ?: points.firstOrNull()
    }

    /**
     * Writes the recording to [out] from near its end, and what is added while it comes; returns where the stream was
     * broken, or once the turn [t] ([open]) is over and all it wrote was read. What [out] throws comes out.
     */
    fun follow(t: Int, source: (String) -> Source, out: OutputStream, pollMs: Long = 500) {
        var src: Source? = null
        var cur: Part? = null
        synchronized(lock) { viewers++ }
        try {
            val (from, h) = synchronized(lock) {
                while (startPoint() == null && turn == t) lock.wait(1_000)
                (startPoint()?.pos ?: return) to header
            }
            if (h != null) out.write(h)
            val buf = ByteArray(64 * 1024)
            var pos = from
            var empty = 0
            while (true) {
                val (part, n) = synchronized(lock) {
                    var stop = Long.MAX_VALUE
                    while (true) {
                        stop = breaks.firstOrNull { it > from } ?: Long.MAX_VALUE
                        if (pos >= stop) return
                        if (pos < written) break
                        if (turn != t) return
                        lock.wait(1_000)
                    }
                    val i = parts.indexOfLast { it.from <= pos }
                    if (i < 0) return
                    val end = minOf(written, stop, parts.getOrNull(i + 1)?.from ?: Long.MAX_VALUE)
                    parts[i] to minOf(buf.size.toLong(), end - pos).toInt()
                }
                val got = try {
                    val s = if (part === cur) src!! else { src?.close(); src = null; source(part.place).also { src = it; cur = part } }
                    s.read(pos - part.from, buf, n)
                } catch (_: IOException) {
                    try { src?.close() } catch (_: IOException) {}
                    src = null; cur = null
                    -1
                }
                if (got <= 0) {
                    // written, and not there yet: a network storage is a moment late
                    if (++empty > TRIES) return
                    Thread.sleep(pollMs)
                    continue
                }
                empty = 0
                out.write(buf, 0, got)
                pos += got
            }
        } finally {
            synchronized(lock) { viewers-- }
            try { src?.close() } catch (_: IOException) {}
        }
    }

    private companion object {
        const val KEPT = 64
        const val BEHIND_MS = 6_000L
        const val REST_MAX_MS = 20_000L
        const val UNKEYED_MS = 10_000L
        const val MAX_HEADER = 8L shl 20
        const val TRIES = 20
    }
}
