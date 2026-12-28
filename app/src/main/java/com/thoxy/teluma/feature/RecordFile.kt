package com.thoxy.teluma.feature

import com.thoxy.teluma.util.remote.NoAppend
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream

/** The recording's own file cannot be written (not the provider's fault: nothing is to be asked of it again); [full]: no room left. */
class WriteFailed(message: String, val full: Boolean = false, cause: Throwable? = null) : IOException(message, cause)

/**
 * What a recording writes to: one file, or several that follow each other byte for byte ("parts": together they are
 * the recording, [RecordingProvider] reads them as one). A new part starts when the file reached what its file
 * system can hold (4 GB on a FAT32 stick), or what its storage wants at most ([Store.limit]), and when the network storage no longer answers (the recording goes on on the
 * device). Files are only made with the first byte. Every failure left is a [WriteFailed].
 */
class RecordFile(parts: List<String>, private val store: Store) : OutputStream() {
    /** Where the parts are (the device, a network storage; the tests' own). */
    interface Store {
        /** the place of part [n] (0: the first), a file of the kind [ext]; [device]: not on the network storage, which failed */
        fun place(n: Int, ext: String, device: Boolean): String
        fun isNet(place: String): Boolean
        fun open(place: String, append: Boolean): OutputStream
        /** bytes of the file, below 0 when not known */
        fun size(place: String): Long
        /** bytes left where [place] is; 0 or below: not known */
        fun free(place: String): Long
        /** the network storage of [place] was given up */
        fun lost(place: String) {}
        /** a part was added */
        fun changed(places: List<String>) {}
        fun delete(place: String) {}
        /** the largest part to write at [place], when its storage wants smaller ones than it could hold */
        fun limit(place: String): Long = Long.MAX_VALUE
    }

    private val list = ArrayList(parts)
    /** the parts, in the order they play */
    val places: List<String> get() = synchronized(list) { list.toList() }
    private val before = parts.map { store.size(it).coerceAtLeast(0) }
    /** bytes of the whole recording */
    @Volatile var size = before.sum(); private set
    /** the kind of file, known before the first byte ("ts", "mp4") */
    @Volatile var ext = "ts"
    /** what the player follows to show the channel while it is recorded ([RecordWatch]) */
    internal val tail = RecordTail(size).also { t -> var at = 0L; parts.forEachIndexed { i, p -> t.part(p, at); at += before[i] } }
    private var flushed = 0L

    private var out: OutputStream? = null
    /** bytes of the part being written */
    private var part = 0L
    private var limit = Long.MAX_VALUE
    private var sinceCheck = 0L
    private var device = false
    /** a recording started again goes on in its last file */
    private var resume = parts.isNotEmpty()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off
        var left = len
        while (left > 0) {
            val s = out ?: next()
            if (sinceCheck >= CHECK_EVERY) { sinceCheck = 0; room(places.last()) }
            if (part >= limit) { drop(); continue }
            val at = part
            try {
                s.write(b, o, left)
                // watched while it is recorded: what a network storage's writer keeps for its next block goes out now
                if (tail.watched) System.nanoTime().let { if (it - flushed > FLUSH_NS) { flushed = it; s.flush() } }
                part += left; size += left; sinceCheck += left
                tail.wrote(b, o, left, ext == "mp4")
                return
            } catch (e: IOException) {
                if (e is InterruptedIOException && Thread.currentThread().isInterrupted) throw WriteFailed("stopped", cause = e)
                drop()
                val p = places.last()
                if (!store.isNet(p)) {
                    // the system may have taken the first bytes of the block
                    val kept = (store.size(p) - at).coerceIn(0L, left.toLong()).toInt()
                    if (kept > 0) tail.wrote(b, o, kept, ext == "mp4")
                    o += kept; left -= kept; part += kept; size += kept
                    if (part < FILE_LIMIT) throw WriteFailed(e.message ?: "write failed", full = store.free(p) in 1 until MIN_FREE, cause = e)
                } else if (at < FILE_LIMIT) { device = true; store.lost(p) }
                // the rest of the block goes to the next part
            }
        }
    }

    private fun room(place: String) {
        if (!store.isNet(place) && store.free(place) in 1 until MIN_FREE) { drop(); throw WriteFailed("no space left", full = true) }
    }

    private fun next(): OutputStream {
        if (resume) {
            resume = false
            val p = places.last()
            room(p)
            try { return store.open(p, append = true).also { out = it; part = store.size(p).coerceAtLeast(0); limit = store.limit(p) } }
            // (sent already: the next part goes to the same storage)
            catch (_: NoAppend) {} catch (_: IOException) { if (store.isNet(p)) { device = true; store.lost(p) } }
        }
        while (true) {
            val p = store.place(places.size, ext, device)
            room(p)
            try {
                val s = store.open(p, append = false)
                out = s; part = 0; limit = store.limit(p)
                synchronized(list) { list += p }
                tail.part(p, size)
                store.changed(places)
                return s
            } catch (e: IOException) {
                if (device || !store.isNet(p)) throw WriteFailed(e.message ?: "cannot create the file", cause = e)
                device = true; store.lost(p)
            }
        }
    }

    private fun drop() { val s = out; out = null; try { s?.close() } catch (_: Exception) {} }

    /** What is buffered is written; a failure there counts as one ([WriteFailed]). */
    override fun close() {
        val s = out ?: return
        out = null
        try { s.close() } catch (e: Exception) { throw WriteFailed(e.message ?: "write failed", cause = e) }
    }

    companion object {
        /** a write that fails past this much met the largest file of its file system (FAT32: 4 GB less one byte) */
        const val FILE_LIMIT = (4L shl 30) - (16L shl 20)
        /** the device keeps this much free: its database and the other apps need room to go on */
        const val MIN_FREE = 100L shl 20
        private const val CHECK_EVERY = 8L shl 20
        private const val FLUSH_NS = 1_000_000_000L
    }
}
