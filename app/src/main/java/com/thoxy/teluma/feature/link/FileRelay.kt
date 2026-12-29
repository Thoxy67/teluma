package com.thoxy.teluma.feature.link

import com.thoxy.teluma.App
import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.util.Http
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection

/**
 * A film or an episode served again on the local network (the linked devices' relay, for VOD): the file is read from
 * the provider by ONE connection at a time, in blocks of [BLOCK] bytes kept in the app's cache, and every viewer (the
 * host's own player among them) reads the ranges it asks for out of those blocks, waiting for the ones on their way.
 * A viewer that jumps elsewhere (a seek) moves the download there. Blocks far from every viewer are dropped past
 * [KEEP] blocks, and everything is deleted when the relay ends: a whole film never piles up on a TV box.
 */
internal class FileRelay(override val token: String, private val url: String, private val headers: Map<String, String>,
                         /** where the blocks go (the app's cache; a test's own folder) */
                         cacheRoot: File? = null) : Relayed {
    private val ext = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()
        .filter { it.isLetterOrDigit() }.take(5).ifEmpty { "mp4" }
    override val path get() = "/r/$token/media.$ext"
    @Volatile override var closed = false; private set
    @Volatile override var lastUse = System.currentTimeMillis(); private set
    @Volatile override var viewers = 0; private set

    private var length = -1L
    private var type = "application/octet-stream"
    /** the server answers ranges: a seek can start the download elsewhere */
    private var ranges = true
    private val dir = File(cacheRoot ?: App.app.cacheDir, "relay/$token")
    private val lock = Object()
    /** blocks on disk, whole */
    private val have = HashSet<Int>()
    /** the block a viewer waits for (-1: none) */
    private var wanted = -1
    /** where each viewer reads (by a number of its own), to keep the blocks around them */
    private val reading = HashMap<Int, Long>()
    private var nextViewer = 0

    /** the connection [open] made, from byte 0: the download starts with it when block 0 is the one wanted */
    @Volatile private var first: HttpURLConnection? = null

    private val blocks get() = ((length + BLOCK - 1) / BLOCK).toInt()

    override fun open(): Boolean = try {
        // never beside a connection of this device that is still closing (the player's own, let go for this one)
        ConnGate.settle(RelaySession.hostOf(url))
        val c = Http.open(url, 20_000, headers + ("Range" to "bytes=0-"), compressed = false)
        length = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: c.contentLengthLong
        ranges = c.responseCode == 206 || c.getHeaderField("Accept-Ranges")?.contains("bytes", true) == true
        type = c.contentType?.substringBefore(';')?.ifBlank { null } ?: when (ext) { "mkv" -> "video/x-matroska"; "mp4", "m4v" -> "video/mp4"; "ts" -> "video/mp2t"; else -> type }
        // this connection is the download's first: never a second one to the provider beside it
        if (length <= 0) { Http.close(c); false }
        else {
            dir.mkdirs()
            first = c
            downloading = true
            // (whatever stops the download, the relay ends and the provider's connection is said closed)
            linkThread("relay-file", failed = { endDownload(false) }) {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE) } catch (_: Throwable) {}
                download()
            }.start()
            true
        }
    } catch (_: Throwable) { downloading = false; Http.close(first); false }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            // the download lets the provider's connection go on its own thread: what opens next to that server waits
            if (downloading) ConnGate.leaving(RelaySession.hostOf(url))
            lock.notifyAll()
        }
        // never on the thread that asks (the main one): a socket to close, files to delete
        // the download may be blocked in a read of a stalled provider: its connection is cut now, not 20 s later
        linkThread("relay-file-end") {
            first?.let { Http.close(it) }; first = null
            cur?.let { Http.close(it) }
            dir.deleteRecursively()
        }.start()
    }

    /** the provider's connection the download reads now ([close] cuts it) */
    @Volatile private var cur: HttpURLConnection? = null

    /** the download's thread runs */
    private var downloading = false

    private fun blockFile(i: Int) = File(dir, "$i")

    /** when [wanted] was first waited for (a viewer blocked: what may take the download elsewhere) */
    private var wantedSince = 0L

    /**
     * The first block to fetch when no connection is open: the one a viewer waits for; else, for the viewer with the
     * least read ahead of it (two viewers far apart each keep a margin), the next missing block within [LOW] of it.
     */
    private fun nextBlock(): Int? = synchronized(lock) {
        if (wanted >= 0 && wanted !in have) return wanted
        if (reading.isEmpty()) { for (i in 0 until minOf(blocks, LOW)) if (i !in have) return i; return null }
        val starts = reading.values.map { (it / BLOCK).toInt() }
        val neediest = starts.minByOrNull { b -> var n = 0; while (b + n < blocks && (b + n) in have) n++; n } ?: 0
        for (i in neediest until minOf(blocks, neediest + LOW)) if (i !in have) return i
        null
    }

    /** blocks between the earliest viewer and [i] */
    private fun aheadOf(i: Int): Int = synchronized(lock) { i - ((reading.values.minOrNull() ?: 0L) / BLOCK).toInt() }

    /**
     * The download should leave block [i] for another one: a viewer is blocked elsewhere, and either this run already
     * brought [MIN_RUN] blocks or that viewer has waited 2 s (two viewers apart do not make it jump at every block).
     */
    private fun elsewhere(i: Int, run: Int): Boolean = synchronized(lock) {
        wanted >= 0 && wanted != i && wanted !in have && (run >= MIN_RUN || System.currentTimeMillis() - wantedSince > 2_000)
    }

    /** the block being written ([partIndex], -1: none) and how many of its bytes are in its .part file: viewers read it as it comes */
    @Volatile private var partIndex = -1
    @Volatile private var partGot = 0

    private fun download() {
        var fails = 0
        var idle = false
        val buf = ByteArray(64 * 1024)
        while (!closed) {
            val start = nextBlock()
            if (start == null) {
                synchronized(lock) { lock.wait(1000) }
                if (viewers == 0 && System.currentTimeMillis() - lastUse > RelaySession.IDLE_MS) { idle = true; break }
                continue
            }
            var c: HttpURLConnection? = null
            try {
                // one connection: from this block on, as long as the viewers want what it brings
                val from = start.toLong() * BLOCK
                val opened = first; first = null
                c = if (opened != null && start == 0) opened else {
                    Http.close(opened)
                    Http.open(url, 20_000, if (ranges) headers + ("Range" to "bytes=$from-") else headers, compressed = false)
                }
                cur = c
                if (closed) break
                val inp = Http.input(c)
                if (!ranges || c.responseCode != 206) {
                    // the whole file from its start: what comes before the block is read and dropped
                    if (from > 0) { ranges = false; var left = from; while (left > 0 && !closed) { val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) throw java.io.EOFException(); left -= n } }
                }
                var i = start
                var run = 0
                run@ while (!closed && i < blocks) {
                    // far enough ahead of every viewer: the reading stops, the connection stays (the provider sees one
                    // connection per film, not one per block); until the viewers come within [LOW] blocks, or for
                    // [PAUSE_MS] at most (servers close idle connections: then it is opened again later, at [LOW])
                    var pausedAt = 0L
                    while (!closed && aheadOf(i) >= AHEAD && !elsewhere(i, run)) {
                        val now = System.currentTimeMillis()
                        if (pausedAt == 0L) pausedAt = now
                        if (now - pausedAt > PAUSE_MS) break@run
                        if (viewers == 0 && now - lastUse > RelaySession.IDLE_MS) break@run
                        synchronized(lock) { lock.wait(500) }
                        if (pausedAt != 0L && aheadOf(i) < LOW) break
                    }
                    if (closed || elsewhere(i, run) || synchronized(lock) { i in have }) break
                    val size = minOf(BLOCK.toLong(), length - i.toLong() * BLOCK).toInt()
                    val tmp = File(dir, "$i.part")
                    RandomAccessFile(tmp, "rw").use { f ->
                        f.setLength(0)
                        partGot = 0; partIndex = i
                        var got = 0
                        while (got < size) {
                            if (closed) throw java.io.IOException("closed")
                            val n = inp.read(buf, 0, minOf(buf.size, size - got))
                            if (n < 0) throw java.io.EOFException()
                            f.write(buf, 0, n); got += n
                            partGot = got
                            synchronized(lock) { lock.notifyAll() }
                        }
                    }
                    tmp.renameTo(blockFile(i))
                    synchronized(lock) { have += i; partIndex = -1; lock.notifyAll() }
                    fails = 0
                    evict()
                    i++; run++
                }
            } catch (_: Throwable) {
                partIndex = -1
                if (closed || ++fails > 5) break
                try { Thread.sleep(1000L * fails) } catch (_: InterruptedException) { break }
            } finally { cur = null; partIndex = -1; Http.close(c) }
        }
        endDownload(idle)
    }

    private fun endDownload(idle: Boolean) {
        // ended by itself (idle, or the file could not be read any more): the relay is over
        val asked = synchronized(lock) { closed.also { downloading = false } }
        if (asked) { ConnGate.left(RelaySession.hostOf(url)); dir.deleteRecursively() } else { close(); RelayHub.ended(this, idle) }
    }

    /** past [KEEP] blocks, the ones furthest from every viewer go */
    private fun evict(): Unit = synchronized(lock) {
        if (have.size <= KEEP) return
        val at = reading.values.map { it / BLOCK }.ifEmpty { listOf(0L) }
        val far = have.sortedByDescending { b -> at.minOf { kotlin.math.abs(it - b) } }.take(have.size - KEEP)
        for (b in far) { have -= b; blockFile(b).delete() }
    }

    override fun serve(rest: String, out: OutputStream, head: Boolean, range: String?) {
        lastUse = System.currentTimeMillis()
        if (rest != "media.$ext") { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush(); return }
        val (start, end) = span(range, length) ?: run {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$length\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush(); return
        }
        val partial = range != null
        val headers = StringBuilder(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        headers.append("Content-Type: ").append(type).append("\r\nAccept-Ranges: bytes\r\nContent-Length: ").append(end - start + 1).append("\r\n")
        if (partial) headers.append("Content-Range: bytes $start-$end/$length\r\n")
        headers.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        out.write(headers.toString().toByteArray(Charsets.ISO_8859_1)); out.flush()
        if (head) return
        val me = synchronized(lock) { viewers++; nextViewer++ }
        try {
            var pos = start
            val buf = ByteArray(64 * 1024)
            while (pos <= end && !closed) {
                val b = (pos / BLOCK).toInt()
                val inBlock = (pos - b.toLong() * BLOCK).toInt()
                val partial = synchronized(lock) {
                    reading[me] = pos
                    // the block, whole, or the part of it already written past where this viewer reads
                    while (b !in have && !(partIndex == b && partGot > inBlock) && !closed) {
                        if (wanted != b) { wanted = b; wantedSince = System.currentTimeMillis() }
                        lock.notifyAll(); lock.wait(1000)
                    }
                    if (wanted == b) wanted = -1
                    b !in have
                }
                if (closed) return
                if (partial) {
                    // read as it is written: what is there now, then the loop comes back for more
                    val upto = minOf(partGot, (end - b.toLong() * BLOCK + 1).coerceAtMost(BLOCK.toLong()).toInt())
                    try {
                        RandomAccessFile(File(dir, "$b.part"), "r").use { f ->
                            f.seek(inBlock.toLong())
                            var left = upto - inBlock
                            while (left > 0) { val n = f.read(buf, 0, minOf(buf.size, left)); if (n < 0) break; out.write(buf, 0, n); pos += n; left -= n }
                        }
                    } catch (_: java.io.FileNotFoundException) { /* renamed meanwhile: the whole block next time */ }
                    lastUse = System.currentTimeMillis()
                    continue
                }
                RandomAccessFile(blockFile(b), "r").use { f ->
                    f.seek(pos - b.toLong() * BLOCK)
                    val blockEnd = minOf(end, (b + 1).toLong() * BLOCK - 1)
                    while (pos <= blockEnd) {
                        val n = f.read(buf, 0, minOf(buf.size.toLong(), blockEnd - pos + 1).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n); pos += n
                    }
                }
                lastUse = System.currentTimeMillis()
            }
        } catch (_: Throwable) {
        } finally {
            synchronized(lock) { viewers--; reading.remove(me) }
            lastUse = System.currentTimeMillis()
        }
    }

    companion object {
        /**
         * The bytes a Range header asks of a file of [length] bytes (first and last, both in it): "bytes=a-b", "a-",
         * "-n" (the last n); the whole file without a header or with one that cannot be read; null when it starts
         * past the end (416).
         */
        fun span(range: String?, length: Long): Pair<Long, Long>? {
            val r = range?.trim()?.takeIf { it.startsWith("bytes=") }?.removePrefix("bytes=")?.substringBefore(',')?.trim() ?: return 0L to length - 1
            val a = r.substringBefore('-').trim(); val b = r.substringAfter('-', "").trim()
            if (a.isEmpty()) { val n = b.toLongOrNull() ?: return 0L to length - 1; return if (n <= 0) null else maxOf(0L, length - n) to length - 1 }
            val start = a.toLongOrNull() ?: return 0L to length - 1
            if (start >= length) return null
            return start to (b.toLongOrNull()?.coerceIn(start, length - 1) ?: (length - 1))
        }

        const val BLOCK = 2 * 1024 * 1024
        /** blocks fetched ahead of the viewers (about 30 s of a big film) */
        const val AHEAD = 24
        /** the download, stopped [AHEAD] blocks ahead, reads on once the viewers are this close; a new connection fetches from here */
        const val LOW = 12
        /** blocks a connection brings before another viewer's block may take it elsewhere */
        const val MIN_RUN = 4
        /** a stopped download keeps its connection this long, then lets it go (servers close idle ones) */
        const val PAUSE_MS = 15_000L
        /** blocks kept on disk at most (~256 MB) */
        const val KEEP = 128
    }
}
