package com.thoxy.teluma.util.smb

import com.thoxy.teluma.util.remote.RemoteEntry
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.DataInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

/** One share of an SMB server: [user] empty signs in anonymously (guest shares). */
data class SmbConfig(val host: String, val share: String, val user: String = "", val password: String = "", val domain: String = "", val port: Int = 445) {
    override fun toString() = "SmbConfig($host:$port/$share, user=$user)" // never the password
}

/**
 * A minimal SMB2/SMB3 client (MS-SMB2) for one share: dialects 2.0.2 to 3.1.1 (with the 3.1.1 pre-authentication
 * integrity), NTLMv2 in SPNEGO or anonymous, signing (HMAC-SHA256 for 2.x, AES-CMAC for 3.x) whenever the session has a
 * key, encryption (AES-128-CCM / GCM) when the session or the share asks for it. Requests go one at a time (a lock);
 * a broken connection is opened again, once, by the next call. Not supported: DFS referrals, Kerberos, SMB1, multichannel.
 */
class SmbClient(private val cfg: SmbConfig, private val dialects: IntArray = Smb2.DIALECTS, private val timeoutMs: Int = 30_000) : RemoteFs {
    private val lock = Any()
    private var sock: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var mid = 0L
    private var credits = 1
    private var sessionId = 0L
    private var treeId = 0
    /** counts the connections: a handle of an earlier one is stale */
    private var gen = 0
    private val random = SecureRandom()

    /** what was negotiated: for the tests and the "Test connection" message */
    var dialect = 0; private set
    var signing = false; private set
    var encrypting = false; private set
    var guest = false; private set
    var cipher = 0; private set
    private var signingRequired = false
    private var maxRead = 65536; private var maxWrite = 65536
    private var signKey: ByteArray? = null
    private var encKey: ByteArray? = null
    private var decKey: ByteArray? = null
    private var preauth = ByteArray(64)

    /** connects and signs in now (the "Test connection"); the other calls do it when needed */
    fun connect() = synchronized(lock) { ensure() }

    private fun ensure() { if (sock == null) open() }

    private fun open() {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(cfg.host, cfg.port), 10_000)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            sock = s; input = DataInputStream(s.getInputStream().buffered(1 shl 16)); output = s.getOutputStream()
            gen++; mid = 0; credits = 1; sessionId = 0; treeId = 0; signKey = null; encKey = null; decKey = null
            signing = false; encrypting = false; guest = false
            negotiate(); sessionSetup(); treeConnect()
        } catch (e: Throwable) {
            drop()
            throw if (e is IOException) e else IOException(e.toString(), e)
        }
    }

    private fun drop() {
        try { sock?.close() } catch (_: Throwable) {}
        sock = null; input = null; output = null
    }

    override fun close() = synchronized(lock) {
        if (sock != null) try {
            call(Smb2.TREE_DISCONNECT, Le().i16(4).i16(0))
            call(Smb2.LOGOFF, Le().i16(4).i16(0))
        } catch (_: Throwable) {}
        drop()
    }

    // ------------------------------------------------------------------ transport

    private fun sha512(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-512").run { parts.forEach { update(it) }; digest() }

    /** Sends [body] (the part after the header) as [cmd]; returns the message id. Signs or encrypts as the session says. */
    private fun send(cmd: Int, body: Le, payload: Int = 0, mutate: ((ByteArray) -> Unit)? = null): Pair<Long, ByteArray> {
        val charge = if (dialect >= Smb2.D210) maxOf(1, (payload + 65535) / 65536) else 1
        val m = mid; mid += charge
        val tree = if (cmd in intArrayOf(Smb2.NEGOTIATE, Smb2.SESSION_SETUP, Smb2.LOGOFF)) 0 else treeId
        val h = Smb2.header(cmd, m, sessionId, tree, if (dialect >= Smb2.D210) charge else 0, maxOf(charge, 256))
        val b = body.toByteArray()
        h.write(b, 0, b.size)
        val msg = h.toByteArray()
        mutate?.invoke(msg)
        val wire = if (encrypting && cmd != Smb2.NEGOTIATE && cmd != Smb2.SESSION_SETUP) encrypt(msg) else {
            if (signing && cmd != Smb2.NEGOTIATE && signKey != null) sign(msg)
            msg
        }
        val out = output ?: throw IOException("not connected")
        val frame = ByteArray(4 + wire.size)
        frame[1] = (wire.size ushr 16).toByte(); frame[2] = (wire.size ushr 8).toByte(); frame[3] = wire.size.toByte()
        System.arraycopy(wire, 0, frame, 4, wire.size)
        out.write(frame); out.flush()
        return m to msg
    }

    /** the answer to [m]: interim "pending" answers and notifications for other ids are skipped */
    private fun receive(m: Long): Smb2.Msg {
        val inp = input ?: throw IOException("not connected")
        val end = System.nanoTime() + WAIT_MS * 1_000_000
        while (true) {
            // a server that keeps talking of something else (each message starts the socket's own timeout again)
            if (System.nanoTime() - end > 0) throw java.net.SocketTimeoutException("no answer from the SMB server")
            val len = inp.readInt() and 0xffffff
            // the largest answer asked for is a read of 1 MiB
            if (len < 64 || len > MAX_FRAME) throw IOException("bad SMB frame")
            var raw = ByteArray(len)
            inp.readFully(raw)
            val wasEncrypted = raw[0] == 0xfd.toByte()
            if (wasEncrypted) raw = decrypt(raw)
            if (raw[0] != 0xfe.toByte() || raw[1] != 'S'.code.toByte()) throw IOException("not an SMB2 message")
            val msg = Smb2.Msg(raw)
            credits += msg.credits
            if (msg.mid != m) continue // an oplock break or a cancelled request
            if (msg.status == Smb2.STATUS_PENDING && msg.flags and Smb2.FLAG_ASYNC != 0) continue
            // what was asked signed or encrypted is answered the same way, or somebody else answers. Only the end of the
            // session is told without its key (the connection is then opened again)
            if (!wasEncrypted && msg.cmd != Smb2.SESSION_SETUP && msg.cmd != Smb2.NEGOTIATE &&
                msg.status != Smb2.STATUS_NETWORK_SESSION_EXPIRED && msg.status != Smb2.STATUS_USER_SESSION_DELETED) {
                if (encrypting) throw IOException("SMB answer in clear on an encrypted session")
                if (signing) { if (msg.flags and Smb2.FLAG_SIGNED == 0) throw IOException("SMB answer without its signature"); verify(raw) }
            }
            return msg
        }
    }

    private fun call(cmd: Int, body: Le, payload: Int = 0): Smb2.Msg = receive(send(cmd, body, payload).first)

    private fun check(msg: Smb2.Msg, what: String, vararg ok: Int): Smb2.Msg {
        if (msg.status != Smb2.STATUS_SUCCESS && msg.status !in ok) throw SmbException(msg.status, what)
        return msg
    }

    // ------------------------------------------------------------------ signing and encryption

    private fun sign(msg: ByteArray) {
        val k = signKey ?: return
        msg[16] = (msg[16].toInt() or Smb2.FLAG_SIGNED).toByte()
        java.util.Arrays.fill(msg, 48, 64, 0)
        System.arraycopy(signature(k, msg), 0, msg, 48, 16)
    }

    private fun signature(k: ByteArray, msg: ByteArray) = Smb2.signature(dialect, k, msg)

    private fun verify(raw: ByteArray) {
        val k = signKey ?: return
        val got = raw.copyOfRange(48, 64)
        val c = raw.copyOf(); java.util.Arrays.fill(c, 48, 64, 0)
        if (!MessageDigest.isEqual(got, signature(k, c))) throw IOException("bad SMB signature")
    }

    /** the transform header (MS-SMB2 2.2.41) around [msg], AES-CCM or AES-GCM */
    private fun encrypt(msg: ByteArray): ByteArray {
        val k = encKey ?: throw IOException("no encryption key")
        val gcm = cipher == Smb2.CIPHER_GCM
        val nonce = ByteArray(if (gcm) 12 else 11).also { random.nextBytes(it) }
        val t = Le()
        t.bytes(byteArrayOf(0xfd.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())); t.zeros(16)
        t.bytes(nonce); t.zeros(16 - nonce.size); t.i32(msg.size); t.i16(0); t.i16(1); t.i64(sessionId)
        val hdr = t.toByteArray()
        val aad = hdr.copyOfRange(20, 52)
        val ct = if (gcm) SmbCrypto.gcm(k, nonce, aad, msg, false) else SmbCrypto.ccm(k, nonce, aad, msg, 16, false)
        val out = ByteArray(52 + msg.size)
        System.arraycopy(hdr, 0, out, 0, 52)
        System.arraycopy(ct, ct.size - 16, out, 4, 16)
        System.arraycopy(ct, 0, out, 52, msg.size)
        return out
    }

    private fun decrypt(raw: ByteArray): ByteArray {
        val k = decKey ?: throw IOException("encrypted message without a key")
        if (raw.size < 52) throw IOException("short transform header")
        val gcm = cipher == Smb2.CIPHER_GCM
        val nonce = raw.copyOfRange(20, 20 + if (gcm) 12 else 11)
        val aad = raw.copyOfRange(20, 52)
        val data = raw.copyOfRange(52, raw.size) + raw.copyOfRange(4, 20)
        return try {
            if (gcm) SmbCrypto.gcm(k, nonce, aad, data, true) else SmbCrypto.ccm(k, nonce, aad, data, 16, true)
        } catch (e: java.security.GeneralSecurityException) { throw IOException("SMB decryption failed", e) }
    }

    // ------------------------------------------------------------------ negotiate, session, tree

    private fun negotiate() {
        val has311 = Smb2.D311 in dialects
        val b = Le()
        b.i16(36); b.i16(dialects.size); b.i16(1 /* signing enabled */); b.i16(0)
        b.i32(Smb2.CAP_LARGE_MTU or Smb2.CAP_ENCRYPTION)
        b.bytes(ByteArray(16).also { random.nextBytes(it) })
        val ctxOffAt = b.size()
        b.i32(0); b.i16(if (has311) 2 else 0); b.i16(0)
        for (d in dialects) b.i16(d)
        if (has311) {
            while ((Smb2.HEADER + b.size()) % 8 != 0) b.i8(0)
            b.set32(ctxOffAt, Smb2.HEADER + b.size())
            // pre-authentication integrity: SHA-512 with a 32-byte salt
            b.i16(1); b.i16(38); b.i32(0); b.i16(1); b.i16(32); b.i16(1); b.bytes(ByteArray(32).also { random.nextBytes(it) })
            while ((Smb2.HEADER + b.size()) % 8 != 0) b.i8(0)
            // encryption: AES-128-GCM preferred, AES-128-CCM
            b.i16(2); b.i16(6); b.i32(0); b.i16(2); b.i16(Smb2.CIPHER_GCM); b.i16(Smb2.CIPHER_CCM)
        }
        val (m, req) = send(Smb2.NEGOTIATE, b)
        val r = check(receive(m), "negotiate")
        dialect = r.u16(4)
        if (dialect !in dialects) throw IOException("server chose dialect 0x%04X".format(dialect))
        signingRequired = r.u16(2) and 2 != 0
        val caps = r.u32(24)
        maxRead = minOf(r.u32(32).toLong() and 0xffffffffL, 1L shl 20).toInt().coerceAtLeast(4096)
        maxWrite = minOf(r.u32(36).toLong() and 0xffffffffL, 1L shl 20).toInt().coerceAtLeast(4096)
        if (dialect < Smb2.D210) { maxRead = minOf(maxRead, 65536); maxWrite = minOf(maxWrite, 65536) }
        cipher = if (dialect == Smb2.D300 || dialect == Smb2.D302) (if (caps and Smb2.CAP_ENCRYPTION != 0) Smb2.CIPHER_CCM else 0) else 0
        if (dialect == Smb2.D311) {
            // a hash chain: H = SHA-512(H || message), request then answer
            preauth = sha512(sha512(ByteArray(64), req), r.raw)
            var p = r.u32(60 - 0).let { it } // NegotiateContextOffset, from the start of the header
            val count = r.u16(6)
            for (i in 0 until count) {
                if (p + 8 > r.raw.size) break
                val type = le16(r.raw, p); val len = le16(r.raw, p + 2)
                if (type == 2 && len >= 4) cipher = le16(r.raw, p + 8 + 2)
                p += 8 + len; p = (p + 7) and 7.inv()
            }
        }
    }

    private fun sessionSetup() {
        val ntlm = Ntlm(cfg.user, cfg.password, cfg.domain)
        var token = Spnego.init(ntlm.negotiate())
        var hash = preauth
        var flags: Int
        var rounds = 0
        while (true) {
            if (++rounds > 5) throw IOException("session setup does not end")
            val b = Le()
            b.i16(25); b.i8(0); b.i8(1); b.i32(0); b.i32(0); b.i16(Smb2.HEADER + 24); b.i16(token.size); b.i64(0); b.bytes(token)
            val (m, req) = send(Smb2.SESSION_SETUP, b)
            if (dialect == Smb2.D311) hash = sha512(hash, req)
            val r = receive(m)
            if (r.status == Smb2.STATUS_MORE_PROCESSING) {
                if (dialect == Smb2.D311) hash = sha512(hash, r.raw)
                sessionId = r.sessionId
                val st = r.slice(r.u16(4), r.u16(6))
                val challenge = Spnego.ntlmOf(st) ?: throw IOException("no NTLM challenge")
                val auth = ntlm.authenticate(challenge)
                token = Spnego.resp(auth, ntlm.mic(Spnego.mechTypes))
                continue
            }
            check(r, "session setup")
            sessionId = r.sessionId
            flags = r.u16(2)
            // the final answer is signed with the new key: checked once the keys are known
            deriveKeys(ntlm.sessionKey, flags, hash)
            if (signKey != null) { if (r.flags and Smb2.FLAG_SIGNED != 0) verify(r.raw) else if (dialect == Smb2.D311) throw IOException("session setup without its signature") }
            break
        }
    }

    private fun deriveKeys(sessionKey: ByteArray?, flags: Int, hash: ByteArray) {
        guest = flags and (Smb2.SESSION_GUEST or Smb2.SESSION_NULL) != 0 || sessionKey == null
        if (guest || sessionKey == null) {
            // a name and a password were given, and the server (or somebody in its place) lets in without checking them:
            // nothing of that session is protected. Guest shares are signed in to without a name
            if (cfg.user.isNotEmpty() && cfg.password.isNotEmpty()) throw SmbException(Smb2.STATUS_LOGON_FAILURE, "guest session")
            if (signingRequired && flags and Smb2.SESSION_NULL == 0) throw IOException("the server requires signing, which a guest session cannot do")
            return
        }
        val k = sessionKey.copyOf(16)
        fun z(s: String) = (s + "\u0000").toByteArray(Charsets.US_ASCII)
        when {
            dialect < Smb2.D300 -> signKey = k
            dialect == Smb2.D311 -> {
                signKey = SmbCrypto.kdf(k, z("SMBSigningKey"), hash)
                encKey = SmbCrypto.kdf(k, z("SMBC2SCipherKey"), hash)
                decKey = SmbCrypto.kdf(k, z("SMBS2CCipherKey"), hash)
            }
            else -> {
                signKey = SmbCrypto.kdf(k, z("SMB2AESCMAC"), z("SmbSign"))
                encKey = SmbCrypto.kdf(k, z("SMB2AESCCM"), z("ServerIn "))
                decKey = SmbCrypto.kdf(k, z("SMB2AESCCM"), z("ServerOut"))
            }
        }
        // signing whenever there is a key: required by some servers, and it keeps 3.1.1's tree connect safe
        signing = true
        if (flags and Smb2.SESSION_ENCRYPT != 0) startEncryption()
    }

    private fun startEncryption() {
        if (dialect < Smb2.D300 || cipher == 0 || encKey == null) throw IOException("the server requires SMB3 encryption")
        encrypting = true
    }

    private fun treeConnect() {
        val path = Smb2.utf16("\\\\${cfg.host}\\${cfg.share}")
        val b = Le().i16(9).i16(0).i16(Smb2.HEADER + 8).i16(path.size).bytes(path)
        val r = check(call(Smb2.TREE_CONNECT, b), "tree connect")
        treeId = r.treeId
        if (r.u32(4) and Smb2.SHARE_ENCRYPT != 0 && !encrypting) startEncryption()
    }

    // ------------------------------------------------------------------ files

    private class Handle(val id: ByteArray, val size: Long, val dir: Boolean, val mtime: Long, val gen: Int)
    private fun live(h: Handle?) = h?.takeIf { it.gen == gen && sock != null }

    private fun create(path: String, access: Int, disposition: Int, options: Int, attrs: Int = 0): Handle {
        val name = Smb2.utf16(Smb2.smbPath(path))
        val b = Le()
        b.i16(57); b.i8(0); b.i8(0); b.i32(2); b.i64(0); b.i64(0)
        b.i32(access); b.i32(attrs); b.i32(7); b.i32(disposition); b.i32(options)
        b.i16(Smb2.HEADER + 56); b.i16(name.size); b.i32(0); b.i32(0)
        b.bytes(name); if (name.isEmpty()) b.i8(0)
        val r = call(Smb2.CREATE, b)
        if (r.status == Smb2.STATUS_OBJECT_NAME_NOT_FOUND || r.status == Smb2.STATUS_OBJECT_PATH_NOT_FOUND) throw FileNotFoundException(path)
        check(r, "open $path")
        return Handle(r.slice(Smb2.HEADER + 64, 16), r.u64(48), r.u32(56) and Smb2.ATTR_DIRECTORY != 0, Smb2.toMillis(r.u64(24)), gen)
    }

    private fun closeHandle(h: Handle) {
        if (h.gen != gen || sock == null) return
        try { call(Smb2.CLOSE, Le().i16(24).i16(0).i32(0).bytes(h.id)) } catch (_: IOException) {}
    }

    /** runs [f] signed in, opening the connection again once when it broke (not on an error status of the server) */
    private fun <T> session(f: () -> T): T = synchronized(lock) {
        ensure()
        try { try { f() } catch (e: RuntimeException) { throw broken(e) } } catch (e: IOException) {
            if (e is SmbException && e.status != Smb2.STATUS_NETWORK_SESSION_EXPIRED && e.status != Smb2.STATUS_USER_SESSION_DELETED) throw e
            if (e is FileNotFoundException) throw e
            drop(); open()
            try { f() } catch (x: RuntimeException) { throw broken(x) }
        }
    }

    /** an answer whose numbers make no sense (an offset out of it) is a bad server, not a bug of the caller */
    private fun broken(e: RuntimeException): IOException { drop(); return IOException("bad SMB answer (${e.javaClass.simpleName})", e) }

    override fun list(path: String): List<RemoteEntry> = session {
        val h = create(path, Smb2.ACCESS_LIST, Smb2.OPEN, Smb2.OPT_DIRECTORY)
        try {
            val out = ArrayList<RemoteEntry>()
            val star = Smb2.utf16("*")
            var first = true
            var rounds = 0
            while (true) {
                if (++rounds > 10_000 || out.size > MAX_ENTRIES) throw IOException("list $path: too many files")
                val b = Le()
                b.i16(33); b.i8(1); b.i8(if (first) 1 else 0); b.i32(0); b.bytes(h.id)
                b.i16(Smb2.HEADER + 32); b.i16(star.size); b.i32(minOf(maxRead, 65536)); b.bytes(star)
                first = false
                val r = call(Smb2.QUERY_DIRECTORY, b)
                if (r.status == Smb2.STATUS_NO_MORE_FILES) break
                check(r, "list $path")
                out += Smb2.parseDirectory(r.raw, r.u16(2), r.u32(4))
            }
            out
        } finally { closeHandle(h) }
    }

    override fun stat(path: String): RemoteEntry? = session {
        val h = try { create(path, Smb2.ACCESS_ATTR, Smb2.OPEN, 0) } catch (_: FileNotFoundException) { return@session null }
        closeHandle(h)
        RemoteEntry(path.trimEnd('/').substringAfterLast('/'), h.dir, h.size, h.mtime)
    }

    /** the handle kept open for [read] (playback reads the same file again and again) */
    private var readPath: String? = null
    private var readHandle: Handle? = null

    override fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int): Int = session {
        var h = live(readHandle)?.takeIf { readPath == path }
        if (h == null) {
            readHandle?.let { closeHandle(it) }
            h = create(path, Smb2.ACCESS_READ, Smb2.OPEN, Smb2.OPT_NON_DIRECTORY)
            readHandle = h; readPath = path
        }
        try { readAt(h, offset, buf, off, len) } catch (e: IOException) { readHandle = null; readPath = null; throw e }
    }

    private fun readAt(h: Handle, offset: Long, buf: ByteArray, off: Int, len: Int): Int {
        val n = minOf(len, maxRead)
        val b = Le()
        b.i16(49); b.i8(0x50); b.i8(0); b.i32(n); b.i64(offset); b.bytes(h.id); b.i32(0); b.i32(0); b.i32(0); b.i16(0); b.i16(0); b.i8(0)
        val r = call(Smb2.READ, b, n)
        if (r.status == Smb2.STATUS_END_OF_FILE) return -1
        check(r, "read")
        val dOff = r.raw[Smb2.HEADER + 2].toInt() and 0xff
        val dLen = r.u32(4)
        if (dLen == 0) return -1
        if (dLen < 0 || dLen > n || dOff + dLen > r.raw.size) throw IOException("bad SMB read answer")
        System.arraycopy(r.raw, dOff, buf, off, dLen)
        return dLen
    }

    private fun writeAt(h: Handle, offset: Long, data: ByteArray, off: Int, len: Int): Int {
        val b = Le()
        b.i16(49); b.i16(Smb2.HEADER + 48); b.i32(len); b.i64(offset); b.bytes(h.id); b.i32(0); b.i32(0); b.i16(0); b.i16(0); b.i32(0)
        b.write(data, off, len)
        val r = check(call(Smb2.WRITE, b, len), "write")
        return r.u32(4).also { if (it > len) throw IOException("bad SMB write answer") }
    }

    override fun openRead(path: String, offset: Long): InputStream = object : InputStream() {
        private var h: Handle? = null
        private var pos = offset
        private val buf = ByteArray(maxOf(maxRead, 65536))
        private var n = 0; private var p = 0; private var eof = false

        private fun fill() {
            synchronized(lock) {
                val got = session {
                    val hh = live(h) ?: create(path, Smb2.ACCESS_READ, Smb2.OPEN, Smb2.OPT_NON_DIRECTORY).also { h = it }
                    try { readAt(hh, pos, buf, 0, maxRead) } catch (e: IOException) { if (e !is SmbException) h = null; throw e }
                }
                if (got < 0) { eof = true; n = 0 } else { n = got; pos += got }
                p = 0
            }
        }
        override fun read(): Int { if (p >= n) { if (eof) return -1; fill(); if (eof) return -1 }; return buf[p++].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (p >= n) { if (eof) return -1; fill(); if (eof) return -1 }
            val c = minOf(len, n - p); System.arraycopy(buf, p, b, off, c); p += c; return c
        }
        override fun available() = n - p
        override fun close() { synchronized(lock) { h?.let { closeHandle(it) }; h = null } }
    }

    override fun openWrite(path: String, append: Boolean): OutputStream {
        val first = session { create(path, Smb2.ACCESS_RW, if (append) Smb2.OPEN_IF else Smb2.OVERWRITE_IF, Smb2.OPT_NON_DIRECTORY) }
        return object : OutputStream() {
            private var h: Handle? = first
            private var pos = if (append) first.size else 0L
            private val buf = ByteArray(maxWrite)
            private var n = 0
            private var closed = false

            private fun flushBuf() {
                if (n == 0) return
                synchronized(lock) {
                    var done = 0
                    while (done < n) {
                        val w = session {
                            // after a reconnection: the same file, opened again where it was
                            val hh = live(h) ?: create(path, Smb2.ACCESS_RW, Smb2.OPEN_IF, Smb2.OPT_NON_DIRECTORY).also { h = it }
                            try { writeAt(hh, pos, buf, done, n - done) } catch (e: IOException) { if (e !is SmbException) h = null; throw e }
                        }
                        if (w <= 0) throw IOException("short write")
                        done += w; pos += w
                    }
                    n = 0
                }
            }
            override fun write(b: Int) { if (n == buf.size) flushBuf(); buf[n++] = b.toByte() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off; var l = len
                while (l > 0) {
                    if (n == buf.size) flushBuf()
                    val c = minOf(l, buf.size - n); System.arraycopy(b, o, buf, n, c); n += c; o += c; l -= c
                }
            }
            override fun flush() = flushBuf()
            override fun close() {
                if (closed) return
                closed = true
                try { flushBuf() } finally { synchronized(lock) { h?.let { closeHandle(it) }; h = null } }
            }
        }
    }

    override fun mkdirs(path: String) = session {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        var cur = ""
        for (p in parts) {
            cur = if (cur.isEmpty()) p else "$cur/$p"
            val h = try { create(cur, Smb2.ACCESS_ATTR, Smb2.OPEN_IF, Smb2.OPT_DIRECTORY, Smb2.ATTR_DIRECTORY) }
                catch (e: SmbException) { if (e.status == Smb2.STATUS_OBJECT_NAME_COLLISION) continue else throw e }
            closeHandle(h)
        }
    }

    override fun delete(path: String) = session {
        closeRead(path)
        closeHandle(create(path, Smb2.ACCESS_DELETE, Smb2.OPEN, Smb2.OPT_DELETE_ON_CLOSE))
    }

    override fun rename(from: String, to: String) = session {
        closeRead(from)
        val h = create(from, Smb2.ACCESS_DELETE, Smb2.OPEN, 0)
        try {
            val name = Smb2.utf16(Smb2.smbPath(to))
            val info = Le().i8(1).zeros(7).i64(0).i32(name.size).bytes(name).toByteArray()
            val b = Le()
            b.i16(33); b.i8(1); b.i8(10); b.i32(info.size); b.i16(Smb2.HEADER + 32); b.i16(0); b.i32(0); b.bytes(h.id); b.bytes(info)
            check(call(Smb2.SET_INFO, b), "rename $from")
        } finally { closeHandle(h) }
        Unit
    }

    private fun closeRead(path: String) {
        if (readPath == path) { readHandle?.let { closeHandle(it) }; readHandle = null; readPath = null }
    }

    private companion object {
        const val MAX_FRAME = 4 shl 20
        const val WAIT_MS = 120_000L
        const val MAX_ENTRIES = 200_000
    }
}
