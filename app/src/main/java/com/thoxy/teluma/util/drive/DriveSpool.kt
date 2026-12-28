package com.thoxy.teluma.util.drive

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.data.s
import com.thoxy.teluma.util.remote.NoAppend
import com.thoxy.teluma.util.remote.RemoteEntry
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * What a recording or a download writes to Drive: each file is written on the device first ([dir]) and sent from there
 * while it is written, and leaves the device only once Drive has the whole of it. So nothing is lost when Drive is slow,
 * away or full, nor when the app is closed: what is left is sent later ([start]). Until then the file is read from here.
 * One thread sends, one file after the other. Nothing here needs Android.
 */
internal class DriveSpool(
    private val dir: File, private val client: DriveClient,
    /** something is being sent (true), or there is nothing to do for now */
    private val working: (Boolean) -> Unit = {},
    /** a file does not leave: why, once for each reason */
    private val stuck: (IOException) -> Unit = {},
    /** how long a file that was closed may still be gone on with, before its end is told */
    private val lingerMs: Long = 60_000, private val waits: (Long) -> Long = { it },
    private val chunk: Long = 8L shl 20,
) {
    private inner class Entry(val id: Long, val path: String) {
        val file = File(dir, "$id.part")
        val note = File(dir, "$id.json")
        var session: String? = null
        var writers = 0
        /** since when nobody writes it */
        var closedAt = System.nanoTime()
        /** its end is being told, or was: nothing more goes in */
        var ending = false
        var gone = false
        /** bytes Drive has; below 0: to be asked */
        var sent = -1L

        fun save() {
            val t = File(dir, "$id.tmp")
            t.writeText(Json.write(mapOf("path" to path, "session" to session)).toString())
            if (!t.renameTo(note)) throw IOException("cannot write ${note.name}")
        }
    }

    private val lock = Object()
    private val entries = LinkedHashMap<String, Entry>()
    private var last = 0L
    private var thread: Thread? = null
    @Volatile private var movedAt = 0L
    /** Drive said it is full; when */
    @Volatile var fullAt = 0L; private set
    private var said: String? = null

    init {
        dir.listFiles().orEmpty().filter { it.name.endsWith(".json") }.mapNotNull { f -> f.name.removeSuffix(".json").toLongOrNull() }.sorted().forEach { id ->
            last = maxOf(last, id)
            val m = runCatching { Json.parse(File(dir, "$id.json").readText()) }.getOrNull().obj()
            val p = m?.s("path")
            if (p != null && File(dir, "$id.part").exists()) entries[p] = Entry(id, p).also { it.session = m.s("session") }
        }
    }

    private fun entry(path: String) = synchronized(lock) { entries[path.trim('/')] }

    /** bytes still on the device only */
    val pending: Long get() = synchronized(lock) { entries.values.sumOf { (it.file.length() - it.sent.coerceAtLeast(0)).coerceAtLeast(0) } }
    /** sending, and it goes forward: the process is worth keeping alive */
    val busy: Boolean get() = synchronized(lock) { entries.isNotEmpty() && thread != null } && System.nanoTime() - movedAt < 600_000_000_000L

    /** what is left from before is sent */
    fun start() = synchronized(lock) {
        if (entries.isEmpty()) return@synchronized
        movedAt = System.nanoTime()
        if (thread == null) thread = Thread({ serve() }, "drive").apply { isDaemon = true; start() } else lock.notifyAll()
    }

    fun size(path: String): Long? = entry(path)?.file?.length()

    /** the files on the device that belong to folder [path] */
    fun list(path: String): List<RemoteEntry> = synchronized(lock) {
        entries.values.filter { it.path.substringBeforeLast('/', "") == path.trim('/') }.map { RemoteEntry(it.path.substringAfterLast('/'), false, it.file.length(), it.file.lastModified()) }
    }

    fun open(path: String): RandomAccessFile? = entry(path)?.let { try { RandomAccessFile(it.file, "r") } catch (_: IOException) { null } }

    /** Writes [path] from its start, or goes on at its end ([append]) while it is still here; else [NoAppend]. */
    fun write(path: String, append: Boolean): OutputStream {
        val p = path.trim('/')
        val e = synchronized(lock) {
            val old = entries[p]
            if (append) {
                if (old == null || old.ending) throw NoAppend(p)
                old.writers++; old
            } else {
                old?.let { drop(it) }
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot make $dir")
                last = maxOf(last + 1, System.currentTimeMillis())
                Entry(last, p).also { n -> n.file.createNewFile(); n.save(); n.writers = 1; entries[p] = n }
            }
        }
        val out = try { java.io.FileOutputStream(e.file, true) } catch (x: IOException) { closed(e); throw x }
        start()
        return object : OutputStream() {
            private var since = 0L
            private var open = true
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (since >= 8L shl 20) { since = 0; if (dir.usableSpace in 1 until MIN_FREE) throw DriveFull("no space left"); synchronized(lock) { lock.notifyAll() } }
                out.write(b, off, len); since += len
            }
            override fun close() { if (!open) return; open = false; try { out.close() } finally { closed(e) } }
        }
    }

    private fun closed(e: Entry) = synchronized(lock) { e.writers--; e.closedAt = System.nanoTime(); lock.notifyAll() }

    /** Forgets [path], sent or not; true when it was here. */
    fun delete(path: String): Boolean = synchronized(lock) { entries[path.trim('/')]?.let { drop(it); true } ?: false }

    private fun drop(e: Entry) { e.gone = true; entries.remove(e.path, e); e.note.delete(); e.file.delete(); lock.notifyAll() }

    // ---- sending

    private fun serve() {
        var fails = 0
        var on = false
        try {
            while (true) {
                val e = synchronized(lock) {
                    var next: Entry? = null
                    while (next == null) {
                        if (entries.isEmpty()) { thread = null; return }
                        next = entries.values.firstOrNull { ready(it) }
                        if (next == null) { if (on) { on = false; lock.notifyAll(); working(false) }; lock.wait(1_000) }
                    }
                    next
                }
                if (!on) { on = true; working(true) }
                try {
                    send(e)
                    fails = 0; said = null; fullAt = 0
                } catch (x: IOException) {
                    if (e.gone) continue
                    e.sent = -1
                    if (x is DriveFull) fullAt = System.currentTimeMillis()
                    val why = x.javaClass.simpleName + ((x as? DriveException)?.code ?: "")
                    if (why != said && (x is DriveException || x is SignedOut)) { said = why; stuck(x) }
                    val ms = if (x is DriveFull || x is SignedOut) 900_000L else minOf(300_000L, 2_000L shl fails.coerceAtMost(8))
                    fails++
                    on = false; working(false)
                    synchronized(lock) { val end = System.nanoTime() + waits(ms) * 1_000_000; while (!e.gone) { val left = (end - System.nanoTime()) / 1_000_000; if (left <= 0) break; lock.wait(left) } }
                }
            }
        } finally { synchronized(lock) { if (thread === Thread.currentThread()) thread = null }; working(false) }
    }

    private fun over(e: Entry) = e.writers == 0 && System.nanoTime() - e.closedAt >= lingerMs * 1_000_000
    /** a whole chunk and more is there, or the rest of a file that is over */
    private fun ready(e: Entry) = e.sent < 0 && e.session != null || e.file.length() > e.sent.coerceAtLeast(0) + chunk || over(e)

    private fun send(e: Entry) {
        val s = e.session?.let { DriveClient.Session(it) } ?: client.begin(e.path).also { n -> synchronized(lock) { if (e.gone) return; e.session = n.url; e.save() }; e.sent = 0 }
        try {
            if (e.sent < 0) { val w = client.where(s); if (w.done != null) return finished(e, w.done); e.sent = w.next }
            // the last chunk says how long the file is: from then on nothing goes in
            val (len, total) = synchronized(lock) {
                if (e.gone) return
                val size = e.file.length()
                if (e.sent > size) throw DriveException(410, "shorter", "the file is shorter than what was sent")
                if (size - e.sent > chunk) chunk to -1L
                else if (over(e)) { e.ending = true; size - e.sent to size }
                else return
            }
            val from = e.sent
            val r = client.put(s, from, len, total) { o ->
                RandomAccessFile(e.file, "r").use { f ->
                    f.seek(from)
                    val b = ByteArray(64 * 1024)
                    var left = len
                    while (left > 0) { if (e.gone) throw IOException("deleted"); val k = f.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (k < 0) throw IOException("cut"); o.write(b, 0, k); left -= k; movedAt = System.nanoTime() }
                }
            }
            movedAt = System.nanoTime()
            if (r.done != null) finished(e, r.done) else e.sent = r.next
        } catch (x: DriveException) {
            // that upload is no more: from the start, with what is here
            if (x.code == 404 || x.code == 410 || x.code == 400) synchronized(lock) { if (!e.gone) { e.session = null; e.sent = -1; e.save() } }
            throw x
        }
    }

    private fun finished(e: Entry, f: DriveClient.Item) {
        val size = e.file.length()
        if (f.size != size) { synchronized(lock) { if (!e.gone) { e.session = null; e.sent = -1; e.save() } }; throw IOException("${f.size} of $size bytes") }
        try { client.replaced(e.path, f) } catch (_: IOException) { /* the latest one counts anyway */ }
        val wanted = synchronized(lock) { (!e.gone).also { if (it) drop(e) } }
        // deleted while its last bytes were on their way
        if (!wanted) client.delete(e.path)
    }

    /** the storage as the rest of the app sees it: what is still on the device, then Drive; one for each user */
    fun view(): RemoteFs = object : RemoteFs {
        private val far = client.Random()
        private val near = HashMap<String, RandomAccessFile>()
        override fun list(path: String): List<RemoteEntry> {
            val here = this@DriveSpool.list(path)
            return here + (try { client.list(path) } catch (e: java.io.FileNotFoundException) { if (here.isEmpty()) throw e; emptyList() }).filter { f -> here.none { it.name == f.name } }
        }
        override fun stat(path: String) = size(path)?.let { RemoteEntry(path.substringAfterLast('/'), false, it, 0) } ?: client.stat(path)
        override fun openRead(path: String, offset: Long): InputStream = this@DriveSpool.open(path)?.let { f -> f.seek(offset); java.io.FileInputStream(f.fd).let { i -> object : java.io.FilterInputStream(i) { override fun close() = f.close() } } } ?: client.openRead(path, offset)
        override fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int): Int {
            val f = synchronized(near) { near[path] ?: this@DriveSpool.open(path)?.also { near[path] = it } } ?: return far.read(path, offset, buf, off, len)
            return synchronized(f) { f.seek(offset); f.read(buf, off, len) }
        }
        override fun openWrite(path: String, append: Boolean) = client.openWrite(path, append)
        override fun mkdirs(path: String) = client.mkdirs(path)
        override fun delete(path: String) { if (!this@DriveSpool.delete(path)) client.delete(path) }
        override fun rename(from: String, to: String) = client.rename(from, to)
        override fun close() { far.close(); synchronized(near) { near.values.forEach { it.close() }; near.clear() } }
    }

    private companion object { const val MIN_FREE = 100L shl 20 }
}
