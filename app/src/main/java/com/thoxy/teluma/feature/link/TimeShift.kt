package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.feature.PhoneHttp
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Rewinding live TV without an archive of the provider (Teluma addition, off by default): the channel playing is read
 * through this device's own relay ([RelaySession]), whose one connection to the provider also fills a window of the last
 * minutes or hours on disk. Going back reads that window: the provider sees nothing of it. Only a continuous stream
 * (MPEG-TS) is kept; the window goes with the channel.
 */
internal object TimeShift {
    /** the sizes offered (GB), 0: off */
    val SIZES = listOf(0, 1, 2, 4, 8)

    var sizeGb: Int
        get() = App.prefs.i("tshift_gb", 0)
        set(v) = App.prefs.setI("tshift_gb", v)

    /** where it is kept: this app's own folder on one of the device's storages ("": inside) */
    var place: String
        get() = App.prefs.sv("tshift_dir").orEmpty()
        set(v) = App.prefs.setSv("tshift_dir", v.ifEmpty { null })

    /** the storages there are: "" (inside), then the folders on a USB disk or a card */
    fun places(): List<String> = listOf("") + App.app.externalCacheDirs.filterNotNull()
        .filter { try { android.os.Environment.isExternalStorageRemovable(it) } catch (_: Exception) { false } }.map { it.path }

    /** a disk taken out: inside meanwhile */
    private val base: File get() = place.takeIf { it.isNotEmpty() }?.let { p -> File(p).takeIf { f -> (f.isDirectory || f.mkdirs()) && f.canWrite() } } ?: App.app.cacheDir
    private val dir get() = File(base, "timeshift")

    /** The channel at [url] is to be kept: the setting is on, the stream is one that can be, and there is room. */
    fun wants(url: String): Boolean = sizeGb > 0 && !url.substringBefore('?').endsWith(".m3u8", true) && room() >= MIN_BYTES && listening()

    /** half of the free space at most: recordings and the system keep theirs */
    @android.annotation.SuppressLint("UsableSpace") // what is there now, not what the system could clear
    private fun room(): Long = minOf(sizeGb * (1L shl 30), try { base.usableSpace / 2 } catch (_: Throwable) { 0L })

    /** What a stopped app left on disk (once, when the process starts). */
    fun clean() {
        val now = window?.dir
        for (d in setOf(dir, File(App.app.cacheDir, "timeshift")))
            try { d.listFiles()?.forEach { if (it != now) it.deleteRecursively() } } catch (_: Throwable) {}
    }
    @Volatile private var window: ShiftWindow? = null

    /** The relay [s] just opened: its stream goes to the disk too, on a thread of its own. */
    fun keep(s: RelaySession) {
        // (the server runs once a channel was wanted here: a relay opened for another device alone is not kept)
        if (s.hls || port <= 0 || sizeGb <= 0) return
        val max = room()
        if (max < MIN_BYTES) return
        val w = ShiftWindow(File(dir, s.token), max)
        s.shift = w; window = w
        linkThread("time-shift", failed = { w.close() }) {
            try {
                var at = 0L
                while (true) {
                    at = s.follow(at) { b, n -> w.write(b, 0, n) } ?: break
                    w.epoch()
                }
            } finally { w.close(); w.dir.deleteRecursively(); if (window === w) window = null }
        }.start()
    }

    /** when the window of channel [ch] begins (wall clock), 0: there is none */
    fun oldest(ch: String?): Long = ch?.let { RelayHub.session(it)?.shift?.oldest } ?: 0L

    /** The address that plays channel [ch] from [wall], and the moment it really starts at; [after]: strictly later than [wall]. */
    fun url(ch: String?, wall: Long, after: Boolean = false): Pair<Long, String>? {
        val s = ch?.let { RelayHub.session(it) } ?: return null
        val at = s.shift?.mark(wall, after) ?: return null
        return at to "http://127.0.0.1:$port/r/${s.token}/shift/$at.ts"
    }

    // ---- the player's way to it: a server only this device can reach (the group's may not run, and it cuts a viewer that pauses)

    @Volatile private var server: ServerSocket? = null
    val port get() = server?.localPort ?: 0

    @Synchronized private fun listening(): Boolean {
        if (server != null) return true
        val s = try { ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) } catch (_: Throwable) { return false }
        server = s
        linkThread("time-shift-http", failed = { down(s) }) {
            try { while (true) { val c = s.accept(); linkThread("time-shift-conn", failed = { try { c.close() } catch (_: Throwable) {} }) { answer(c) }.start() } } catch (_: java.io.IOException) {}
            down(s)
        }.start()
        return true
    }

    private fun down(s: ServerSocket) { try { s.close() } catch (_: Throwable) {}; if (server === s) server = null }

    private fun answer(c: Socket) = c.use { so ->
        try {
            so.soTimeout = 5_000
            val r = PhoneHttp.read(so.getInputStream().buffered()) ?: return@use
            val path = r.path.substringBefore('?').removePrefix("/r/")
            so.soTimeout = 0
            RelayHub.serve(path.substringBefore('/'), path.substringAfter('/', ""), so.getOutputStream(), r.method == "HEAD", r.headers["range"])
        } catch (_: Throwable) {}
    }

    /** under this much (a few minutes of a channel), rewinding is not worth writing to the disk */
    private const val MIN_BYTES = 200L shl 20
}

/**
 * The last [maxBytes] of a continuous MPEG-TS stream, in files of [seg] bytes under [dir] (the oldest one goes when a new
 * one starts), and where in it a player can start: [mark]. Written by one thread, read by any.
 */
internal class ShiftWindow(val dir: File, private val maxBytes: Long, private val seg: Int = 8 shl 20, private val clock: () -> Long = System::currentTimeMillis) {
    private class Mark(val pos: Long, val wall: Long)
    private val lock = Object()
    private val marks = ArrayDeque<Mark>()
    /** where the provider's stream started again: a player reads up to there, then starts anew */
    private val epochs = ArrayDeque<Long>()
    private var written = 0L
    private var first = 0L
    @Volatile private var closed = false
    private var out: RandomAccessFile? = null

    val oldest: Long get() = synchronized(lock) { if (closed) 0L else marks.firstOrNull()?.wall ?: 0L }

    /** The latest start at or before [wall] (the first one when the window begins later); [after]: the first one later than [wall]. */
    fun mark(wall: Long, after: Boolean = false): Long? = synchronized(lock) {
        if (closed) null else if (after) marks.firstOrNull { it.wall > wall }?.wall else (marks.lastOrNull { it.wall <= wall } ?: marks.firstOrNull())?.wall
    }

    private fun file(i: Long) = File(dir, "$i.ts")

    /** The next bytes of the stream; false once the window is over (an error of the disk ends it, never the channel). */
    fun write(b: ByteArray, off: Int, len: Int): Boolean {
        if (closed) return false
        try {
            var o = off; var l = len
            while (l > 0) {
                val at = (written % seg).toInt()
                if (at == 0) roll()
                val n = minOf(l, seg - at)
                out!!.write(b, o, n)
                scan(b, o, n)
                synchronized(lock) { written += n; lock.notifyAll() }
                o += n; l -= n
            }
        } catch (_: java.io.IOException) { close() }
        return !closed
    }

    private fun roll() {
        out?.close(); out = null
        dir.mkdirs()
        val i = written / seg
        out = RandomAccessFile(file(i), "rw")
        val keep = maxBytes / seg
        synchronized(lock) {
            while (first < i - keep + 1) file(first++).delete()
            val from = first * seg
            while (marks.isNotEmpty() && marks.first().pos < from) marks.removeFirst()
            while (epochs.isNotEmpty() && epochs.first() < from) epochs.removeFirst()
        }
    }

    /** The stream starts again: nothing read before goes on into it. */
    fun epoch() { synchronized(lock) { if (epochs.lastOrNull() != written) epochs.addLast(written); lock.notifyAll() }; next = written; pat = -1; keyed = false; since = 0 }

    fun close() { synchronized(lock) { closed = true; lock.notifyAll() }; try { out?.close() } catch (_: Throwable) {} }

    // ---- the places a player can start at: the program table before a keyframe

    /** where the next packet starts, and the last bytes of the piece before, for a header cut in two */
    private var next = 0L
    private val tail = ByteArray(HEAD)
    private var pat = -1L
    /** the stream says where its keyframes are; one that does not is started at any program table */
    private var keyed = false
    private var since = 0L

    private fun scan(b: ByteArray, off: Int, len: Int) {
        val p0 = written; val end = p0 + len
        fun at(p: Long): Int = (if (p >= p0) b[off + (p - p0).toInt()] else tail[HEAD - (p0 - p).toInt()]).toInt() and 0xFF
        val now = clock()
        if (since == 0L) since = now
        while (next + HEAD <= end) {
            if (at(next) != 0x47) {
                // lost: two packet starts in a row are looked for in this piece, else in the next one
                var p = maxOf(next, p0)
                while (p + 188 < end && !(at(p) == 0x47 && at(p + 188) == 0x47)) p++
                if (p + 188 >= end) { next = end; break }
                next = p; pat = -1
                continue
            }
            val b1 = at(next + 1)
            val table = b1 and 0x5F == 0x40 && at(next + 2) == 0
            if (table) pat = next
            val key = at(next + 3) shr 4 and 3 >= 2 && at(next + 4) > 0 && at(next + 5) and 0x40 != 0
            if (key) keyed = true
            if (pat >= 0 && (key || table && !keyed && now - since > 10_000)) add(pat, now)
            next += 188
        }
        // the last bytes seen (a piece shorter than a header moves those before it)
        if (len >= HEAD) System.arraycopy(b, off + len - HEAD, tail, 0, HEAD)
        else { System.arraycopy(tail, len, tail, 0, HEAD - len); System.arraycopy(b, off, tail, HEAD - len, len) }
    }

    private fun add(pos: Long, now: Long) = synchronized(lock) {
        val last = marks.lastOrNull()
        if (last == null || pos > last.pos && now - last.wall >= 1_000) marks.addLast(Mark(pos, now))
    }

    // ---- reading

    /** where the stretch of stream that holds [from] ends (under [lock]) */
    private fun end(from: Long): Long = epochs.firstOrNull { it > from } ?: Long.MAX_VALUE

    /** Writes the stream from the mark at [wall] to [to], and goes on with it as it comes, up to a new start of the stream or the window's end. */
    fun read(wall: Long, to: OutputStream) {
        var pos = synchronized(lock) { marks.firstOrNull { it.wall == wall }?.pos } ?: return
        val from = pos
        val buf = ByteArray(64 * 1024)
        var f: InputStream? = null
        try {
            while (true) {
                val n = synchronized(lock) {
                    while (written <= pos && !closed && pos < end(from)) lock.wait(1_000)
                    val stop = end(from)
                    // closed, over, or so late that the file read is gone
                    if (closed || pos >= stop || pos < first * seg) return
                    minOf(buf.size.toLong(), written - pos, stop - pos, seg - pos % seg).toInt()
                }
                val into = f ?: file(pos / seg).inputStream().also { s -> f = s; var skip = pos % seg; while (skip > 0) { val k = s.skip(skip); if (k <= 0) return; skip -= k } }
                val got = into.read(buf, 0, n)
                if (got <= 0) return
                to.write(buf, 0, got)
                pos += got
                if (pos % seg == 0L) { into.close(); f = null }
            }
        } finally { try { f?.close() } catch (_: Throwable) {} }
    }

    private companion object { /** the bytes of a packet that say what it is */ const val HEAD = 6 }
}
