package com.thoxy.teluma.sftp

import com.thoxy.teluma.util.sftp.Ed25519
import com.thoxy.teluma.util.sftp.HostKeyException
import com.thoxy.teluma.util.sftp.HostKeys
import com.thoxy.teluma.util.sftp.PacketCrypto
import com.thoxy.teluma.util.sftp.PacketReader
import com.thoxy.teluma.util.sftp.PacketWriter
import com.thoxy.teluma.util.sftp.Rd
import com.thoxy.teluma.util.sftp.SftpAuthException
import com.thoxy.teluma.util.sftp.SftpConfig
import com.thoxy.teluma.util.sftp.SftpFramer
import com.thoxy.teluma.util.sftp.SftpFs
import com.thoxy.teluma.util.sftp.SftpSession
import com.thoxy.teluma.util.sftp.SshConnection
import com.thoxy.teluma.util.sftp.SshKeys
import com.thoxy.teluma.util.sftp.SshProtocolException
import com.thoxy.teluma.util.sftp.Wr
import com.thoxy.teluma.util.sftp.X25519
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** What the server of one connection does wrong. */
private class SshScript(
    /** the step it closes the connection at: "version", "kexinit", "reply", "auth", "channel", "read" (its third READ) */
    val cut: String? = null,
    val badSignature: Boolean = false,
    /** signs with a key that is not the one it shows */
    val otherKeySigns: Boolean = false,
    val hostSeed: ByteArray = HOST,
    /** changes a byte of its third READ answer on the way */
    val tamper: Boolean = false,
    val cipher: String = "aes128-gcm@openssh.com",
    val mac: String = "hmac-sha2-256",
) {
    companion object { val HOST = ByteArray(32) { 1 } }
}

/** An SSH server with an SFTP subsystem that follows a script, one for each connection: enough for the client's ways to fail. */
private class SshServer(private val files: Map<String, ByteArray>, private val script: (Int) -> SshScript) : AutoCloseable {
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val connections = AtomicInteger()
    /** the passwords it was told, whatever it did next */
    val passwords: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var userKey: ByteArray? = null
    private val sockets: MutableList<Socket> = Collections.synchronizedList(ArrayList())

    init {
        thread { while (true) { val s = server.accept(); sockets += s; val n = connections.incrementAndGet(); thread { s.use { Session(it, script(n)).run() } } } }
    }

    private fun thread(f: () -> Unit) = Thread { try { f() } catch (_: IOException) {} }.apply { isDaemon = true; start() }
    override fun close() { server.close(); synchronized(sockets) { sockets.forEach { it.close() } } }

    private inner class Session(val sock: Socket, val s: SshScript) {
        private var flip = false
        private val input = sock.getInputStream().buffered()
        private val out = object : OutputStream() {
            val o = sock.getOutputStream()
            override fun write(b: Int) = o.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (flip) { flip = false; b[off + len / 2] = (b[off + len / 2].toInt() xor 1).toByte() }
                o.write(b, off, len)
            }
            override fun flush() = o.flush()
        }
        private val pr = PacketReader(input)
        private val pw = PacketWriter(out)
        private var clientVersion = ""
        private var session: ByteArray? = null
        private var reads = 0

        private fun at(step: String) { if (s.cut == step) { sock.close(); throw IOException("cut") } }

        fun run() {
            out.write("a line before the version\r\n$VERSION\r\n".toByteArray()); out.flush()
            val l = StringBuilder()
            while (true) { val c = input.read(); if (c < 0) return; if (c == '\n'.code) break; l.append(c.toChar()) }
            clientVersion = l.toString().trimEnd('\r')
            at("version")
            kex(null)
            auth()
            channel()
        }

        private fun next(): ByteArray {
            while (true) {
                val p = pr.read()
                when (p[0].toInt()) {
                    SshConnection.MSG_KEXINIT -> kex(p)
                    SshConnection.MSG_DISCONNECT -> throw IOException("bye")
                    else -> return p
                }
            }
        }

        private fun kex(theirs: ByteArray?) {
            val mine = Wr().byte(SshConnection.MSG_KEXINIT).raw(ByteArray(16)).str("curve25519-sha256,kex-strict-s-v00@openssh.com").str("ssh-ed25519")
                .str(s.cipher).str(s.cipher).str(s.mac).str(s.mac).str("none").str("none").str("").str("").bool(false).int(0).toBytes()
            pw.write(mine)
            val init = theirs ?: pr.read()
            at("kexinit")
            val qc = Rd(pr.read(), 1).bytes()
            at("reply")
            val priv = ByteArray(32) { (it + 9).toByte() }
            val qs = X25519.publicKey(priv)
            val ks = SshKeys.ed25519Blob(Ed25519.publicKey(s.hostSeed))
            val k = Wr().mpintUnsigned(X25519.scalarMult(priv, qc)).toBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(Wr().str(clientVersion).str(VERSION).bytes(init).bytes(mine).bytes(ks).bytes(qc).bytes(qs).raw(k).toBytes())
            val sig = Ed25519.sign(if (s.otherKeySigns) ByteArray(32) { 77 } else s.hostSeed, hash)
            if (s.badSignature) sig[3] = (sig[3].toInt() xor 1).toByte()
            pw.write(Wr().byte(SshConnection.MSG_KEX_ECDH_REPLY).bytes(ks).bytes(qs).bytes(Wr().str("ssh-ed25519").bytes(sig).toBytes()).toBytes())
            val sid = session ?: hash.also { session = it }
            fun derive(c: Char, n: Int): ByteArray {
                fun md(vararg p: ByteArray) = MessageDigest.getInstance("SHA-256").run { p.forEach { update(it) }; digest() }
                var o = md(k, hash, byteArrayOf(c.code.toByte()), sid)
                while (o.size < n) o += md(k, hash, o)
                return o.copyOf(n)
            }
            val mac = s.mac.takeIf { !s.cipher.endsWith("-gcm@openssh.com") }
            fun crypto(iv: Char, key: Char, m: Char, enc: Boolean) =
                PacketCrypto(s.cipher, mac, derive(key, PacketCrypto.keyLen(s.cipher)), derive(iv, PacketCrypto.ivLen(s.cipher)), derive(m, PacketCrypto.macKeyLen(mac)), enc)
            pw.write(byteArrayOf(SshConnection.MSG_NEWKEYS.toByte()))
            pw.crypto = crypto('B', 'D', 'F', true); pw.seq = 0
            val nk = pr.read()
            if (nk[0].toInt() != SshConnection.MSG_NEWKEYS) throw IOException("no NEWKEYS")
            pr.crypto = crypto('A', 'C', 'E', false); pr.seq = 0
        }

        private fun auth() {
            next()
            pw.write(Wr().byte(SshConnection.MSG_SERVICE_ACCEPT).str("ssh-userauth").toBytes())
            while (true) {
                val p = next()
                val r = Rd(p, 1)
                val user = r.str(); r.str()
                val ok = when (r.str()) {
                    "password" -> { r.bool(); val pass = r.str(); passwords += pass; user == USER && pass == PASS }
                    "publickey" -> {
                        r.bool(); r.str()
                        val blob = r.bytes(); val end = r.pos
                        val sig = Rd(r.bytes()).run { str(); bytes() }
                        val known = userKey
                        known != null && blob.contentEquals(SshKeys.ed25519Blob(known)) && Ed25519.verify(known, Wr().bytes(session!!).raw(p, 0, end).toBytes(), sig)
                    }
                    else -> false
                }
                at("auth")
                if (ok) { pw.write(byteArrayOf(SshConnection.MSG_USERAUTH_SUCCESS.toByte())); return }
                pw.write(Wr().byte(SshConnection.MSG_USERAUTH_FAILURE).str("publickey,password").bool(false).toBytes())
            }
        }

        private fun channel() {
            next()
            at("channel")
            pw.write(Wr().byte(SshConnection.MSG_CHANNEL_OPEN_CONFIRMATION).int(0).int(7).int(Int.MAX_VALUE).int(32768).toBytes())
            next()
            pw.write(Wr().byte(SshConnection.MSG_CHANNEL_SUCCESS).int(0).toBytes())
            val f = SftpFramer { sftp(it) }
            while (true) {
                val p = next()
                if (p[0].toInt() != SshConnection.MSG_CHANNEL_DATA) continue
                val r = Rd(p, 5); val o = r.skipBytes()
                f.feed(p, o, r.lastLen)
            }
        }

        private fun answer(type: Int, id: Int?, body: Wr.() -> Unit) {
            val m = Wr().byte(type)
            if (id != null) m.int(id)
            m.body()
            pw.write(Wr().byte(SshConnection.MSG_CHANNEL_DATA).int(0).bytes(Wr().bytes(m.toBytes()).toBytes()).toBytes())
        }

        private fun sftp(m: ByteArray) {
            val type = m[0].toInt()
            if (type == SftpSession.FXP_INIT) { answer(SftpSession.FXP_VERSION, null) { int(3) }; return }
            val r = Rd(m, 1)
            val id = r.int()
            fun status(c: Int) = answer(SftpSession.FXP_STATUS, id) { int(c).str("status $c").str("") }
            when (type) {
                SftpSession.FXP_REALPATH -> answer(SftpSession.FXP_NAME, id) { int(1).str("/home").str("/home").int(0) }
                SftpSession.FXP_STAT, SftpSession.FXP_LSTAT -> {
                    val f = files[r.str().removePrefix("/home/")]
                    if (f == null) status(SftpSession.FX_NO_SUCH_FILE) else answer(SftpSession.FXP_ATTRS, id) { int(5).long(f.size.toLong()).int(0x81A4) }
                }
                SftpSession.FXP_OPEN -> { val n = r.str().removePrefix("/home/"); if (n in files) answer(SftpSession.FXP_HANDLE, id) { str(n) } else status(SftpSession.FX_NO_SUCH_FILE) }
                SftpSession.FXP_READ -> {
                    val f = files.getValue(r.str()); val off = r.long(); val n = r.int()
                    if (++reads == 3) { at("read"); if (s.tamper) flip = true }
                    if (off >= f.size) status(SftpSession.FX_EOF) else answer(SftpSession.FXP_DATA, id) { bytes(f, off.toInt(), minOf(n, f.size - off.toInt())) }
                }
                SftpSession.FXP_CLOSE -> status(SftpSession.FX_OK)
                else -> status(8)
            }
        }
    }

    companion object { const val VERSION = "SSH-2.0-Scripted_1"; const val USER = "ann"; const val PASS = "pässword" }
}

/** The SSH and SFTP client against a server that misbehaves on purpose: nothing has to be installed (TEST-1). */
class SshScriptedServerTest {
    private val data = ByteArray(700_000) { (it * 31 + it / 7).toByte() }
    private val open = ArrayList<AutoCloseable>()
    @After fun stop() { open.forEach { it.close() } }

    private fun server(script: (Int) -> SshScript = { SshScript() }) = SshServer(mapOf("a.ts" to data), script).also { open += it }
    private fun print(seed: ByteArray) = HostKeys.fingerprint(SshKeys.ed25519Blob(Ed25519.publicKey(seed)))
    private fun cfg(s: SshServer, password: String = SshServer.PASS, hostKey: String? = print(SshScript.HOST)) =
        SftpConfig("127.0.0.1", s.port, SshServer.USER, password, hostKey = hostKey)
    private fun fs(c: SftpConfig) = SftpFs(c).also { open += AutoCloseable { it.close() } }

    /** what [f] fails with, and that it did not wait for a time limit to do so */
    private fun failure(f: () -> Unit): Throwable {
        val t = System.nanoTime()
        val e = try { f(); null } catch (e: IOException) { e }
        assertTrue("it worked", e != null)
        assertTrue("it took too long: $e", System.nanoTime() - t < 10_000_000_000L)
        return e!!
    }

    @Test fun aGoodServerIsRead() {
        for ((c, m) in listOf("aes128-gcm@openssh.com" to "hmac-sha2-256", "aes256-ctr" to "hmac-sha2-512", "aes128-ctr" to "hmac-sha2-256-etm@openssh.com")) {
            val s = server { SshScript(cipher = c, mac = m) }
            val f = fs(cfg(s))
            assertEquals(data.size.toLong(), f.stat("a.ts")!!.size)
            assertNull(f.stat("none"))
            assertArrayEquals(data, f.openRead("a.ts", 0).use { it.readBytes() })
            assertArrayEquals(data.copyOfRange(600_000, data.size), f.openRead("a.ts", 600_000).use { it.readBytes() })
            assertTrue(f.strictKex())
            assertEquals(1, s.connections.get())
        }
    }

    @Test fun theKeysAreRenewedWhileReading() {
        val f = fs(cfg(server()).copy(rekeyBytes = 200_000))
        assertArrayEquals(data, f.openRead("a.ts", 0).use { it.readBytes() })
        assertTrue("${f.kexCount()}", f.kexCount() > 1)
    }

    /** the first time the key is told, not trusted; the password is not given before the key is the right one */
    @Test fun anUnknownOrChangedHostKeyIsRefused() {
        val s = server()
        val first = failure { fs(cfg(s, hostKey = null)).connect() } as HostKeyException
        assertFalse(first.changed)
        assertEquals(print(SshScript.HOST), first.fingerprint)
        val other = failure { fs(cfg(s, hostKey = print(ByteArray(32) { 2 }))).connect() } as HostKeyException
        assertTrue(other.changed)
        assertTrue(s.passwords.isEmpty())
        fs(cfg(s, hostKey = first.fingerprint)).connect()
        assertEquals(listOf(SshServer.PASS), s.passwords.toList())
    }

    /** the server's key is shown by somebody who does not have it */
    @Test fun aWrongSignatureIsRefused() {
        for (x in listOf(SshScript(badSignature = true), SshScript(otherKeySigns = true))) {
            val s = server { x }
            for (known in listOf(print(SshScript.HOST), null)) {
                val e = failure { fs(cfg(s, hostKey = known)).connect() }
                assertTrue("$e", e is SshProtocolException && "signature" in e.message!!)
            }
            assertTrue(s.passwords.isEmpty())
        }
    }

    @Test fun aWrongPasswordIsSaidAndNotTriedAgain() {
        val s = server()
        assertTrue(failure { fs(cfg(s, password = "wrong")).connect() } is SftpAuthException)
        assertEquals(listOf("wrong"), s.passwords.toList())
        assertEquals(1, s.connections.get())
    }

    @Test fun aKeyOfTheUserSignsIn() {
        val s = server()
        val seed = ByteArray(32) { 5 }
        s.userKey = SshKeys.publicKey(seed)
        fs(cfg(s, password = "").copy(privateKey = seed)).connect()
        assertTrue(failure { fs(cfg(s, password = "").copy(privateKey = ByteArray(32) { 6 })).connect() } is SftpAuthException)
        // a key the server does not know, then the password
        fs(cfg(s).copy(privateKey = ByteArray(32) { 6 })).connect()
    }

    /** a connection cut while signing in is a cut, never a wrong password or a wrong key */
    @Test fun aConnectionCutWhileSigningIn() {
        for (step in listOf("version", "kexinit", "reply", "auth", "channel")) {
            val e = failure { fs(cfg(server { SshScript(cut = step) })).connect() }
            assertFalse("$step: $e", e is SftpAuthException || e is HostKeyException || e is SshProtocolException)
        }
    }

    @Test fun aConnectionCutWhileReadingIsMadeAgainOnce() {
        val s = server { SshScript(cut = if (it == 1) "read" else null) }
        val f = fs(cfg(s))
        // (a connection that was open before the call: it may have gone stale)
        f.connect()
        val b = ByteArray(1000)
        assertEquals(1000, f.read("a.ts", 0, b, 0, 1000))
        assertArrayEquals(data.copyOf(1000), b)
        assertEquals(2, s.connections.get())
        // a server that always cuts: an error, not one connection after another
        val bad = server { SshScript(cut = "read") }
        val g = fs(cfg(bad))
        g.connect()
        failure { g.read("a.ts", 0, b, 0, 1000) }
        assertTrue("${bad.connections.get()}", bad.connections.get() <= 2)
    }

    /** the server came back as somebody else: the connection made again checks its key too */
    @Test fun theKeyIsCheckedAgainOnANewConnection() {
        val s = server { if (it == 1) SshScript(cut = "read") else SshScript(hostSeed = ByteArray(32) { 3 }) }
        val f = fs(cfg(s))
        f.connect()
        val e = failure { f.read("a.ts", 0, ByteArray(1000), 0, 1000) }
        assertTrue("$e", e is HostKeyException && e.changed)
        assertEquals(1, s.passwords.size)
    }

    /** bytes changed on the way are never given as the file's */
    @Test fun aChangedPacketIsNotTaken() {
        for ((c, m) in listOf("aes128-gcm@openssh.com" to "hmac-sha2-256", "aes128-ctr" to "hmac-sha2-256", "aes128-ctr" to "hmac-sha2-256-etm@openssh.com")) {
            val s = server { SshScript(tamper = true, cipher = c, mac = m) }
            failure { fs(cfg(s)).openRead("a.ts", 0).use { it.readBytes() } }
        }
    }
}
