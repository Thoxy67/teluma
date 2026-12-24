package com.thoxy.teluma.util.sftp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One SSH-2 connection with a single "session" channel running a subsystem (RFC 4253, 4252, 4254).
 * [open] does the version exchange, the key exchange, the user authentication and opens the channel in the calling
 * thread; then a daemon thread reads the connection: it hands channel data to [onData], answers re-keys (from either
 * side) and global requests, and tracks the channel windows. [channelWrite] may be called from any thread.
 */
internal class SshConnection private constructor(private val cfg: SftpConfig) {
    private val rnd = SecureRandom()
    private lateinit var socket: Socket
    private lateinit var input: InputStream
    private lateinit var pr: PacketReader
    private lateinit var pw: PacketWriter
    private var serverVersion = ""
    private var sessionId: ByteArray? = null
    private var hostKeyBlob: ByteArray? = null
    /** strict KEX (kex-strict-*-v00@openssh.com) is on: sequence numbers restart at each NEWKEYS */
    var strict = false
        private set

    // writer side: packets are written under [wlock]; while a key exchange runs only key exchange packets go out
    private val wlock = ReentrantLock()
    private val kexDone = wlock.newCondition()
    private var kexActive = false
    private var myKexInit: ByteArray? = null
    private var sentSinceKex = 0L
    private var recvSinceKex = 0L
    /** packets the reader thread had to send while a key exchange it does not drive yet was pending */
    private val deferred = ArrayList<ByteArray>()

    // channel
    private val remoteChannel get() = remoteId
    private var remoteId = 0
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val winLock = Object()
    private var remoteWindow = 0L
    private var remoteMaxPacket = 0
    private var localWindow = LOCAL_WINDOW.toLong()
    private var localConsumed = 0L

    @Volatile var closed = false
        private set
    @Volatile private var failure: IOException? = null
    /** channel data from the server, called on the reader thread */
    var onData: (ByteArray, Int, Int) -> Unit = { _, _, _ -> }
    /** called once on the reader thread when the connection is gone */
    var onClose: (IOException) -> Unit = {}
    /** the negotiated algorithms of the last key exchange, for the tests */
    var negotiated: List<String> = emptyList()
        private set
    var kexCount = 0
        private set

    private fun connect() {
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(cfg.host, cfg.port), CONNECT_TIMEOUT_MS)
        s.soTimeout = READ_TIMEOUT_MS
        // each read has its timeout, the sign-in as a whole has one too: a server may not hold it by sending little by little
        val guard = Thread({ try { Thread.sleep(SETUP_TIMEOUT_MS); killSocket() } catch (_: InterruptedException) {} }, "sftp-setup").apply { isDaemon = true; start() }
        try { setup(s) } finally { guard.interrupt() }
        s.soTimeout = 0 // requests time out on their own; an idle connection may stay idle
        Thread({ readLoop() }, "sftp-reader ${cfg.host}").apply { isDaemon = true; start() }
    }

    private fun setup(s: Socket) {
        input = BufferedInputStream(s.getInputStream(), 65536)
        val out = BufferedOutputStream(s.getOutputStream(), 65536)
        out.write("$CLIENT_VERSION\r\n".toByteArray()); out.flush()
        serverVersion = readVersion()
        pr = PacketReader(input)
        pw = PacketWriter(out)
        wlock.withLock { startKexLocked() }
        kex(null)
        auth()
        openChannel()
    }

    private fun readVersion(): String {
        repeat(50) {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw IOException("connection closed during the version exchange")
                if (c == '\n'.code) break
                if (line.length > 255) throw SshProtocolException("version line too long")
                line.append(c.toChar())
            }
            val l = line.toString().trimEnd('\r')
            if (l.startsWith("SSH-")) {
                if (!l.startsWith("SSH-2.0-") && !l.startsWith("SSH-1.99-")) throw SshProtocolException("unsupported SSH version: $l")
                return l
            }
        }
        throw SshProtocolException("no SSH version line")
    }

    // ---- packets

    /** sends a non key exchange packet; waits while a key exchange runs */
    fun send(payload: ByteArray, len: Int = payload.size) {
        wlock.withLock {
            var waited = 0L
            while (kexActive) {
                checkOpen()
                if (waited >= READ_TIMEOUT_MS) throw SocketTimeoutException("key exchange timed out")
                kexDone.await(200, TimeUnit.MILLISECONDS); waited += 200
            }
            checkOpen()
            writeLocked(payload, len)
            sentSinceKex += len
            if (sentSinceKex > cfg.rekeyBytes) startKexLocked()
        }
    }

    /** from the reader thread: never blocks on a pending key exchange (that thread has to drive it) */
    private fun sendFromReader(payload: ByteArray) {
        wlock.withLock { if (kexActive) deferred += payload else writeLocked(payload, payload.size) }
    }

    private fun writeLocked(payload: ByteArray, len: Int) {
        try { pw.write(payload, 0, len) } catch (e: IOException) { fail(e); throw e }
    }

    private fun checkOpen() { if (closed) throw failure ?: IOException("connection closed") }

    /** the next packet that is not a transport message handled here (IGNORE, DEBUG, ...) */
    private fun readPacket(): ByteArray {
        while (true) {
            val p = pr.read()
            recvSinceKex += p.size
            when (p[0].toInt()) {
                MSG_DISCONNECT -> {
                    val r = Rd(p, 1)
                    val code = r.int()
                    throw SshDisconnectException(code, "server disconnected: ${r.str()} ($code)")
                }
                MSG_IGNORE, MSG_DEBUG, MSG_UNIMPLEMENTED, MSG_EXT_INFO -> {}
                else -> return p
            }
        }
    }

    // ---- key exchange (RFC 4253 section 7, RFC 8731, RFC 8268)

    private fun buildKexInit(): ByteArray {
        val a = cfg.algos
        val kex = if (sessionId == null) a.kex + "kex-strict-c-v00@openssh.com" else a.kex
        return Wr(512).byte(MSG_KEXINIT).raw(ByteArray(16).also { rnd.nextBytes(it) })
            .str(kex.joinToString(",")).str(a.hostKeys.joinToString(","))
            .str(a.ciphers.joinToString(",")).str(a.ciphers.joinToString(","))
            .str(a.macs.joinToString(",")).str(a.macs.joinToString(","))
            .str("none").str("none").str("").str("").bool(false).int(0).toBytes()
    }

    private fun startKexLocked() {
        if (kexActive) return
        kexActive = true
        val k = buildKexInit()
        myKexInit = k
        writeLocked(k, k.size)
    }

    private fun pick(mine: List<String>, theirs: List<String>, what: String): String =
        mine.firstOrNull { it in theirs } ?: throw SshProtocolException("no common $what algorithm (server: ${theirs.joinToString(",")})")

    /**
     * Runs one key exchange; our KEXINIT is already sent. [theirInit] is the server's KEXINIT when the reader thread
     * received it, null for the first exchange.
     */
    private fun kex(theirInit: ByteArray?) {
        val first = sessionId == null
        var notFirst = false
        val si = theirInit ?: run {
            var q = pr.read()
            while (q[0].toInt() != MSG_KEXINIT) {
                if (q[0].toInt() == MSG_DISCONNECT) { val r = Rd(q, 1); val c = r.int(); throw SshDisconnectException(c, r.str()) }
                notFirst = true
                q = pr.read()
            }
            q
        }
        val r = Rd(si, 17)
        val sKex = r.nameList(); val sHost = r.nameList()
        val sEncCs = r.nameList(); val sEncSc = r.nameList()
        val sMacCs = r.nameList(); val sMacSc = r.nameList()
        val sCompCs = r.nameList(); val sCompSc = r.nameList()
        r.nameList(); r.nameList()
        val guessFollows = r.bool()
        if (first) strict = "kex-strict-s-v00@openssh.com" in sKex
        // strict KEX (the Terrapin fix): nothing may come before the first KEXINIT
        if (first && strict && notFirst) throw SshProtocolException("unexpected message before KEXINIT")
        val a = cfg.algos
        val kexAlg = pick(a.kex, sKex, "key exchange")
        val hostAlg = pick(a.hostKeys, sHost, "host key")
        val encCs = pick(a.ciphers, sEncCs, "cipher"); val encSc = pick(a.ciphers, sEncSc, "cipher")
        val aeadCs = encCs.endsWith("-gcm@openssh.com"); val aeadSc = encSc.endsWith("-gcm@openssh.com")
        val macCs = if (aeadCs) null else pick(a.macs, sMacCs, "MAC")
        val macSc = if (aeadSc) null else pick(a.macs, sMacSc, "MAC")
        if ("none" !in sCompCs || "none" !in sCompSc) throw SshProtocolException("the server requires compression")
        if (guessFollows && (sKex.firstOrNull() != kexAlg || sHost.firstOrNull() != hostAlg)) pr.read() // a wrong guess: drop it
        negotiated = listOfNotNull(kexAlg, hostAlg, encCs, macCs, encSc, macSc)

        val ic = myKexInit!!
        val h = MessageDigest.getInstance("SHA-256")
        fun hs(b: ByteArray) { h.update(Wr(b.size + 4).bytes(b).toBytes()) }
        h.update(Wr().str(CLIENT_VERSION).toBytes()); h.update(Wr().str(serverVersion).toBytes())
        hs(ic); hs(si)
        val ks: ByteArray; val sig: ByteArray; val kEnc: ByteArray
        if (kexAlg.startsWith("curve25519-sha256")) {
            val priv = ByteArray(32).also { rnd.nextBytes(it) }
            val qc = X25519.publicKey(priv)
            sendKex(Wr(40).byte(MSG_KEX_ECDH_INIT).bytes(qc).toBytes())
            val rep = Rd(expect(MSG_KEX_ECDH_REPLY), 1)
            ks = rep.bytes(); val qs = rep.bytes(); sig = rep.bytes()
            if (qs.size != 32) throw SshProtocolException("bad curve25519 public key")
            val shared = X25519.scalarMult(priv, qs)
            if (shared.all { it.toInt() == 0 }) throw SshProtocolException("bad curve25519 shared secret")
            kEnc = Wr().mpintUnsigned(shared).toBytes()
            hs(ks); hs(qc); hs(qs); h.update(kEnc)
        } else if (kexAlg == "ecdh-sha2-nistp256") {
            val kp = java.security.KeyPairGenerator.getInstance("EC").run { initialize(java.security.spec.ECGenParameterSpec("secp256r1"), rnd); generateKeyPair() }
            val qc = EcP256.encode((kp.public as java.security.interfaces.ECPublicKey).w)
            sendKex(Wr(80).byte(MSG_KEX_ECDH_INIT).bytes(qc).toBytes())
            val rep = Rd(expect(MSG_KEX_ECDH_REPLY), 1)
            ks = rep.bytes(); val qs = rep.bytes(); sig = rep.bytes()
            val peer = java.security.KeyFactory.getInstance("EC").generatePublic(
                java.security.spec.ECPublicKeySpec(EcP256.decode(qs), (kp.public as java.security.interfaces.ECPublicKey).params))
            val shared = javax.crypto.KeyAgreement.getInstance("ECDH").run { init(kp.private); doPhase(peer, true); generateSecret() }
            kEnc = Wr().mpintUnsigned(shared).toBytes()
            hs(ks); hs(qc); hs(qs); h.update(kEnc)
        } else {
            val x = DhGroup14.newPrivate(rnd)
            val e = DhGroup14.public(x)
            sendKex(Wr(300).byte(MSG_KEX_ECDH_INIT).mpint(e).toBytes())
            val rep = Rd(expect(MSG_KEX_ECDH_REPLY), 1)
            ks = rep.bytes(); val f = rep.mpint(); sig = rep.bytes()
            kEnc = Wr().mpint(DhGroup14.shared(x, f)).toBytes()
            hs(ks); h.update(Wr().mpint(e).toBytes()); h.update(Wr().mpint(f).toBytes()); h.update(kEnc)
        }
        val hash = h.digest()
        if (!HostKeys.verify(hostAlg, ks, sig, hash)) throw SshProtocolException("bad host key signature")
        if (first) {
            val fp = HostKeys.fingerprint(ks)
            val known = cfg.hostKey
            if (known == null || known != fp) throw HostKeyException(fp, HostKeys.type(ks), known != null)
            hostKeyBlob = ks
            sessionId = hash
        } else if (!ks.contentEquals(hostKeyBlob)) {
            throw HostKeyException(HostKeys.fingerprint(ks), HostKeys.type(ks), true)
        }
        val sid = sessionId!!
        fun derive(letter: Char, n: Int): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(kEnc); md.update(hash); md.update(letter.code.toByte()); md.update(sid)
            var out = md.digest()
            while (out.size < n) { md.update(kEnc); md.update(hash); md.update(out); out += md.digest() }
            return out.copyOf(n)
        }
        val outCrypto = PacketCrypto(encCs, macCs, derive('C', PacketCrypto.keyLen(encCs)), derive('A', PacketCrypto.ivLen(encCs)),
            derive('E', PacketCrypto.macKeyLen(macCs)), true)
        val inCrypto = PacketCrypto(encSc, macSc, derive('D', PacketCrypto.keyLen(encSc)), derive('B', PacketCrypto.ivLen(encSc)),
            derive('F', PacketCrypto.macKeyLen(macSc)), false)
        wlock.withLock {
            writeLocked(byteArrayOf(MSG_NEWKEYS.toByte()), 1)
            pw.crypto = outCrypto
            if (strict) pw.seq = 0
        }
        expect(MSG_NEWKEYS)
        pr.crypto = inCrypto
        if (strict) pr.seq = 0
        kexCount++
        wlock.withLock {
            kexActive = false
            myKexInit = null
            sentSinceKex = 0; recvSinceKex = 0
            for (d in deferred) writeLocked(d, d.size)
            deferred.clear()
            kexDone.signalAll()
        }
    }

    private fun sendKex(p: ByteArray) = wlock.withLock { writeLocked(p, p.size) }

    /** the next packet during a key exchange, which must be of [type] */
    private fun expect(type: Int): ByteArray {
        val p = if (strict && kexCount == 0) pr.read().also { if (it[0].toInt() == MSG_DISCONNECT) { val r = Rd(it, 1); val c = r.int(); throw SshDisconnectException(c, r.str()) } } else readPacket()
        if (p[0].toInt() != type) throw SshProtocolException("expected message $type, got ${p[0].toInt() and 0xff}")
        return p
    }

    // ---- user authentication (RFC 4252, RFC 4256)

    /** the next packet of the setup phase (authentication, channel opening): handles global requests and re-keys */
    private fun nextSetup(): ByteArray {
        while (true) {
            val p = readPacket()
            when (p[0].toInt()) {
                MSG_KEXINIT -> { wlock.withLock { startKexLocked() }; kex(p) }
                MSG_GLOBAL_REQUEST -> { val r = Rd(p, 1); r.str(); if (r.bool()) send(byteArrayOf(MSG_REQUEST_FAILURE.toByte())) }
                MSG_REQUEST_SUCCESS, MSG_REQUEST_FAILURE -> {}
                MSG_USERAUTH_BANNER -> {}
                else -> return p
            }
        }
    }

    private fun auth() {
        send(Wr().byte(MSG_SERVICE_REQUEST).str("ssh-userauth").toBytes())
        val acc = nextSetup()
        if (acc[0].toInt() != MSG_SERVICE_ACCEPT) throw SshProtocolException("ssh-userauth refused")
        var methods = listOf("publickey", "password", "keyboard-interactive")
        val tried = HashSet<String>()
        while (true) {
            val m = when {
                cfg.privateKey != null && "publickey" in methods && "publickey" !in tried -> "publickey"
                cfg.password.isNotEmpty() && "password" in methods && "password" !in tried -> "password"
                cfg.password.isNotEmpty() && "keyboard-interactive" in methods && "keyboard-interactive" !in tried -> "keyboard-interactive"
                else -> throw SftpAuthException("authentication failed (server accepts: ${methods.joinToString(", ")})")
            }
            tried += m
            val res = when (m) {
                "publickey" -> authKey(cfg.privateKey!!)
                "password" -> authPassword()
                else -> authKeyboard()
            }
            if (res == null) return
            methods = res
        }
    }

    /** null on success, else the methods that can continue */
    private fun authResult(p: ByteArray): List<String>? = when (p[0].toInt()) {
        MSG_USERAUTH_SUCCESS -> null
        MSG_USERAUTH_FAILURE -> Rd(p, 1).nameList()
        else -> throw SshProtocolException("unexpected message ${p[0].toInt() and 0xff} during authentication")
    }

    private fun authKey(seed: ByteArray): List<String>? {
        val blob = SshKeys.ed25519Blob(Ed25519.publicKey(seed))
        val body = Wr().byte(MSG_USERAUTH_REQUEST).str(cfg.user).str("ssh-connection").str("publickey").bool(true)
            .str("ssh-ed25519").bytes(blob)
        val signed = Wr().bytes(sessionId!!).raw(body.buf, 0, body.size).toBytes()
        val sig = Wr().str("ssh-ed25519").bytes(Ed25519.sign(seed, signed)).toBytes()
        send(body.bytes(sig).toBytes())
        return authResult(nextSetup())
    }

    private fun authPassword(): List<String>? {
        send(Wr().byte(MSG_USERAUTH_REQUEST).str(cfg.user).str("ssh-connection").str("password").bool(false).str(cfg.password).toBytes())
        val p = nextSetup()
        if (p[0].toInt() == MSG_USERAUTH_PASSWD_CHANGEREQ) throw SftpAuthException("the server asks for a new password")
        return authResult(p)
    }

    private fun authKeyboard(): List<String>? {
        send(Wr().byte(MSG_USERAUTH_REQUEST).str(cfg.user).str("ssh-connection").str("keyboard-interactive").str("").str("").toBytes())
        var rounds = 0; var all = 0
        while (true) {
            val p = nextSetup()
            if (p[0].toInt() != MSG_USERAUTH_INFO_REQUEST) return authResult(p)
            val r = Rd(p, 1)
            r.str(); r.str(); r.str()
            val n = r.int()
            if (n !in 0..16) throw SshProtocolException("keyboard-interactive: $n questions")
            // (a round may ask nothing and only say something)
            if (n > 0 && ++rounds > 3 || ++all > 10) throw SftpAuthException("authentication failed (keyboard-interactive)")
            val w = Wr().byte(MSG_USERAUTH_INFO_RESPONSE).int(n)
            repeat(n) { w.str(cfg.password) }
            send(w.toBytes())
        }
    }

    // ---- the channel (RFC 4254)

    private fun openChannel() {
        send(Wr().byte(MSG_CHANNEL_OPEN).str("session").int(0).int(LOCAL_WINDOW).int(LOCAL_MAX_PACKET).toBytes())
        val p = nextSetup()
        if (p[0].toInt() == MSG_CHANNEL_OPEN_FAILURE) { val r = Rd(p, 5); r.int(); throw IOException("channel refused: ${r.str()}") }
        if (p[0].toInt() != MSG_CHANNEL_OPEN_CONFIRMATION) throw SshProtocolException("unexpected message ${p[0].toInt() and 0xff}")
        val r = Rd(p, 5)
        remoteId = r.int()
        remoteWindow = r.uint()
        remoteMaxPacket = r.int().coerceIn(1024, 1 shl 20)
        send(Wr().byte(MSG_CHANNEL_REQUEST).int(remoteChannel).str("subsystem").bool(true).str(cfg.subsystem).toBytes())
        while (true) {
            val q = nextSetup()
            when (q[0].toInt()) {
                MSG_CHANNEL_SUCCESS -> return
                MSG_CHANNEL_FAILURE -> throw IOException("the server refused the ${cfg.subsystem} subsystem")
                MSG_CHANNEL_WINDOW_ADJUST -> { val a = Rd(q, 5); synchronized(winLock) { remoteWindow += a.uint() } }
                else -> handleChannel(q)
            }
        }
    }

    /** writes [len] bytes of [b] to the channel, split by the server's window and packet size; callers serialize whole messages */
    fun channelWrite(b: ByteArray, off: Int, len: Int) {
        var o = off; var left = len
        while (left > 0) {
            var n: Int
            synchronized(winLock) {
                val deadline = System.currentTimeMillis() + READ_TIMEOUT_MS
                while (remoteWindow <= 0) {
                    checkOpen()
                    val wait = deadline - System.currentTimeMillis()
                    if (wait <= 0) { val e = SocketTimeoutException("SSH channel window stuck"); close(e); throw e }
                    winLock.wait(minOf(wait, 500))
                }
                n = minOf(left.toLong(), remoteWindow, (remoteMaxPacket - 64).toLong()).toInt()
                remoteWindow -= n
            }
            val w = Wr(n + 16).byte(MSG_CHANNEL_DATA).int(remoteChannel).bytes(b, o, n)
            send(w.buf, w.size)
            o += n; left -= n
        }
    }

    private fun handleChannel(p: ByteArray) {
        when (p[0].toInt()) {
            MSG_CHANNEL_DATA, MSG_CHANNEL_EXTENDED_DATA -> {
                val r = Rd(p, 5)
                if (p[0].toInt() == MSG_CHANNEL_EXTENDED_DATA) r.int()
                val at = r.skipBytes(); val n = r.lastLen
                localWindow -= n
                if (localWindow < 0) throw SshProtocolException("the server overran the channel window")
                if (p[0].toInt() == MSG_CHANNEL_DATA) onData(p, at, n)
                localConsumed += n
                if (localConsumed >= LOCAL_WINDOW / 2) {
                    sendFromReader(Wr(16).byte(MSG_CHANNEL_WINDOW_ADJUST).int(remoteChannel).int(localConsumed.toInt()).toBytes())
                    localWindow += localConsumed; localConsumed = 0
                }
            }
            MSG_CHANNEL_WINDOW_ADJUST -> {
                val r = Rd(p, 5)
                synchronized(winLock) { remoteWindow += r.uint(); winLock.notifyAll() }
            }
            MSG_CHANNEL_EOF -> {}
            MSG_CHANNEL_CLOSE -> {
                sendFromReader(Wr(8).byte(MSG_CHANNEL_CLOSE).int(remoteChannel).toBytes())
                throw IOException("the server closed the channel")
            }
            MSG_CHANNEL_REQUEST -> {
                val r = Rd(p, 5); r.str()
                if (r.bool()) sendFromReader(Wr(8).byte(MSG_CHANNEL_FAILURE).int(remoteChannel).toBytes())
            }
            MSG_CHANNEL_SUCCESS, MSG_CHANNEL_FAILURE -> {}
            else -> sendFromReader(Wr(8).byte(MSG_UNIMPLEMENTED).int(pr.seq - 1).toBytes())
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val p = readPacket()
                when (p[0].toInt()) {
                    MSG_KEXINIT -> { wlock.withLock { startKexLocked() }; kex(p) }
                    MSG_GLOBAL_REQUEST -> { val r = Rd(p, 1); r.str(); if (r.bool()) sendFromReader(byteArrayOf(MSG_REQUEST_FAILURE.toByte())) }
                    MSG_REQUEST_SUCCESS, MSG_REQUEST_FAILURE -> {}
                    else -> handleChannel(p)
                }
                if (recvSinceKex > cfg.rekeyBytes) wlock.withLock { startKexLocked() }
            }
        } catch (e: IOException) {
            close(e)
        } catch (e: Exception) { // (a key that is not one: GeneralSecurityException)
            close(IOException("SSH reader failed", e))
        } catch (e: OutOfMemoryError) {
            close(IOException("SSH reader: out of memory"))
        }
    }

    private fun fail(e: IOException) { close(e) }

    /** closes the connection; pending and later calls fail with [why] */
    fun close(why: IOException = IOException("connection closed")) {
        synchronized(this) {
            if (closed) return
            failure = why
            closed = true
        }
        try {
            if (wlock.tryLock(100, TimeUnit.MILLISECONDS)) {
                try { if (!kexActive) pw.write(Wr().byte(MSG_DISCONNECT).int(11).str("bye").str("").toBytes()) } catch (_: Exception) {} finally { wlock.unlock() }
            }
        } catch (_: InterruptedException) {}
        try { socket.close() } catch (_: IOException) {}
        synchronized(winLock) { winLock.notifyAll() }
        wlock.withLock { kexDone.signalAll() }
        try { onClose(why) } catch (_: Exception) {}
    }

    companion object {
        const val CLIENT_VERSION = "SSH-2.0-Teluma_1.0"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 30_000
        const val SETUP_TIMEOUT_MS = 90_000L
        const val LOCAL_WINDOW = 4 * 1024 * 1024
        const val LOCAL_MAX_PACKET = 64 * 1024

        const val MSG_DISCONNECT = 1; const val MSG_IGNORE = 2; const val MSG_UNIMPLEMENTED = 3; const val MSG_DEBUG = 4
        const val MSG_SERVICE_REQUEST = 5; const val MSG_SERVICE_ACCEPT = 6; const val MSG_EXT_INFO = 7
        const val MSG_KEXINIT = 20; const val MSG_NEWKEYS = 21
        const val MSG_KEX_ECDH_INIT = 30; const val MSG_KEX_ECDH_REPLY = 31
        const val MSG_USERAUTH_REQUEST = 50; const val MSG_USERAUTH_FAILURE = 51; const val MSG_USERAUTH_SUCCESS = 52
        const val MSG_USERAUTH_BANNER = 53; const val MSG_USERAUTH_PASSWD_CHANGEREQ = 60
        const val MSG_USERAUTH_INFO_REQUEST = 60; const val MSG_USERAUTH_INFO_RESPONSE = 61
        const val MSG_GLOBAL_REQUEST = 80; const val MSG_REQUEST_SUCCESS = 81; const val MSG_REQUEST_FAILURE = 82
        const val MSG_CHANNEL_OPEN = 90; const val MSG_CHANNEL_OPEN_CONFIRMATION = 91; const val MSG_CHANNEL_OPEN_FAILURE = 92
        const val MSG_CHANNEL_WINDOW_ADJUST = 93; const val MSG_CHANNEL_DATA = 94; const val MSG_CHANNEL_EXTENDED_DATA = 95
        const val MSG_CHANNEL_EOF = 96; const val MSG_CHANNEL_CLOSE = 97; const val MSG_CHANNEL_REQUEST = 98
        const val MSG_CHANNEL_SUCCESS = 99; const val MSG_CHANNEL_FAILURE = 100

        /** connects, authenticates and opens the subsystem channel; throws [HostKeyException] for an unknown or changed host key */
        fun open(cfg: SftpConfig): SshConnection {
            val c = SshConnection(cfg)
            try { c.connect() } catch (e: IOException) {
                c.closeQuietly(); throw e
            } catch (e: Exception) {
                c.closeQuietly(); throw IOException("SSH setup failed: ${e.message}", e)
            }
            return c
        }
    }

    /** drops the TCP connection without telling anyone, as a dead network would (tests) */
    fun killSocket() { try { socket.close() } catch (_: IOException) {} }

    private fun closeQuietly() {
        closed = true
        try { if (::socket.isInitialized) socket.close() } catch (_: IOException) {}
    }
}
