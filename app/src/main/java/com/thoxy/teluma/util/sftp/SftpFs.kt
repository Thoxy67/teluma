package com.thoxy.teluma.util.sftp

import com.thoxy.teluma.util.remote.RemoteEntry
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture

/**
 * [RemoteFs] on an SFTP server (SSH-2, SFTP v3), without any library. One SSH connection and one SFTP channel shared
 * by all threads, opened on the first call; a call that finds the connection broken reconnects once.
 * Paths are relative to [SftpConfig.path].
 *
 * Throws [HostKeyException] until [SftpConfig.hostKey] holds the server's fingerprint, [SftpAuthException] for a
 * refused login, FileNotFoundException for a missing path, [SftpException] for other server errors.
 */
class SftpFs(private val cfg: SftpConfig) : RemoteFs {
    private val lock = Any()
    @Volatile private var session: SftpSession? = null
    @Volatile private var closed = false

    /** the random-access state of [read]: a handle kept open on the last path and the last block read */
    private val rdLock = Any()
    private var rdSession: SftpSession? = null
    private var rdPath: String? = null
    private var rdHandle: ByteArray? = null
    private var blkOff = 0L
    private var blk: ByteArray? = null

    private fun session(): Pair<SftpSession, Boolean> = synchronized(lock) {
        if (closed) throw IOException("closed")
        session?.takeIf { it.alive }?.let { return it to false }
        val s = SftpSession.open(cfg)
        session = s
        s to true
    }

    /** runs [block]; when it fails on a connection that was already open (and may have gone stale), once more on a new one */
    private inline fun <T> op(block: (SftpSession) -> T): T {
        val (s, fresh) = session()
        try {
            return block(s)
        } catch (e: IOException) {
            if (fresh || e is SftpException || e is FileNotFoundException || e is HostKeyException || e is SftpAuthException) throw e
            s.close()
            return block(session().first)
        }
    }

    /** connects and logs in now (for "test connection"); later calls reuse the connection */
    fun connect() { op { } }

    /** the negotiated algorithms (kex, host key, ciphers and MACs) of the current connection, for tests and diagnostics */
    fun algorithms(): List<String> = op { it.negotiated }

    internal fun kexCount(): Int = op { it.kexCount }
    internal fun strictKex(): Boolean = op { it.strictKex }

    /** breaks the connection under the current session, as a dead network would (tests) */
    internal fun killConnection() { session?.killSocket() }

    override fun list(path: String): List<RemoteEntry> = op { s ->
        val dir = s.abs(path)
        s.list(dir).filter { it.name != "." && it.name != ".." }.map { n ->
            var a = n.attrs
            if (a.isLink) a = try { s.stat(childOf(dir, n.name)) ?: a } catch (e: IOException) { a }
            RemoteEntry(n.name, a.isDir, a.size.coerceAtLeast(0), a.mtime * 1000)
        }
    }

    override fun stat(path: String): RemoteEntry? = op { s ->
        s.stat(s.abs(path))?.let { a -> RemoteEntry(path.trim('/').substringAfterLast('/'), a.isDir, a.size.coerceAtLeast(0), a.mtime * 1000) }
    }

    override fun openRead(path: String, offset: Long): InputStream = op { s ->
        val p = s.abs(path)
        ReadStream(s, s.open(p, SftpSession.FXF_READ), p, offset)
    }

    override fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        synchronized(rdLock) {
            val b = blk
            if (b != null && rdPath == path && offset >= blkOff && offset < blkOff + b.size) {
                val n = minOf(len.toLong(), blkOff + b.size - offset).toInt()
                System.arraycopy(b, (offset - blkOff).toInt(), buf, off, n)
                return n
            }
            return op { s ->
                if (rdSession !== s || rdPath != path) {
                    rdHandle?.let { h -> rdSession?.takeIf { it.alive }?.let { try { it.closeHandle(h, false) } catch (_: IOException) {} } }
                    rdHandle = null; blk = null
                    rdHandle = s.open(s.abs(path), SftpSession.FXF_READ)
                    rdSession = s; rdPath = path
                }
                // a block of a few pipelined requests: playback reads small pieces in sequence
                val h = rdHandle!!
                val want = maxOf(len, RA_BLOCK)
                val reqs = ArrayList<CompletableFuture<SftpResp>>()
                var o = 0
                while (o < want) { val n = minOf(CHUNK, want - o); reqs += s.readRequest(h, offset + o, n); o += n }
                val out = java.io.ByteArrayOutputStream(want)
                for ((i, f) in reqs.withIndex()) {
                    val d = s.readData(s.await(f), path) ?: break
                    out.write(d)
                    if (d.size < minOf(CHUNK, want - i * CHUNK)) break // a short read: the end of the file for now
                }
                val data = out.toByteArray()
                if (data.isEmpty()) return@op -1
                blkOff = offset; blk = data
                val n = minOf(len, data.size)
                System.arraycopy(data, 0, buf, off, n)
                n
            }
        }
    }

    override fun openWrite(path: String, append: Boolean): OutputStream = op { s ->
        forget(path)
        val p = s.abs(path)
        val flags = SftpSession.FXF_WRITE or SftpSession.FXF_CREAT or (if (append) SftpSession.FXF_APPEND else SftpSession.FXF_TRUNC)
        val h = s.open(p, flags)
        val start = if (append) (s.stat(p)?.size ?: 0L).coerceAtLeast(0) else 0L
        WriteStream(s, h, p, start)
    }

    override fun mkdirs(path: String) = op { s ->
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        var rel = ""
        for (part in parts) {
            rel = if (rel.isEmpty()) part else "$rel/$part"
            val p = s.abs(rel)
            val a = s.stat(p)
            if (a != null) {
                if (!a.isDir) throw SftpException(4, "$p: not a folder")
                continue
            }
            try {
                s.simple(SftpSession.FXP_MKDIR, p) { str(p).int(0) }
            } catch (e: IOException) {
                if (s.stat(p)?.isDir != true) throw e // created meanwhile by another call: fine
            }
        }
    }

    override fun delete(path: String) = op { s ->
        forget(path)
        val p = s.abs(path)
        val a = s.stat(p, follow = false) ?: throw FileNotFoundException(p)
        if (a.isDir) s.simple(SftpSession.FXP_RMDIR, p) { str(p) } else s.simple(SftpSession.FXP_REMOVE, p) { str(p) }
    }

    /** replaces an existing [to] when the server has posix-rename@openssh.com (OpenSSH), else fails on it */
    override fun rename(from: String, to: String) = op { s ->
        forget(from); forget(to)
        val a = s.abs(from); val b = s.abs(to)
        if (s.extensions["posix-rename@openssh.com"] == "1")
            s.simple(SftpSession.FXP_EXTENDED, a) { str("posix-rename@openssh.com").str(a).str(b) }
        else s.simple(SftpSession.FXP_RENAME, a) { str(a).str(b) }
    }

    /** drops the cached read handle and block of [path], which is about to change */
    private fun forget(path: String) {
        synchronized(rdLock) {
            if (rdPath == path) {
                rdHandle?.let { h -> rdSession?.takeIf { it.alive }?.let { try { it.closeHandle(h, false) } catch (_: IOException) {} } }
                rdHandle = null; rdPath = null; rdSession = null; blk = null
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            session?.close()
            session = null
        }
        synchronized(rdLock) { rdHandle = null; rdPath = null; rdSession = null; blk = null }
    }

    private fun childOf(dir: String, name: String) = if (dir.endsWith("/")) dir + name else "$dir/$name"

    /** sequential reads with [DEPTH] READ requests of [CHUNK] bytes in flight */
    private class ReadStream(private val s: SftpSession, private val h: ByteArray, private val path: String, start: Long) : InputStream() {
        private class Req(val off: Long, val len: Int, val f: CompletableFuture<SftpResp>)
        private val queue = ArrayDeque<Req>()
        private var next = start
        private var cur: ByteArray? = null
        private var curPos = 0
        private var eof = false
        private var closed = false

        private fun fill() {
            while (queue.size < DEPTH) { queue.add(Req(next, CHUNK, s.readRequest(h, next, CHUNK))); next += CHUNK }
        }

        /** the next piece of data, or false at the end */
        private fun advance(): Boolean {
            var empty = 0
            while (true) {
                if (eof) return false
                fill()
                val r = queue.poll()!!
                val d = s.readData(s.await(r.f), path)
                if (d == null) { eof = true; queue.clear(); return false }
                if (d.size < r.len) {
                    // short read: what follows in flight is past a gap; ask again from the end of this piece
                    queue.clear()
                    next = r.off + d.size
                }
                if (d.isEmpty()) { if (++empty > 10) throw IOException("$path: the server sends no data"); continue }
                cur = d; curPos = 0
                return true
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("stream closed")
            if (len == 0) return 0
            val c = cur
            if (c == null || curPos >= c.size) { if (!advance()) return -1 }
            val d = cur!!
            val n = minOf(len, d.size - curPos)
            System.arraycopy(d, curPos, b, off, n)
            curPos += n
            return n
        }

        override fun available(): Int = cur?.let { it.size - curPos } ?: 0

        override fun close() {
            if (closed) return
            closed = true
            queue.clear()
            try { if (s.alive) s.closeHandle(h, false) } catch (_: IOException) {}
        }
    }

    /** writes in [CHUNK]-byte WRITE requests, up to [DEPTH] in flight; every answer is checked, at the latest on close */
    private class WriteStream(private val s: SftpSession, private val h: ByteArray, private val path: String, private var pos: Long) : OutputStream() {
        private val chunk = ByteArray(CHUNK)
        private var n = 0
        private val inFlight = ArrayDeque<CompletableFuture<SftpResp>>()
        private var closed = false

        private fun send() {
            if (n == 0) return
            val off = pos; val len = n
            inFlight.add(s.request(SftpSession.FXP_WRITE) { bytes(h).long(off).bytes(chunk, 0, len) })
            pos += n; n = 0
            while (inFlight.size >= DEPTH) s.expect(s.await(inFlight.poll()!!), SftpSession.FXP_STATUS, path)
        }

        private fun drain() { while (inFlight.isNotEmpty()) s.expect(s.await(inFlight.poll()!!), SftpSession.FXP_STATUS, path) }

        override fun write(b: Int) {
            if (closed) throw IOException("stream closed")
            chunk[n++] = b.toByte()
            if (n == CHUNK) send()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("stream closed")
            var o = off; var left = len
            while (left > 0) {
                val k = minOf(left, CHUNK - n)
                System.arraycopy(b, o, chunk, n, k)
                n += k; o += k; left -= k
                if (n == CHUNK) send()
            }
        }

        /** sends what is buffered and waits until the server has written everything */
        override fun flush() {
            if (closed) return
            send(); drain()
        }

        override fun close() {
            if (closed) return
            try { send(); drain() } finally {
                closed = true
                s.closeHandle(h, true)
            }
        }
    }

    private companion object {
        const val CHUNK = 32 * 1024
        const val DEPTH = 16
        /** what one [read] call asks for at least */
        const val RA_BLOCK = 128 * 1024
    }
}
