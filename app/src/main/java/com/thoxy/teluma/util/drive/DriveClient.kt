package com.thoxy.teluma.util.drive

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.list
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.data.s
import com.thoxy.teluma.util.remote.NoAppend
import com.thoxy.teluma.util.remote.RemoteEntry
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** What Drive answered instead of doing it; [reason] is its own word for it. */
open class DriveException(val code: Int, val reason: String, m: String) : IOException(m)
/** no room left in the account's storage */
class DriveFull(m: String) : DriveException(403, "storageQuotaExceeded", m)

/**
 * Google Drive (v3) as a [RemoteFs], over plain HTTP. Its root is a folder [folder] made in My Drive: with the scope
 * drive.file this app sees only what it made itself. Paths are turned into Drive's numbers one folder after the other
 * (remembered a few minutes). A file cannot be appended to ([NoAppend]), and a name may be there twice: the latest one
 * counts, a file written again takes the place of the others once it is whole. One for the process, any thread.
 */
internal class DriveClient(private val base: () -> String, private val agent: String, private val token: (refused: String?) -> String,
                           /** the words for "no room" */ private val fullText: () -> String, private val folder: String = "Teluma", private val pause: (Long) -> Unit = { Thread.sleep(it) }) : RemoteFs {
    class Item(val id: String, val name: String, val dir: Boolean, val size: Long, val mtime: Long)

    private val api get() = base() + "/drive/v3"
    private val uploads get() = base() + "/upload/drive/v3"
    private class Known(val id: String, val at: Long)
    private val folders = ConcurrentHashMap<String, Known>()

    /** another account: nothing known of the one before */
    fun forget() = folders.clear()

    // ---- one question

    private fun open(method: String, url: String, t: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method; connectTimeout = 15_000; readTimeout = 60_000; instanceFollowRedirects = false
        setRequestProperty("User-Agent", agent); setRequestProperty("Authorization", "Bearer $t")
        // (what is read is a video or a few lines)
        setRequestProperty("Accept-Encoding", "identity")
    }

    private fun codeOf(c: HttpURLConnection) = try { c.responseCode } catch (e: java.net.HttpRetryException) { e.responseCode() }

    private fun error(c: HttpURLConnection, code: Int): DriveException {
        val t = try { c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty() } catch (_: IOException) { "" }
        val e = runCatching { Json.parse(t) }.getOrNull().obj()?.get("error").obj()
        val reason = e?.get("errors").list()?.firstOrNull().obj()?.s("reason").orEmpty()
        return if (code == 403 && reason in NO_ROOM) DriveFull(fullText()) else DriveException(code, reason, e?.s("message") ?: "HTTP $code")
    }

    private fun rest(ms: Long) = try { pause(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("stopped") }

    /** [body]: what is sent (its length, then its bytes); [read] gets a connection answered with 2xx or 308. */
    private fun <T> call(method: String, url: String, headers: Map<String, String> = emptyMap(), length: Long = -1, tries: Int = TRIES, body: ((OutputStream) -> Unit)? = null, read: (HttpURLConnection, Int) -> T): T {
        var refused: String? = null
        var n = 0
        while (true) {
            val t = token(refused)
            val c = open(method, url, t)
            var ok = false
            try {
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                if (length >= 0) { c.doOutput = true; c.setFixedLengthStreamingMode(length); c.outputStream.use { body?.invoke(it) } }
                val code = codeOf(c)
                if (code in 200..299 || code == RESUME) return read(c, code).also { ok = true }
                val e = error(c, code)
                // the token is too old for it: a new one, once
                if (code == 401 && refused == null) { refused = t; continue }
                if (!busy(e) || ++n >= tries) throw e
            } catch (e: IOException) {
                if (e is DriveException || e is InterruptedIOException && e !is java.net.SocketTimeoutException || ++n >= tries) throw e
            } finally { if (!ok) c.disconnect() }
            rest(500L shl n)
        }
    }

    private fun text(c: HttpURLConnection) = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    private fun json(c: HttpURLConnection) = Json.parse(text(c)).obj() ?: throw IOException("bad answer")
    private fun json(method: String, url: String, what: Map<String, Any?>? = null): Map<String, Any?> {
        val b = what?.let { Json.write(it).toString().toByteArray() }
        return call(method, url, if (b != null) mapOf("Content-Type" to "application/json; charset=UTF-8") else emptyMap(), b?.size?.toLong() ?: -1, body = { o -> b?.let { o.write(it) } }) { c, _ -> json(c) }
    }

    private fun q(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun word(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

    private fun item(m: Map<String, Any?>) = Item(m.s("id") ?: throw IOException("bad answer"), m.s("name").orEmpty(), m.s("mimeType") == DIR, m.s("size")?.toLongOrNull() ?: 0, time(m.s("modifiedTime")))

    private fun query(what: String): List<Item> {
        val out = ArrayList<Item>()
        var page: String? = null
        do {
            val m = json("GET", "$api/files?q=${q("$what and trashed = false")}&pageSize=1000&orderBy=createdTime&fields=${q("nextPageToken,files($FIELDS)")}" + (page?.let { "&pageToken=${q(it)}" } ?: ""))
            m["files"].list()?.forEach { f -> f.obj()?.let { out += item(it) } }
            page = m.s("nextPageToken")
        } while (page != null)
        return out
    }

    // ---- paths

    private fun split(path: String) = path.split('/').filter { it.isNotEmpty() }
    private fun parent(path: String) = split(path).dropLast(1).joinToString("/")

    /** the number of a folder of this app ([make]: made when it is not there), null: there is none */
    private fun dir(path: String, make: Boolean): String? {
        var id = "root"; var at = ""
        for (n in listOf(folder) + split(path)) {
            at += "/$n"
            val k = folders[at]
            if (k != null && System.nanoTime() - k.at < KNOWN_NS) { id = k.id; continue }
            val f = query("name = ${word(n)} and ${word(id)} in parents and mimeType = '$DIR'").firstOrNull { it.name == n }
            id = f?.id ?: if (!make) return null else item(json("POST", "$api/files?fields=${q(FIELDS)}", mapOf("name" to n, "mimeType" to DIR, "parents" to listOf(id)))).id
            folders[at] = Known(id, System.nanoTime())
        }
        return id
    }

    private fun named(path: String): List<Item> {
        val n = split(path).lastOrNull() ?: return emptyList()
        val d = dir(parent(path), false) ?: return emptyList()
        return query("name = ${word(n)} and ${word(d)} in parents").filter { it.name == n }.sortedByDescending { it.mtime }
    }

    private fun find(path: String) = named(path).firstOrNull()

    override fun list(path: String): List<RemoteEntry> {
        val d = dir(path, false) ?: if (split(path).isEmpty()) return emptyList() else throw FileNotFoundException(path)
        return query("${word(d)} in parents").sortedByDescending { it.mtime }.distinctBy { it.name }.map { RemoteEntry(it.name, it.dir, it.size, it.mtime) }
    }

    override fun stat(path: String): RemoteEntry? =
        if (split(path).isEmpty()) RemoteEntry("", true, 0, 0) else find(path)?.let { RemoteEntry(it.name, it.dir, it.size, it.mtime) }

    override fun mkdirs(path: String) { dir(path, true) }

    override fun delete(path: String) {
        for (f in named(path)) { drop(f.id); if (f.dir) folders.clear() }
    }

    private fun drop(id: String) { try { call("DELETE", "$api/files/${q(id)}") { _, _ -> } } catch (e: DriveException) { if (e.code != 404) throw e } }

    override fun rename(from: String, to: String) {
        val f = find(from) ?: throw FileNotFoundException(from)
        val a = dir(parent(from), false); val b = dir(parent(to), true)
        val b0 = Json.write(mapOf("name" to split(to).last())).toString().toByteArray()
        // (HttpURLConnection knows no PATCH)
        call("POST", "$api/files/${q(f.id)}" + (if (a != b) "?addParents=${q(b!!)}&removeParents=${q(a!!)}" else ""), mapOf("Content-Type" to "application/json; charset=UTF-8", "X-HTTP-Method-Override" to "PATCH"),
            b0.size.toLong(), body = { it.write(b0) }) { c, _ -> text(c) }
        if (f.dir) folders.clear()
    }

    /** bytes left in the account's storage; -1: as much as wanted */
    fun free(): Long {
        val m = json("GET", "$api/about?fields=storageQuota")["storageQuota"].obj() ?: return -1
        val limit = m.s("limit")?.toLongOrNull() ?: return -1
        return (limit - (m.s("usage")?.toLongOrNull() ?: 0)).coerceAtLeast(0)
    }

    // ---- reading

    /** The bytes of a file from one place on, asked for again when the connection is cut; one thread. */
    private inner class Reader(val path: String, var at: Long) : InputStream() {
        private val f = find(path) ?: throw FileNotFoundException(path)
        private var i: InputStream? = null
        private var c: HttpURLConnection? = null
        private fun start(): InputStream {
            i?.let { return it }
            return call("GET", "$api/files/${q(f.id)}?alt=media", if (at > 0) mapOf("Range" to "bytes=$at-") else emptyMap()) { x, code ->
                if (at > 0 && code != 206) throw IOException("no range")
                c = x; x.inputStream
            }.also { i = it }
        }
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var n = 0
            while (true) {
                if (at >= f.size) return -1
                val k = try { start().read(b, off, len) } catch (e: IOException) { if (++n >= 3) throw e; -1 }
                if (k > 0) { at += k; return k }
                close()
                if (k < 0 && ++n >= 3) throw IOException("cut at $at of ${f.size}")
            }
        }
        /** at [to], by reading on when it is just ahead */
        fun seek(to: Long): Boolean {
            if (to == at) return true
            if (i == null) { at = to; return true }
            if (to < at || to - at > 512 * 1024) return false
            val b = ByteArray(32 * 1024)
            while (at < to) if (read(b, 0, minOf(b.size.toLong(), to - at).toInt()) < 0) return false
            return true
        }
        // (not by reading what is left of it: it may be gigabytes)
        override fun close() { c?.disconnect(); c = null; i = null }
    }

    override fun openRead(path: String, offset: Long): InputStream = Reader(path, offset)

    /** Random access for one user of the storage: a player reads on most of the time, over one connection. */
    inner class Random : java.io.Closeable {
        private var r: Reader? = null
        @Synchronized fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int): Int {
            val o = r?.takeIf { it.path == path && it.seek(offset) } ?: run { r?.close(); r = null; Reader(path, offset).also { r = it } }
            var n = 0
            while (n < len) { val k = o.read(buf, off + n, len - n); if (k < 0) break; n += k }
            return if (n == 0) -1 else n
        }
        @Synchronized override fun close() { r?.close(); r = null }
    }

    private val shared = Random()
    override fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int) = shared.read(path, offset, buf, off, len)
    override fun close() = shared.close()

    // ---- writing

    /** an upload that Drive keeps for a week: what it was given is there, whatever becomes of the connection */
    class Session(val url: String)
    /** how far it is: the next byte wanted, or the whole file */
    class Step(val next: Long, val done: Item? = null)

    fun begin(path: String): Session {
        val n = split(path).lastOrNull() ?: throw IOException("no name")
        fun ask(): Session {
            val b = Json.write(mapOf("name" to n, "parents" to listOf(dir(parent(path), true)))).toString().toByteArray()
            return call("POST", "$uploads/files?uploadType=resumable&fields=${q(FIELDS)}", mapOf("Content-Type" to "application/json; charset=UTF-8", "X-Upload-Content-Type" to "application/octet-stream"),
                b.size.toLong(), body = { it.write(b) }) { c, _ -> val u = c.getHeaderField("Location"); text(c); Session(u ?: throw IOException("no address to upload to")) }
        }
        // (the folder was deleted meanwhile)
        return try { ask() } catch (e: DriveException) { if (e.code != 404) throw e; folders.clear(); ask() }
    }

    private fun step(c: HttpURLConnection, code: Int): Step =
        if (code == RESUME) Step(c.getHeaderField("Range")?.substringAfterLast('-')?.trim()?.toLongOrNull()?.plus(1) ?: 0) else Step(-1, item(json(c)))

    /** What the server has of it ([total] below 0: not known yet). A [DriveException] 404 or 410: the session is gone. */
    fun where(s: Session, total: Long = -1): Step = call("PUT", s.url, mapOf("Content-Range" to "bytes */${if (total < 0) "*" else "$total"}"), 0, read = ::step)

    /** Sends the [len] bytes at [from], a multiple of [UNIT] unless they are the last ones ([total] is then known). Tried once: [where] says what came through. */
    fun put(s: Session, from: Long, len: Long, total: Long, body: (OutputStream) -> Unit): Step {
        val range = if (len == 0L) "bytes */$total" else "bytes $from-${from + len - 1}/${if (total < 0) "*" else "$total"}"
        return call("PUT", s.url, mapOf("Content-Range" to range, "Content-Type" to "application/octet-stream"), len, tries = 1, body = body, read = ::step)
    }

    /** The upload is whole: the files of that name from before leave. */
    fun replaced(path: String, by: Item) { for (o in named(path)) if (o.id != by.id && !o.dir) drop(o.id) }

    override fun openWrite(path: String, append: Boolean): OutputStream {
        if (append && (find(path)?.size ?: 0) > 0) throw NoAppend(path)
        return Direct(path, begin(path))
    }

    /** A small file (a backup) sent as it is written; whole and checked once closed, else that throws. */
    private inner class Direct(val path: String, val s: Session) : OutputStream() {
        private val buf = ByteArray(4 * UNIT)
        private var n = 0
        /** of the file: where [buf] starts */
        private var at = 0L
        private var closed = false
        private var failed: IOException? = null

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            failed?.let { throw it }
            var o = off; var left = len
            while (left > 0) {
                // (sent with the next byte only: the last chunk has to say it is the last)
                if (n == buf.size) send(false)
                val k = minOf(left, buf.size - n)
                System.arraycopy(b, o, buf, n, k); n += k; o += k; left -= k
            }
        }

        private fun send(last: Boolean): Item? {
            try {
                val total = if (last) at + n else -1L
                var from = 0
                var tries = 0
                while (true) {
                    val f = from
                    val r = try { put(s, at + f, (n - f).toLong(), total) { it.write(buf, f, n - f) } } catch (e: IOException) {
                        if (e is DriveException && !busy(e) || Thread.currentThread().isInterrupted || ++tries >= TRIES) throw e
                        rest(500L shl tries)
                        where(s, total)
                    }
                    if (r.done != null) return r.done
                    from = (r.next - at).toInt()
                    if (r.next < at || from > n) throw IOException("the upload went back to ${r.next}")
                    if (from == n) { if (last) throw IOException("not ended"); at += n; n = 0; return null }
                }
            } catch (e: IOException) { failed = e; throw e }
        }

        override fun close() {
            if (closed) return
            closed = true
            // half a file is not made one
            if (failed != null) return
            val size = at + n
            val f = send(true) ?: throw IOException("not ended")
            if (f.size != size) { drop(f.id); throw IOException("${f.size} of $size bytes") }
            replaced(path, f)
        }
    }

    companion object {
        /** what the length of every chunk but the last is a multiple of */
        const val UNIT = 256 * 1024
        private const val RESUME = 308
        private const val TRIES = 5
        private const val KNOWN_NS = 300_000_000_000L
        private const val DIR = "application/vnd.google-apps.folder"
        private const val FIELDS = "id,name,mimeType,size,modifiedTime"
        private val NO_ROOM = setOf("storageQuotaExceeded", "teamDriveFileLimitExceeded")

        /** asked again a little later: too many questions, or the server's own trouble */
        internal fun busy(e: DriveException) = e.code == 429 || e.code >= 500 || e.code == 408 || e.code == 403 && (e.reason == "rateLimitExceeded" || e.reason == "userRateLimitExceeded")

        private fun time(s: String?): Long = if (s == null) 0 else try { java.time.Instant.parse(s).toEpochMilli() } catch (_: Exception) { 0 }
    }
}
