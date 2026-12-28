package com.thoxy.teluma.feature

import com.thoxy.teluma.player.ConnGate
import com.thoxy.teluma.util.Http
import com.thoxy.teluma.util.drive.DriveFull
import com.thoxy.teluma.util.remote.NoAppend
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The file or files of a download: byte for byte the provider's, so unlike a recording ([RecordFile]) nothing may be
 * missing in the middle: [size] is always what the storage says it has, and a storage that goes away is waited for, not
 * replaced. A new part starts when the file reached what its file system can hold, or when its storage cannot go on in a
 * file already there. Where the parts are: the same [RecordFile.Store] as a recording.
 */
internal class DownloadFile(parts: List<String>, private val store: RecordFile.Store) {
    /** the storage does not answer now (a network storage) */
    class Away(m: String, cause: Throwable? = null) : IOException(m, cause)

    private val list = ArrayList(parts)
    val places: List<String> get() = synchronized(list) { list.toList() }
    /** the kind of file, known before the first byte */
    @Volatile var ext = "mp4"
    private var out: OutputStream? = null
    /** bytes of the parts before the one being written, and of that one */
    private var before = 0L
    private var part = 0L
    private var sinceCheck = 0L
    /** the last part takes no more */
    private var full = false
    @Volatile var written = 0L; private set

    /** Asks the storage how much there is. A part missing before the last one: nothing of it can be used. */
    fun measure(): Long {
        close()
        val l = places
        val sizes = l.map { p -> store.size(p).also { if (it < 0) throw Away(p) } }
        if (sizes.dropLast(1).any { it == 0L }) { clear(); return 0 }
        before = sizes.dropLast(1).sum(); part = sizes.lastOrNull() ?: 0
        written = before + part
        return written
    }

    /** bytes left where the next one goes, 0 when not known */
    fun free(): Long = try { store.free(places.lastOrNull() ?: store.place(0, ext, false)) } catch (_: Exception) { 0 }

    /** Deletes what there is: it starts again from its first byte. */
    fun clear() {
        close()
        places.forEach { store.delete(it) }
        synchronized(list) { list.clear() }
        before = 0; part = 0; written = 0; full = false
        store.changed(emptyList())
    }

    fun write(b: ByteArray, off: Int, len: Int) {
        var o = off; var left = len
        while (left > 0) {
            val s = out ?: next()
            val p = places.last()
            if (sinceCheck >= CHECK_EVERY) { sinceCheck = 0; room(p) }
            if (part >= store.limit(p)) { if (!close()) throw Away(p); full = true; continue }
            val at = part
            try {
                s.write(b, o, left)
                part += left; written += left; sinceCheck += left
                return
            } catch (e: IOException) {
                drop()
                // what a network storage took of it is asked again before going on ([measure])
                if (store.isNet(p)) throw if (e is DriveFull) WriteFailed(e.message ?: "no space left", full = true, cause = e) else Away(p, e)
                val kept = (store.size(p) - at).coerceIn(0L, left.toLong()).toInt()
                o += kept; left -= kept; part += kept; written += kept
                if (part < RecordFile.FILE_LIMIT) throw WriteFailed(e.message ?: "write failed", full = store.free(p) in 1 until RecordFile.MIN_FREE, cause = e)
                full = true
            }
        }
    }

    private fun room(place: String) {
        if (!store.isNet(place) && store.free(place) in 1 until RecordFile.MIN_FREE) { drop(); throw WriteFailed("no space left", full = true) }
    }

    private fun next(): OutputStream {
        val last = places.lastOrNull()
        if (last != null && !full) {
            room(last)
            try { return store.open(last, append = true).also { out = it } } catch (e: NoAppend) { full = true } catch (e: IOException) {
                throw if (store.isNet(last)) Away(last, e) else WriteFailed(e.message ?: "cannot write the file", cause = e)
            }
        }
        val p = store.place(places.size, ext, false)
        room(p)
        val s = try { store.open(p, append = false) } catch (e: WriteFailed) { throw e } catch (e: IOException) { throw if (store.isNet(p)) Away(p, e) else WriteFailed(e.message ?: "cannot create the file", cause = e) }
        out = s; full = false
        before += part; part = 0
        synchronized(list) { list += p }
        store.changed(places)
        return s
    }

    private fun drop() { val s = out; out = null; try { s?.close() } catch (_: Exception) {} }

    /** What is buffered is written; false when it could not be ([measure] then says what there is). */
    fun close(): Boolean { val s = out ?: return true; out = null; return try { s.close(); true } catch (_: Exception) { false } }

    private companion object { const val CHECK_EVERY = 8L shl 20 }
}

/** What the server's answer to "the rest of the file, please" means. */
internal object Resume {
    enum class Way { /** the rest, from where the file stops */ ON, /** the whole file, from its first byte */ WHOLE, /** what is there is of no use: asked again from the start */ AGAIN, /** a page, a playlist: no file */ NO_FILE,
        /** the whole of something else: the short clip of a panel at its limit, most often */ OTHER }

    /** "bytes 100-199/1000": the first byte and the whole size (-1: not said), null when it says nothing of the kind */
    fun range(h: String?): Pair<Long, Long>? = h?.let { Regex("bytes\\s+(\\d+)-\\d*/(\\d+|\\*)", RegexOption.IGNORE_CASE).find(it) }?.let { m ->
        (m.groupValues[1].toLongOrNull() ?: return null) to (m.groupValues[2].toLongOrNull() ?: -1)
    }

    /** [have] bytes are there of a file of [total] (0: not known) in its version [tag]; the answer: its [code], Content-Range, length, version, type and first bytes */
    fun way(have: Long, total: Long, tag: String?, code: Int, contentRange: String?, length: Long, newTag: String?, type: String?, head: ByteArray): Way {
        if (isPlaylist(type, head) || isPage(type, head) && !(code == 206 && have > 0)) return Way.NO_FILE
        if (code == 206) {
            val (from, whole) = range(contentRange) ?: return if (have == 0L) Way.WHOLE else Way.AGAIN
            if (from != have || total > 0 && whole > 0 && whole != total || tag != null && newTag != null && tag != newTag) return Way.AGAIN
            return Way.ON
        }
        return if (have > 0 && total > 0 && length > 0 && length != total) Way.OTHER else Way.WHOLE
    }

    private fun text(head: ByteArray) = String(head, Charsets.ISO_8859_1).trimStart('\uFEFF', '\u00EF', '\u00BB', '\u00BF', ' ', '\r', '\n', '\t')
    fun isPlaylist(type: String?, head: ByteArray): Boolean {
        val t = type?.lowercase().orEmpty()
        return "mpegurl" in t || "dash+xml" in t || text(head).let { it.startsWith("#EXTM3U") || it.startsWith("<MPD") || it.startsWith("<?xml") && "<MPD" in it }
    }
    private fun isPage(type: String?, head: ByteArray): Boolean = text(head).lowercase().let { it.startsWith("<!doctype") || it.startsWith("<html") } ||
        type?.lowercase()?.let { it.startsWith("text/html") || it.startsWith("application/json") } == true && !video(head)

    private fun video(h: ByteArray): Boolean = h.size > 8 && (h[0] == 0x47.toByte() || String(h, 4, 4, Charsets.ISO_8859_1) == "ftyp" ||
        h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() || String(h, 0, 4, Charsets.ISO_8859_1) == "RIFF")

    /** the bytes a film of [seconds] cannot be under (64 kbit/s), 0 when it is short or its length is not known; two hours at most count, lists err */
    fun least(seconds: Int): Long = if (seconds < 600) 0 else minOf(seconds, 7_200) * 8_000L

    /** the version to ask the rest of: a strong ETag, else the date; null when the server names none */
    fun tagOf(etag: String?, lastModified: String?): String? = etag?.trim()?.takeIf { it.startsWith("\"") } ?: lastModified?.trim()?.takeIf { it.isNotEmpty() }

    private val KINDS = setOf("mkv", "mp4", "avi", "ts", "m4v", "mov", "webm", "mpg", "mpeg", "wmv", "flv", "m2ts", "vob", "3gp", "divx", "ogm", "ogv", "asf")

    /** What the file is called after its dot: as the server names it, else its address, else its kind. */
    fun ext(address: String, disposition: String?, type: String?): String {
        fun of(name: String?) = name?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in KINDS }
        return of(disposition?.substringAfter("filename=", "")?.substringBefore(';')?.trim()?.trim('"')) ?: of(address.substringBefore('?').substringBefore('#').substringAfterLast('/')) ?:
            when (type?.substringBefore(';')?.trim()?.lowercase()) {
                "video/x-matroska" -> "mkv"; "video/x-msvideo", "video/avi" -> "avi"; "video/mp2t" -> "ts"; "video/webm" -> "webm"; "video/quicktime" -> "mov"; "video/x-ms-wmv" -> "wmv"; else -> "mp4"
            }
    }
}

/**
 * One film or episode copied to [file], one connection at a time ([once]): the first one from its first byte, the next
 * ones for the rest (Range, with If-Range), from its start again when the server gives no rest or the file changed there.
 * [address] is asked before each connection (a portal's link is good for one); its "|Header=value" are sent. [cut]
 * ends the connection from another thread. Nothing here needs Android: tests run it against a local server.
 */
internal class DownloadStream(
    private val address: () -> String, private val headers: Map<String, String>?, private val file: DownloadFile,
    /** what is known of the whole file from before: its size (0: nothing) and its version */
    total: Long = 0, tag: String? = null,
    /** the size and the version, as the server just said them */
    private val source: (total: Long, tag: String?) -> Unit = { _, _ -> },
    /** called now and then while it comes */
    private val progress: () -> Unit = {},
    /** fewer bytes than this are not the film but what a panel sends in its place ([Resume.least]); 0: not known */
    private val least: Long = 0,
) {
    enum class End { DONE, /** asked for again after [Step.waitMs] */ AGAIN, /** [cut] */ CUT, /** refused for good, or nothing came of many attempts */ REFUSED,
        /** the file cannot be written */ WRITE, /** the storage does not answer */ AWAY, /** a playlist or a page */ NO_FILE }
    class Step(val end: End, val waitMs: Long = 0, val error: Exception? = null)

    var total = total; private set
    private var tag = tag
    /** connections in a row that brought nothing worth it */
    private var attempt = 0
    private var others = 0
    /** the most there ever was: what is received again after a new start is no progress */
    private var best = 0L
    @Volatile private var stopped = false
    private var conn: HttpURLConnection? = null
    private val lock = Object()
    private var host = ""

    fun cut() {
        val c = synchronized(lock) { if (stopped) return; stopped = true; conn }
        if (c == null) return
        ConnGate.leaving(host)
        // closing a secure socket writes to the network: not on the UI thread
        Thread({ try { Http.close(c) } finally { ConnGate.left(host) } }, "dl-cut").apply { isDaemon = true }.start()
    }

    /** One connection, as far as it goes. */
    fun once(): Step {
        if (stopped) return Step(End.CUT)
        val s = try {
            val have = file.measure()
            if (total in 1..have) { if (have == total) return Step(End.DONE); file.clear() }
            fetch()
        } catch (e: DownloadFile.Away) { Step(End.AWAY, error = e) } catch (e: WriteFailed) { Step(End.WRITE, error = e) } catch (e: Http.Status) {
            // nothing after the last byte, which should not have been asked for: the size was wrong
            if (e.code == 416) { file.clear(); failed(null, e) } else failed(e.code, e)
        } catch (e: Exception) { failed(null, e) }
        file.close()
        return if (stopped && s.end != End.DONE) Step(End.CUT) else s
    }

    private fun failed(code: Int?, e: Exception?): Step {
        if (file.written > best + Recorder.GOOD_BYTES) { best = file.written; attempt = 0 }
        val wait = if (++attempt > TRIES) null else Recorder.nextDelay(code, attempt)
        return if (wait == null) Step(End.REFUSED, error = e) else Step(End.AGAIN, wait, e)
    }

    private fun fetch(): Step {
        val (url, pipe) = address().let { a -> if ('|' in a) com.thoxy.teluma.data.M3u.splitHeaders(a) else a to emptyMap() }
        if (!url.startsWith("http", true) || url.substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".mpd") }) return Step(End.NO_FILE)
        val have = file.written
        val h = LinkedHashMap<String, String>()
        headers?.let { h.putAll(it) }; h.putAll(pipe)
        if (have > 0) { h["Range"] = "bytes=$have-"; tag?.let { h["If-Range"] = it } }
        host = try { URL(url).host.orEmpty() } catch (_: Exception) { "" }
        // never beside a connection this device is still closing to that server
        ConnGate.settle(host, ConnGate.SCARCE_WAIT_MS)
        var c: HttpURLConnection? = null
        try {
            var at = url
            c = Http.open(url, READ_MS, h, compressed = false, landed = { at = it }, made = { x -> synchronized(lock) { conn = x; if (stopped) throw IOException("stopped") } })
            return body(c, at, Http.input(c), have)
        } finally {
            val mine = synchronized(lock) { conn = null; !stopped }
            if (mine && c != null) { ConnGate.leaving(host); try { Http.close(c) } finally { ConnGate.left(host) } }
        }
    }

    private fun body(c: HttpURLConnection, at: String, i: InputStream, have: Long): Step {
        val buf = ByteArray(128 * 1024)
        var n = 0
        while (n < 512) { val k = i.read(buf, n, buf.size - n); if (k < 0) break; n += k }
        val length = c.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1
        val range = c.getHeaderField("Content-Range")
        val newTag = Resume.tagOf(c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"))
        when (Resume.way(have, total, tag, c.responseCode, range, length, newTag, c.contentType, buf.copyOf(minOf(n, 512)))) {
            Resume.Way.NO_FILE -> return Step(End.NO_FILE)
            Resume.Way.AGAIN -> { file.clear(); total = 0; tag = null; source(0, null); return failed(null, IOException("the file changed")) }
            // (said again and again: it is the file now, unless it is far shorter: a panel's clip, and what is there stays)
            Resume.Way.OTHER -> { if (++others < 3 || length < total / 2) return failed(null, IOException("$length bytes, not $total")); file.clear() }
            Resume.Way.WHOLE -> if (have > 0) file.clear()
            Resume.Way.ON -> {}
        }
        // the clip that says "too many connections", or "expired": asked for again, never kept as the film
        if (have == 0L && length in 1 until least) return failed(null, IOException("$length bytes: too short for it"))
        others = 0
        val from = file.written
        val whole = if (from > 0) Resume.range(range)?.second?.takeIf { it > 0 } ?: total else Resume.range(range)?.second?.takeIf { it > 0 } ?: length.coerceAtLeast(0)
        if (from == 0L) file.ext = Resume.ext(at, c.getHeaderField("Content-Disposition"), c.contentType)
        val version = if (from > 0) newTag ?: tag else newTag
        if (whole != total || version != tag) { total = whole; tag = version; source(whole, version) }
        // the room for all of it, before its first byte
        file.free().let { if (it > 0 && total > 0 && it < total - from + RecordFile.MIN_FREE) throw WriteFailed("${total - from} bytes to come, $it left", full = true) }
        var told = System.nanoTime()
        while (true) {
            if (n > 0) {
                file.write(buf, 0, if (total > 0) minOf(n.toLong(), total - file.written).toInt() else n)
                if (System.nanoTime() - told > 1_000_000_000L) { told = System.nanoTime(); progress() }
            }
            if (stopped) return Step(End.CUT)
            if (total > 0 && file.written >= total) break
            n = i.read(buf)
            if (n < 0) break
        }
        progress()
        // cut on the way: the rest is asked for
        if (file.written == 0L || total > 0 && file.written < total) return failed(null, IOException("${file.written} of $total bytes"))
        if (file.written < least && total <= 0) { val n0 = file.written; file.clear(); return failed(null, IOException("$n0 bytes: too short for it")) }
        // what a network storage still had to write is there too
        val got = file.written
        if (!file.close() || file.measure() < got) return Step(End.AWAY)
        return Step(End.DONE)
    }

    private companion object {
        const val READ_MS = 30_000
        /** this many connections in a row for nothing: it is left there until the user, or the next start, asks again */
        const val TRIES = 30
    }
}
