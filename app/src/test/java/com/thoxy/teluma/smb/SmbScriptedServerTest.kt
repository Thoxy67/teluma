package com.thoxy.teluma.smb

import com.thoxy.teluma.util.smb.Le
import com.thoxy.teluma.util.smb.Ntlm
import com.thoxy.teluma.util.smb.Smb2
import com.thoxy.teluma.util.smb.SmbClient
import com.thoxy.teluma.util.smb.SmbConfig
import com.thoxy.teluma.util.smb.SmbCrypto
import com.thoxy.teluma.util.smb.SmbException
import com.thoxy.teluma.util.smb.Spnego
import com.thoxy.teluma.util.smb.le16
import com.thoxy.teluma.util.smb.le32
import com.thoxy.teluma.util.smb.le64
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** What the server of one connection does wrong. */
private class SmbScript(
    /** the step it closes the connection at: "negotiate", "challenge", "login", "tree", "read" */
    val cut: String? = null,
    /** the answer whose signature is wrong, or missing: "login", "tree", "read" */
    val badSignature: String? = null,
    val unsigned: String? = null,
    /** changes a byte of the file in its answer, after signing or sealing it */
    val tamper: Boolean = false,
    val encrypt: Boolean = false,
    /** answers a read in clear although the session is encrypted */
    val clearRead: Boolean = false,
    /** says "come in" whatever the password, as somebody in the place of the server would */
    val anyPassword: Boolean = false,
    val guest: Boolean = false,
)

/** An SMB2/3 server of one share that follows a script, one for each connection: enough for the client's ways to fail. */
private class SmbServer(private val files: Map<String, ByteArray>, private val script: (Int) -> SmbScript) : AutoCloseable {
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val connections = AtomicInteger()
    /** the requests of a signed session that came without a right signature, or in clear when it is encrypted */
    val unprotected: MutableList<Int> = Collections.synchronizedList(ArrayList())
    private val sockets: MutableList<Socket> = Collections.synchronizedList(ArrayList())

    init {
        thread { while (true) { val s = server.accept(); sockets += s; val n = connections.incrementAndGet(); thread { s.use { Session(it, script(n)).run() } } } }
    }

    private fun thread(f: () -> Unit) = Thread { try { f() } catch (_: IOException) {} }.apply { isDaemon = true; start() }
    override fun close() { server.close(); synchronized(sockets) { sockets.forEach { it.close() } } }

    private inner class Session(val sock: Socket, val s: SmbScript) {
        private val input = DataInputStream(sock.getInputStream().buffered())
        private var dialect = 0
        private var hash = ByteArray(64)
        private var signKey: ByteArray? = null
        private var toClient = ByteArray(0)
        private var fromClient = ByteArray(0)
        private var sealed = false
        private var rounds = 0
        private val gcm get() = dialect == Smb2.D311

        private fun sha512(a: ByteArray, b: ByteArray) = MessageDigest.getInstance("SHA-512").run { update(a); update(b); digest() }
        private fun at(step: String) { if (s.cut == step) { sock.close(); throw IOException("cut") } }

        fun run() {
            while (true) {
                val raw = ByteArray(input.readInt() and 0xffffff).also { input.readFully(it) }
                val clear = raw[0] == 0xfe.toByte()
                val m = Smb2.Msg(if (clear) raw else open(raw))
                signKey?.let { k ->
                    val c = m.raw.copyOf().also { java.util.Arrays.fill(it, 48, 64, 0) }
                    if (if (sealed) clear else !Smb2.signature(dialect, k, c).contentEquals(m.raw.copyOfRange(48, 64))) unprotected += m.cmd
                }
                when (m.cmd) {
                    Smb2.NEGOTIATE -> negotiate(m)
                    Smb2.SESSION_SETUP -> login(m)
                    Smb2.TREE_CONNECT -> { at("tree"); answer(m, 0, Le().i16(16).i8(1).i8(0).i32(0).i32(0).i32(0x1f01ff), "tree") }
                    Smb2.CREATE -> create(m)
                    Smb2.READ -> read(m)
                    Smb2.CLOSE -> answer(m, 0, Le().i16(60).zeros(58))
                    else -> answer(m, 0, Le().i16(4).i16(0))
                }
            }
        }

        private fun negotiate(m: Smb2.Msg) {
            at("negotiate")
            dialect = (0 until m.u16(2)).map { m.u16(36 + 2 * it) }.max()
            val b = Le().i16(65).i16(1).i16(dialect).i16(if (gcm) 2 else 0).zeros(16)
            b.i32(Smb2.CAP_LARGE_MTU or Smb2.CAP_ENCRYPTION).i32(1 shl 16).i32(1 shl 16).i32(1 shl 16).i64(0).i64(0)
            b.i16(Smb2.HEADER + 64).i16(0).i32(if (gcm) Smb2.HEADER + 64 else 0)
            if (gcm) {
                b.i16(1).i16(38).i32(0).i16(1).i16(32).i16(1).zeros(32).zeros(2)
                b.i16(2).i16(4).i32(0).i16(1).i16(Smb2.CIPHER_GCM)
            }
            hash = sha512(hash, m.raw)
            hash = sha512(hash, answer(m, 0, b))
        }

        private fun login(m: Smb2.Msg) {
            val token = Spnego.ntlmOf(m.slice(m.u16(12), m.u16(14)))!!
            hash = sha512(hash, m.raw)
            if (++rounds == 1) {
                at("challenge")
                val info = Le().i16(Ntlm.AV_TIMESTAMP).i16(8).bytes(Ntlm.fileTime(1_700_000_000_000)).i32(0).toByteArray()
                val c = Le().bytes("NTLMSSP\u0000".toByteArray()).i32(2).i16(0).i16(0).i32(56)
                    .i32(Ntlm.UNICODE or Ntlm.NTLM or Ntlm.SIGN or Ntlm.EXTENDED_SESSIONSECURITY or Ntlm.TARGET_INFO or Ntlm.KEY_EXCH or Ntlm.N128)
                    .bytes(CHALLENGE).i64(0).i16(info.size).i16(info.size).i32(56).i64(0).bytes(info).toByteArray()
                val t = Spnego.resp(c)
                hash = sha512(hash, answer(m, Smb2.STATUS_MORE_PROCESSING, Le().i16(9).i16(0).i16(Smb2.HEADER + 8).i16(t.size).bytes(t)))
                return
            }
            at("login")
            fun field(o: Int) = token.copyOfRange(le32(token, o + 4), le32(token, o + 4) + le16(token, o))
            val nt = field(20)
            val key = Ntlm.ntowfv2(PASS, String(field(36), Charsets.UTF_16LE), String(field(28), Charsets.UTF_16LE))
            val (want, base) = Ntlm.ntlmv2(key, CHALLENGE, nt.copyOfRange(16, nt.size))
            if (!want.contentEquals(nt) && !s.anyPassword && !s.guest) { answer(m, Smb2.STATUS_LOGON_FAILURE, Le().i16(9).i16(0).i32(0)); return }
            if (!s.guest) {
                val k = SmbCrypto.rc4(base, field(52))
                fun z(x: String) = (x + "\u0000").toByteArray()
                if (dialect < Smb2.D300) signKey = k
                else if (dialect == Smb2.D311) { signKey = SmbCrypto.kdf(k, z("SMBSigningKey"), hash); fromClient = SmbCrypto.kdf(k, z("SMBC2SCipherKey"), hash); toClient = SmbCrypto.kdf(k, z("SMBS2CCipherKey"), hash) }
                else { signKey = SmbCrypto.kdf(k, z("SMB2AESCMAC"), z("SmbSign")); fromClient = SmbCrypto.kdf(k, z("SMB2AESCCM"), z("ServerIn ")); toClient = SmbCrypto.kdf(k, z("SMB2AESCCM"), z("ServerOut")) }
            }
            val flags = if (s.guest) Smb2.SESSION_GUEST else if (s.encrypt) Smb2.SESSION_ENCRYPT else 0
            answer(m, 0, Le().i16(9).i16(flags).i16(Smb2.HEADER + 8).i16(0), "login")
            sealed = s.encrypt
        }

        private fun create(m: Smb2.Msg) {
            val name = String(m.slice(m.u16(44), m.u16(46)), Charsets.UTF_16LE)
            val f = files[name]
            if (f == null) answer(m, Smb2.STATUS_OBJECT_NAME_NOT_FOUND, Le().i16(9).i16(0).i32(0))
            else answer(m, 0, Le().i16(89).zeros(46).i64(f.size.toLong()).i32(0x80).i32(0).bytes(name.toByteArray().copyOf(16)).i64(0))
        }

        private fun read(m: Smb2.Msg) {
            at("read")
            val f = files.getValue(String(m.slice(Smb2.HEADER + 16, 16)).trimEnd('\u0000'))
            val off = m.u64(8).toInt()
            if (off >= f.size) { answer(m, Smb2.STATUS_END_OF_FILE, Le().i16(9).i16(0).i32(0)); return }
            val d = f.copyOfRange(off, minOf(f.size, off + m.u32(4)))
            answer(m, 0, Le().i16(17).i8(Smb2.HEADER + 16).i8(0).i32(d.size).i32(0).i32(0).bytes(d), "read")
        }

        /** sends the answer to [m]; returns it as it is without its frame */
        private fun answer(m: Smb2.Msg, status: Int, body: Le, step: String = ""): ByteArray {
            val h = Le().bytes(byteArrayOf(0xfe.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())).i16(64).i16(1).i32(status).i16(m.cmd).i16(64)
                .i32(Smb2.FLAG_RESPONSE).i32(0).i64(le64(m.raw, 24)).i32(0).i32(5).i64(0x1234).zeros(16).bytes(body.toByteArray()).toByteArray()
            val k = signKey
            val seal = sealed && !(s.clearRead && step == "read")
            if (k != null && !sealed && s.unsigned != step) {
                h[16] = (h[16].toInt() or Smb2.FLAG_SIGNED).toByte()
                Smb2.signature(dialect, k, h).copyInto(h, 48)
                if (s.badSignature == step) h[50] = (h[50].toInt() xor 1).toByte()
            }
            val wire = if (seal) seal(h) else h
            if (s.tamper && step == "read") wire[wire.size - 5] = (wire[wire.size - 5].toInt() xor 1).toByte()
            sock.getOutputStream().apply { write(java.nio.ByteBuffer.allocate(4 + wire.size).putInt(wire.size).put(wire).array()); flush() }
            return h
        }

        private fun seal(msg: ByteArray): ByteArray {
            val nonce = ByteArray(if (gcm) 12 else 11).also { java.security.SecureRandom().nextBytes(it) }
            val aad = Le().bytes(nonce).zeros(16 - nonce.size).i32(msg.size).i16(0).i16(1).i64(0x1234).toByteArray()
            val ct = if (gcm) SmbCrypto.gcm(toClient, nonce, aad, msg, false) else SmbCrypto.ccm(toClient, nonce, aad, msg, 16, false)
            return Le().bytes(byteArrayOf(0xfd.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())).bytes(ct.copyOfRange(msg.size, ct.size)).bytes(aad).bytes(ct.copyOf(msg.size)).toByteArray()
        }

        private fun open(raw: ByteArray): ByteArray {
            val nonce = raw.copyOfRange(20, 20 + if (gcm) 12 else 11)
            val data = raw.copyOfRange(52, raw.size) + raw.copyOfRange(4, 20)
            val aad = raw.copyOfRange(20, 52)
            return if (gcm) SmbCrypto.gcm(fromClient, nonce, aad, data, true) else SmbCrypto.ccm(fromClient, nonce, aad, data, 16, true)
        }
    }

    companion object { const val PASS = "pässword"; val CHALLENGE = ByteArray(8) { (it + 1).toByte() } }
}

/** The SMB client against a server that misbehaves on purpose: nothing has to be installed (TEST-1). */
class SmbScriptedServerTest {
    private val data = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
    private val open = ArrayList<AutoCloseable>()
    @After fun stop() { open.forEach { it.close() } }

    private val all = Smb2.DIALECTS.toList()
    private fun server(script: (Int) -> SmbScript = { SmbScript() }) = SmbServer(mapOf("a.ts" to data), script).also { open += it }
    private fun client(s: SmbServer, dialect: Int = Smb2.D311, password: String = SmbServer.PASS, user: String = "ann") =
        SmbClient(SmbConfig("127.0.0.1", "tv", user, password, port = s.port), intArrayOf(dialect), 10_000).also { c -> open += AutoCloseable { c.close() } }

    /** what [f] fails with, and that it did not wait for a time limit to do so */
    private fun failure(f: () -> Unit): Throwable {
        val t = System.nanoTime()
        val e = try { f(); null } catch (e: IOException) { e }
        assertTrue("it worked", e != null)
        assertTrue("it took too long: $e", System.nanoTime() - t < 8_000_000_000L)
        return e!!
    }

    private fun readAll(c: SmbClient) = c.openRead("a.ts", 0).use { it.readBytes() }

    @Test fun aGoodServerIsRead() {
        for (d in all) for (encrypt in if (d >= Smb2.D300) listOf(false, true) else listOf(false)) {
            val s = server { SmbScript(encrypt = encrypt) }
            val c = client(s, d)
            assertEquals(data.size.toLong(), c.stat("a.ts")!!.size)
            assertNull(c.stat("none"))
            assertArrayEquals(data, readAll(c))
            assertEquals(d, c.dialect)
            assertEquals(encrypt, c.encrypting)
            assertTrue(c.signing)
            // each request was signed, or encrypted
            assertEquals(emptyList<Int>(), s.unprotected.toList())
            assertEquals(1, s.connections.get())
        }
    }

    @Test fun aWrongPasswordIsSaidAndNotTriedAgain() {
        for (d in all) {
            val s = server()
            val e = failure { client(s, d, password = "wrong").list("") }
            assertTrue("$e", e is SmbException && e.status == Smb2.STATUS_LOGON_FAILURE)
            assertEquals(1, s.connections.get())
        }
    }

    /** somebody in the place of the server, who does not know the password: he cannot make the session's key */
    @Test fun aServerThatDoesNotKnowThePasswordIsRefused() {
        for (d in all) {
            failure { client(server { SmbScript(anyPassword = true) }, d, password = "another").connect() }
            // the same without signing anything
            failure { client(server { SmbScript(anyPassword = true, unsigned = "login") }, d, password = "another").connect() }
            // or by letting everybody in as a guest
            val e = failure { client(server { SmbScript(guest = true) }, d).connect() }
            assertTrue("$e", e is SmbException && e.status == Smb2.STATUS_LOGON_FAILURE)
        }
    }

    @Test fun aWrongOrMissingSignatureIsRefused() {
        for (d in all) for (step in listOf("login", "tree")) {
            val e = failure { client(server { SmbScript(badSignature = step) }, d).connect() }
            assertTrue("$step: $e", "signature" in e.message!!)
        }
        for (d in all) {
            assertTrue("signature" in failure { client(server { SmbScript(unsigned = "tree") }, d).connect() }.message!!)
            for (x in listOf(SmbScript(badSignature = "read"), SmbScript(unsigned = "read"), SmbScript(tamper = true))) {
                val s = server { x }
                assertTrue("signature" in failure { readAll(client(s, d)) }.message!!)
                assertTrue("${s.connections.get()}", s.connections.get() <= 2)
            }
        }
    }

    @Test fun whatIsEncryptedIsCheckedToo() {
        for (d in listOf(Smb2.D300, Smb2.D302, Smb2.D311)) {
            failure { readAll(client(server { SmbScript(encrypt = true, tamper = true) }, d)) }
            val e = failure { readAll(client(server { SmbScript(encrypt = true, clearRead = true) }, d)) }
            assertTrue("$e", "in clear" in e.message!!)
        }
    }

    /** a connection cut while signing in is a cut, never a wrong password */
    @Test fun aConnectionCutWhileSigningIn() {
        for (d in listOf(Smb2.D210, Smb2.D311)) for (step in listOf("negotiate", "challenge", "login", "tree")) {
            val e = failure { client(server { SmbScript(cut = step) }, d).connect() }
            assertFalse("$step: $e", e is SmbException)
        }
    }

    @Test fun aConnectionCutWhileReadingIsMadeAgainOnce() {
        for (d in listOf(Smb2.D210, Smb2.D311)) {
            val s = server { SmbScript(cut = if (it == 1) "read" else null) }
            assertArrayEquals(data, readAll(client(s, d)))
            assertEquals(2, s.connections.get())
            // a server that always cuts: an error, not one connection after another
            val bad = server { SmbScript(cut = "read") }
            failure { readAll(client(bad, d)) }
            assertEquals(2, bad.connections.get())
        }
    }
}
