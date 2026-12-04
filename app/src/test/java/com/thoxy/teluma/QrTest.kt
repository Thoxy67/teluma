package com.thoxy.teluma

import com.thoxy.teluma.util.Qr
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class QrTest {
    private fun hex(s: String) = s.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /** The worked example of ISO/IEC 18004 (1-M, "01234567"): its 16 data codewords give these 10 error correction ones. */
    @Test fun reedSolomonReferenceVector() {
        val data = hex("10 20 0C 56 61 80 EC 11 EC 11 EC 11 EC 11 EC 11")
        val ecc = Qr.rsRemainder(data, Qr.rsDivisor(10))
        assertArrayEquals(hex("A5 24 D4 C1 ED 36 C7 87 2C 55"), ecc)
    }

    @Test fun sizesAndFixedPatterns() {
        for ((text, version) in listOf("a".repeat(14) to 1, "a".repeat(15) to 2, "a".repeat(60) to 4, "a".repeat(213) to 10)) {
            val m = Qr.encode(text)
            assertEquals(text.length.toString(), version * 4 + 17, m.size)
            val n = m.size
            // the three finder patterns: dark ring, light ring, dark 3x3 core
            for ((cx, cy) in listOf(3 to 3, n - 4 to 3, 3 to n - 4)) for (dy in -3..3) for (dx in -3..3) {
                val d = maxOf(Math.abs(dx), Math.abs(dy))
                assertEquals(d != 2, m[cy + dy][cx + dx])
            }
            // timing lines
            for (i in 8 until n - 8) { assertEquals(i % 2 == 0, m[6][i]); assertEquals(i % 2 == 0, m[i][6]) }
            // the dark module
            assertTrue(m[n - 8][8])
        }
    }

    /** The format bits next to the top-left finder decode (BCH) to level M and agree with their copy. */
    @Test fun formatInformationIsLevelM() {
        val m = Qr.encode("http://192.168.1.43:8650/abcdefghijklmnopqrstuv/")
        val n = m.size
        var a = 0
        for (i in 0..5) a = a or ((if (m[i][8]) 1 else 0) shl i)
        a = a or ((if (m[7][8]) 1 else 0) shl 6) or ((if (m[8][8]) 1 else 0) shl 7) or ((if (m[8][7]) 1 else 0) shl 8)
        for (i in 9 until 15) a = a or ((if (m[8][14 - i]) 1 else 0) shl i)
        var b = 0
        for (i in 0 until 8) b = b or ((if (m[8][n - 1 - i]) 1 else 0) shl i)
        for (i in 8 until 15) b = b or ((if (m[n - 15 + i][8]) 1 else 0) shl i)
        assertEquals(a, b)
        val raw = a xor 0x5412
        assertEquals(0, raw ushr 13) // level M = 00
        var rem = raw ushr 10
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        assertEquals(raw and 0x3FF, rem and 0x3FF)
    }

    @Test(expected = IllegalArgumentException::class) fun tooLong() { Qr.encode("x".repeat(300)) }

    /** Decoded by a real reader (zbarimg) when the machine has one: addresses like the TV's, and every version (ASCII: zbar guesses
     * the charset of byte mode without an ECI and reads UTF-8 as Shift JIS). */
    @Test fun decodesWithZbar() {
        val zbar = listOf("/usr/bin/zbarimg", "/usr/sbin/zbarimg", "/usr/local/bin/zbarimg").firstOrNull { File(it).canExecute() }
        assumeTrue("zbarimg not installed", zbar != null)
        val texts = listOf("http://192.168.1.43:8650/Q2hhbmdlTWVQbGVhc2UhIQ/", "http://10.0.2.15:8651/-_AZaz09-_AZaz09-_AZaz/",
            "a", "Teluma ~!@#$%^&*()[]{};:,.<>?", "x".repeat(26), "y".repeat(42), "z".repeat(62), "w".repeat(84), "v".repeat(106),
            "u".repeat(122), "t".repeat(152), "s".repeat(180), "r".repeat(213))
        val dir = File(System.getProperty("java.io.tmpdir"), "qrtest-${System.nanoTime()}").apply { mkdirs() }
        try {
            for (t in texts) {
                val m = Qr.encode(t)
                val px = 4; val q = 4; val w = (m.size + 2 * q) * px
                val pgm = File(dir, "q.pgm")
                pgm.outputStream().use { o ->
                    o.write("P5\n$w $w\n255\n".toByteArray())
                    val row = ByteArray(w)
                    for (y in 0 until w) {
                        for (x in 0 until w) { val my = y / px - q; val mx = x / px - q
                            row[x] = if (my in m.indices && mx in m.indices && m[my][mx]) 0 else 255.toByte() }
                        o.write(row)
                    }
                }
                val p = ProcessBuilder(zbar, "--raw", "-q", pgm.path).redirectErrorStream(true).start()
                val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trimEnd('\n')
                p.waitFor(20, TimeUnit.SECONDS)
                assertEquals(t, out)
            }
        } finally { dir.deleteRecursively() }
    }
}
