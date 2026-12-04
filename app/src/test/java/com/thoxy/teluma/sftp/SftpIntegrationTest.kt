package com.thoxy.teluma.sftp

import com.thoxy.teluma.util.sftp.HostKeyException
import com.thoxy.teluma.util.sftp.SftpAuthException
import com.thoxy.teluma.util.sftp.SftpConfig
import com.thoxy.teluma.util.sftp.SftpFs
import com.thoxy.teluma.util.sftp.SshAlgos
import com.thoxy.teluma.util.sftp.SshKeys
import com.thoxy.teluma.util.sftp.SshProtocolException
import com.thoxy.teluma.util.sftp.unhex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.atomic.AtomicReference

/**
 * Against a real OpenSSH server, skipped unless SFTP_TEST_HOST is set. Also SFTP_TEST_PORT, SFTP_TEST_USER,
 * SFTP_TEST_PASS, SFTP_TEST_KEY (an Ed25519 seed in hex whose public key is in the user's authorized_keys),
 * SFTP_TEST_DIR (a writable folder, relative to the login's home folder), SFTP_TEST_MB (big file size, default 100).
 */
class SftpIntegrationTest {
    private val host = System.getenv("SFTP_TEST_HOST")
    private val port = System.getenv("SFTP_TEST_PORT")?.toInt() ?: 22
    private val user = System.getenv("SFTP_TEST_USER") ?: ""
    private val pass = System.getenv("SFTP_TEST_PASS") ?: ""
    private val key = System.getenv("SFTP_TEST_KEY")?.unhex()
    private val dir = System.getenv("SFTP_TEST_DIR") ?: ""
    private val bigMb = System.getenv("SFTP_TEST_MB")?.toInt() ?: 100

    @Before fun need() { assumeTrue("SFTP_TEST_HOST not set", host != null) }

    private fun base(algos: SshAlgos = SshAlgos()) = SftpConfig(host!!, port, user, pass, null, dir, null, algos)

    /** trust on first use, as the UI does: the first attempt reports the key, the second pins it */
    private fun trusted(cfg: SftpConfig): SftpFs {
        try {
            SftpFs(cfg).use { it.connect() }
            fail("connected without a known host key")
        } catch (e: HostKeyException) {
            assertFalse(e.changed)
            assertTrue(e.fingerprint, e.fingerprint.startsWith("SHA256:") && !e.fingerprint.endsWith("="))
            val fs = SftpFs(cfg.copy(hostKey = e.fingerprint))
            fs.connect()
            return fs
        }
        throw AssertionError()
    }

    private fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun writeRead(fs: SftpFs, name: String, data: ByteArray) {
        fs.openWrite(name).use { it.write(data) }
        assertEquals(data.size.toLong(), fs.stat(name)!!.size)
        assertArrayEquals(fs.openRead(name).use { it.readBytes() }, data)
        fs.delete(name)
    }

    @Test fun passwordAuthAndList() {
        trusted(base()).use { fs ->
            println("negotiated: ${fs.algorithms()}")
            fs.list("")
            val root = fs.stat("")
            assertNotNull(root); assertTrue(root!!.dir)
        }
    }

    @Test fun keyAuth() {
        assumeTrue("SFTP_TEST_KEY not set", key != null)
        trusted(base().copy(password = "", privateKey = key)).use { it.list("") }
        // a key the server does not know, and no password
        try {
            trusted(base().copy(password = "", privateKey = SshKeys.generate())).use { it.list("") }
            fail("unknown key accepted")
        } catch (e: SftpAuthException) {}
        // an unknown key first, then the password
        trusted(base().copy(privateKey = SshKeys.generate())).use { it.list("") }
    }

    @Test fun wrongPassword() {
        try { trusted(base().copy(password = "wrong-$pass")).use { it.list("") }; fail() } catch (e: SftpAuthException) {
            println("wrong password: ${e.message}")
        }
    }

    @Test fun hostKeyChanged() {
        val good = trusted(base()).use { it.algorithms(); null } // proves the server is reachable
        assertNull(good)
        try {
            SftpFs(base().copy(hostKey = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")).use { it.list("") }
            fail("wrong host key accepted")
        } catch (e: HostKeyException) {
            assertTrue(e.changed)
            assertTrue(e.keyType.isNotEmpty())
        }
    }

    /** every algorithm alone once: forced through the offered lists */
    @Test fun eachAlgorithm() {
        val d = SshAlgos()
        val combos = ArrayList<SshAlgos>()
        for (k in d.kex) combos += d.copy(kex = listOf(k))
        for (h in d.hostKeys) combos += d.copy(hostKeys = listOf(h))
        for (c in d.ciphers) {
            if (c.endsWith("gcm@openssh.com")) combos += d.copy(ciphers = listOf(c))
            else for (m in d.macs) combos += d.copy(ciphers = listOf(c), macs = listOf(m))
        }
        val data = bytes(300_000, 1)
        val unsupported = ArrayList<String>()
        for (a in combos) {
            val forced = listOf(a.kex, a.hostKeys, a.ciphers, a.macs).filter { it.size == 1 }.flatten()
            try {
                trusted(base(a)).use { fs ->
                    val neg = fs.algorithms()
                    for (f in forced) assertTrue("$f in $neg", f in neg)
                    writeRead(fs, "algo-test.bin", data)
                    println("ok: $neg")
                }
            } catch (e: SshProtocolException) {
                if (e.message?.startsWith("no common") != true) throw e
                unsupported += "$forced (${e.message})"
            }
        }
        unsupported.forEach { println("not offered by the server: $it") }
        assertTrue("too many unsupported: $unsupported", unsupported.size <= 2)
    }

    @Test fun bigFile() {
        trusted(base()).use { fs ->
            val n = bigMb * 1024 * 1024
            val data = bytes(n, 42)
            val sha = MessageDigest.getInstance("SHA-256").digest(data)
            var t = System.nanoTime()
            fs.openWrite("big.bin").use { out -> var o = 0; while (o < n) { val k = minOf(65536, n - o); out.write(data, o, k); o += k } }
            val wSec = (System.nanoTime() - t) / 1e9
            assertEquals(n.toLong(), fs.stat("big.bin")!!.size)
            t = System.nanoTime()
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            fs.openRead("big.bin").use { inp ->
                val buf = ByteArray(65536)
                while (true) { val k = inp.read(buf); if (k < 0) break; md.update(buf, 0, k); total += k }
            }
            val rSec = (System.nanoTime() - t) / 1e9
            assertEquals(n.toLong(), total)
            assertArrayEquals(sha, md.digest())
            println("big file ${bigMb} MB (${fs.algorithms()}): write %.2f s = %.1f MB/s, read %.2f s = %.1f MB/s".format(wSec, bigMb / wSec, rSec, bigMb / rSec))
            // random access, as playback seeks
            val rnd = Random(7)
            val buf = ByteArray(20_000)
            t = System.nanoTime()
            repeat(200) {
                val off = (rnd.nextDouble() * (n - 10)).toLong()
                val k = fs.read("big.bin", off, buf, 0, buf.size)
                assertTrue(k > 0)
                for (i in 0 until k) if (buf[i] != data[(off + i).toInt()]) fail("byte ${off + i} differs")
            }
            // sequential small reads, served from the read-ahead block
            var off = 0L
            while (off < 4 * 1024 * 1024) { val k = fs.read("big.bin", off, buf, 0, 8192); for (i in 0 until k) if (buf[i] != data[(off + i).toInt()]) fail(); off += k }
            assertEquals(-1, fs.read("big.bin", n.toLong(), buf, 0, 10))
            println("random/sequential reads: %.2f s".format((System.nanoTime() - t) / 1e9))
            // openRead from an offset
            fs.openRead("big.bin", n - 1000L).use { assertArrayEquals(data.copyOfRange(n - 1000, n), it.readBytes()) }
            println("key exchanges so far: ${fs.kexCount()}, strict KEX: ${fs.strictKex()}")
            fs.delete("big.bin")
        }
    }

    @Test fun fileOperations() {
        trusted(base()).use { fs ->
            try { fs.delete("t-ops/a/b/f2.txt") } catch (_: Exception) {}
            fs.mkdirs("t-ops/a/b")
            fs.mkdirs("t-ops/a/b") // exists: nothing
            assertTrue(fs.stat("t-ops/a/b")!!.dir)
            fs.openWrite("t-ops/a/b/f.txt").use { it.write("hello".toByteArray()) }
            fs.openWrite("t-ops/a/b/f.txt", append = true).use { it.write(" world".toByteArray()) }
            assertEquals("hello world", String(fs.openRead("t-ops/a/b/f.txt").use { it.readBytes() }))
            val l = fs.list("t-ops/a/b")
            assertEquals(listOf("f.txt"), l.map { it.name })
            assertEquals(11L, l[0].size)
            assertTrue(l[0].mtime > 1_600_000_000_000L)
            assertEquals(listOf("b" to true), fs.list("t-ops/a").map { it.name to it.dir })
            fs.openWrite("t-ops/a/b/g.txt").use { it.write("other".toByteArray()) }
            fs.rename("t-ops/a/b/f.txt", "t-ops/a/b/g.txt") // replaces g.txt (posix-rename on OpenSSH)
            assertNull(fs.stat("t-ops/a/b/f.txt"))
            assertEquals("hello world", String(fs.openRead("t-ops/a/b/g.txt").use { it.readBytes() }))
            fs.rename("t-ops/a/b/g.txt", "t-ops/a/f2.txt")
            try { fs.openRead("t-ops/nope.txt"); fail() } catch (e: FileNotFoundException) {}
            try { fs.delete("t-ops/nope.txt"); fail() } catch (e: FileNotFoundException) {}
            fs.delete("t-ops/a/f2.txt")
            fs.delete("t-ops/a/b")
            fs.delete("t-ops/a")
            fs.delete("t-ops")
            assertNull(fs.stat("t-ops"))
        }
    }

    /** the recorder writes while the player reads, on one connection; then the connection dies under them */
    @Test fun concurrentAndReconnect() {
        trusted(base()).use { fs ->
            val data = bytes(8 * 1024 * 1024, 3)
            fs.openWrite("conc-src.bin").use { it.write(data) }
            val err = AtomicReference<Throwable?>()
            val writer = Thread {
                try { fs.openWrite("conc-dst.bin").use { out -> var o = 0; while (o < data.size) { out.write(data, o, 10_000.coerceAtMost(data.size - o)); o += 10_000 } } } catch (t: Throwable) { err.set(t) }
            }
            val reader = Thread {
                try {
                    val rnd = Random(1); val buf = ByteArray(40_000)
                    repeat(300) {
                        val off = rnd.nextInt(data.size - 1)
                        val k = fs.read("conc-src.bin", off.toLong(), buf, 0, buf.size)
                        for (i in 0 until k) if (buf[i] != data[off + i]) throw AssertionError("mismatch at ${off + i}")
                    }
                } catch (t: Throwable) { err.set(t) }
            }
            val lister = Thread { try { repeat(50) { fs.list("") } } catch (t: Throwable) { err.set(t) } }
            listOf(writer, reader, lister).forEach { it.start() }
            listOf(writer, reader, lister).forEach { it.join() }
            err.get()?.let { throw it }
            assertArrayEquals(data, fs.openRead("conc-dst.bin").use { it.readBytes() })
            // a dead connection: the next call reconnects
            fs.killConnection()
            assertNotNull(fs.stat("conc-src.bin"))
            val buf = ByteArray(100)
            fs.killConnection()
            assertEquals(100, fs.read("conc-src.bin", 1000, buf, 0, 100))
            assertArrayEquals(data.copyOfRange(1000, 1100), buf)
            fs.delete("conc-src.bin"); fs.delete("conc-dst.bin")
        }
    }

    /** re-keys started by this side every 2 MB during a transfer */
    @Test fun clientRekey() {
        trusted(base().copy(rekeyBytes = 2L * 1024 * 1024)).use { fs ->
            val data = bytes(24 * 1024 * 1024, 9)
            fs.openWrite("rekey.bin").use { it.write(data) }
            assertArrayEquals(data, fs.openRead("rekey.bin").use { it.readBytes() })
            val k = fs.kexCount()
            println("key exchanges: $k")
            assertTrue("only $k key exchanges", k >= 10)
            fs.delete("rekey.bin")
        }
    }
}
