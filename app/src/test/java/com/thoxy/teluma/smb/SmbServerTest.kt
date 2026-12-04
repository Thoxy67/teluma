package com.thoxy.teluma.smb

import com.thoxy.teluma.util.smb.Smb2
import com.thoxy.teluma.util.smb.SmbClient
import com.thoxy.teluma.util.smb.SmbConfig
import com.thoxy.teluma.util.smb.SmbException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Against a real Samba server, only when SMB_TEST_HOST is set (see tools/smb_test_server.sh): SMB_TEST_PORT,
 * SMB_TEST_SHARE / SMB_TEST_USER / SMB_TEST_PASS (a user share), SMB_TEST_GUEST (a guest share), and optionally
 * SMB_TEST_SIGNED_PORT / SMB_TEST_ENC_PORT: servers forcing signing / encryption. SMB_TEST_BIG=1 adds the 100 MB file.
 */
class SmbServerTest {
    private val host = System.getenv("SMB_TEST_HOST")
    private fun env(k: String) = System.getenv(k)
    private fun cfg(port: Int = env("SMB_TEST_PORT")!!.toInt(), share: String = env("SMB_TEST_SHARE")!!, user: String = env("SMB_TEST_USER")!!,
                    pass: String = env("SMB_TEST_PASS")!!) = SmbConfig(host!!, share, user, pass, port = port)

    private fun roundTrip(c: SmbClient, size: Int, name: String) {
        val data = ByteArray(size) { (it * 31 + it / 7).toByte() }
        c.openWrite(name).use { it.write(data) }
        assertEquals(size.toLong(), c.stat(name)!!.size)
        assertArrayEquals(data, c.openRead(name).use { it.readBytes() })
        val part = ByteArray(1000)
        val n = c.read(name, 5000, part, 0, 1000)
        assertEquals(1000, n)
        assertArrayEquals(data.copyOfRange(5000, 6000), part)
        c.delete(name)
        assertNull(c.stat(name))
    }

    @Test fun everyDialect() {
        assumeTrue(host != null)
        for (d in Smb2.DIALECTS) {
            SmbClient(cfg(), intArrayOf(d)).use { c ->
                c.connect()
                assertEquals(d, c.dialect)
                assertTrue(c.signing)
                assertFalse(c.guest)
                c.mkdirs("t$d/sub")
                roundTrip(c, 300_000, "t$d/sub/f.bin")
                assertEquals(listOf("sub"), c.list("t$d").map { it.name })
                c.rename("t$d/sub", "t$d/sub2")
                assertTrue(c.stat("t$d/sub2")!!.dir)
                c.delete("t$d/sub2"); c.delete("t$d")
                println("dialect %04x: ok (cipher %d)".format(d, c.cipher))
            }
        }
    }

    @Test fun wrongPassword() {
        assumeTrue(host != null)
        val e = runCatching { SmbClient(cfg(pass = "wrong")).use { it.connect() } }.exceptionOrNull()
        assertTrue(e is SmbException && e.status == Smb2.STATUS_LOGON_FAILURE)
    }

    @Test fun guestShare() {
        assumeTrue(host != null && env("SMB_TEST_GUEST") != null)
        for (d in Smb2.DIALECTS) SmbClient(cfg(share = env("SMB_TEST_GUEST")!!, user = "", pass = ""), intArrayOf(d)).use { c ->
            try { c.connect() } catch (e: Exception) { throw AssertionError("dialect %04x".format(d), e) }
            assertTrue(c.guest)
            roundTrip(c, 70_000, "guest.bin")
        }
    }

    @Test fun forcedSigning() {
        assumeTrue(host != null && env("SMB_TEST_SIGNED_PORT") != null)
        for (d in Smb2.DIALECTS) SmbClient(cfg(port = env("SMB_TEST_SIGNED_PORT")!!.toInt()), intArrayOf(d)).use { c ->
            c.connect(); assertTrue(c.signing)
            roundTrip(c, 200_000, "signed$d.bin")
        }
    }

    @Test fun forcedEncryption() {
        assumeTrue(host != null && env("SMB_TEST_ENC_PORT") != null)
        for (d in intArrayOf(Smb2.D300, Smb2.D302, Smb2.D311)) SmbClient(cfg(port = env("SMB_TEST_ENC_PORT")!!.toInt()), intArrayOf(d)).use { c ->
            c.connect(); assertTrue(c.encrypting)
            roundTrip(c, 2_500_000, "enc$d.bin")
            println("encrypted %04x: cipher %d".format(d, c.cipher))
        }
    }

    @Test fun bigFile() {
        assumeTrue(host != null && env("SMB_TEST_BIG") != null)
        val port = (env("SMB_TEST_ENC_PORT") ?: env("SMB_TEST_PORT")!!).toInt()
        for (p in listOfNotNull(env("SMB_TEST_PORT")!!.toInt(), env("SMB_TEST_ENC_PORT")?.toInt()).distinct()) SmbClient(cfg(port = p)).use { c ->
            val size = 100 shl 20
            val chunk = ByteArray(1 shl 20)
            val md = MessageDigest.getInstance("SHA-256")
            var t = System.nanoTime()
            c.openWrite("big.bin").use { o -> for (i in 0 until 100) { chunk.fill(i.toByte()); chunk[i] = 7; md.update(chunk); o.write(chunk) } }
            val wMs = (System.nanoTime() - t) / 1_000_000
            val want = md.digest()
            assertEquals(size.toLong(), c.stat("big.bin")!!.size)
            t = System.nanoTime()
            val md2 = MessageDigest.getInstance("SHA-256")
            c.openRead("big.bin").use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; md2.update(b, 0, n) } }
            val rMs = (System.nanoTime() - t) / 1_000_000
            assertArrayEquals(want, md2.digest())
            println("100 MB on port $p (dialect %04x, encrypted ${c.encrypting}): write $wMs ms, read $rMs ms".format(c.dialect))
            c.delete("big.bin")
        }
        assertNotNull(port)
    }
}
