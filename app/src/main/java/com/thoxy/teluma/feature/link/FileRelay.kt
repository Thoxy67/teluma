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
        if (length <= 0) { c.disconnect(); false }
        else {
            dir.mkdirs()
            first = c
            downloading = true
            Thread({ download() }, "relay-file").apply { isDaemon = true }.start()
            true
        }
    } catch (_: Throwable) { false }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            // the download lets the provider's connection go on its own thread: what opens next to that server waits
            if (downloading) ConnGate.leaving(RelaySession.hostOf(url))
            lock.notifyAll()
        }
        // never on the thread that asks (the main one): a socket to close, files to delete
        Thread({
            first?.let { try { it.disconnect() } catch (_: Throwable) {} }; first = null
            dir.deleteRecursively()
        }, "relay-file-end").apply { isDaemon = true }.start()
    }

    /** the download's thread runs */
    private var downloading = false

    private fun blockFile(i: Int) = File(dir, "$i")

    /** the first block to fetch: the one a viewer waits for, else the next missing one after where viewers read */
    private fun nextBlock(): Int? = synchronized(lock) {
        if (wanted >= 0 && wanted !in have) return wanted
        val from = (reading.values.minOrNull() ?: 0L) / BLOCK
        for (i in from.toInt() until minOf(blocks, from.toInt() + AHEAD)) if (i !in have) return i
        null
    }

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
                // one connection: from this block on, as long as the blocks it brings are the ones wanted
                val from = start.toLong() * BLOCK
                val opened = first; first = null
                c = if (opened != null && start == 0) opened else {
                    opened?.disconnect()
                    Http.open(url, 20_000, if (ranges) headers + ("Range" to "bytes=$from-") else headers, compressed = false)
                }
                val inp = c.inputStream
                if (!ranges || c.responseCode != 206) {
                    // the whole file from its start: what comes before the block is read and dropped
                    if (from > 0) { ranges = false; var left = from; while (left > 0 && !closed) { val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) throw java.io.EOFException(); left -= n } }
                }
                var i = start
                while (!closed && i < blocks) {
                    val size = minOf(BLOCK.toLong(), length - i.toLong() * BLOCK).toInt()
                    val tmp = File(dir, "$i.part")
                    RandomAccessFile(tmp, "rw").use { f ->
                        var got = 0
                        while (got < size) {
                            if (closed) throw java.io.IOException("closed")
                            val n = inp.read(buf, 0, minOf(buf.size, size - got))
                            if (n < 0) throw java.io.EOFException()
                            f.write(buf, 0, n); got += n
                        }
                    }
                    tmp.renameTo(blockFile(i))
                    synchronized(lock) { have += i; lock.notifyAll() }
                    fails = 0
                    evict()
                    i++
                    // a viewer waits elsewhere, or this one goes over blocks already here, or far ahead of every viewer: start again
                    val next = nextBlock()
                    if (next != i) break
                }
            } catch (_: Throwable) {
                if (closed || ++fails > 5) break
                try { Thread.sleep(1000L * fails) } catch (_: InterruptedException) { break }
            } finally { try { c?.disconnect() } catch (_: Throwable) {} }
        }
        // ended by itself (idle, or the file could not be read any more): the relay is over
        val asked = synchronized(lock) { closed.also { downloading = false } }
        if (asked) { ConnGate.left(RelaySession.hostOf(url)); dir.deleteRecursively() } else { close(); RelayHub.ended(this, idle) }
    }

    /** past [KEEP] blocks, the ones furthest from every viewer go */
    private fun evict() = synchronized(lock) {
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
                synchronized(lock) {
                    reading[me] = pos
                    while (b !in have && !closed) { wanted = b; lock.notifyAll(); lock.wait(1000) }
                    if (wanted == b) wanted = -1
                }
                if (closed) return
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
        /** blocks kept on disk at most (~256 MB) */
        const val KEEP = 128
    }
}
