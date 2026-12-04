package com.thoxy.teluma

import com.thoxy.teluma.util.Unpack
import com.thoxy.teluma.util.XzInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32

/** Guides come plain, as .gz, .xz or .zip: every one of them must give back the same XML. Fixtures: resources/epg/make.py. */
class UnpackTest {
    private fun res(name: String): ByteArray = javaClass.getResourceAsStream("/epg/$name")!!.use { it.readBytes() }
    private val xml by lazy { res("sample.xml") }
    private fun unpack(b: ByteArray): ByteArray = Unpack.open { ByteArrayInputStream(b) }.use { it.readBytes() }
    private fun unxz(b: ByteArray): ByteArray = XzInputStream(ByteArrayInputStream(b)).use { it.readBytes() }

    @Test fun plainXml() = assertArrayEquals(xml, unpack(xml))
    @Test fun gzip() = assertArrayEquals(xml, unpack(res("sample.xml.gz")))
    @Test fun xz() = assertArrayEquals(xml, unpack(res("sample.xz")))

    @Test fun zipTakesTheFirstXmlEntry() = assertArrayEquals(xml, unpack(res("sample.zip")))

    @Test fun zipWithoutXmlTakesTheFirstEntry() {
        var opened = 0
        val b = res("sample-noxml.zip")
        assertArrayEquals(xml, Unpack.open { opened++; ByteArrayInputStream(b) }.use { it.readBytes() })
        assertEquals(2, opened)
    }

    @Test fun zipHoldingGzip() = assertArrayEquals(xml, unpack(res("sample-gz.zip")))

    @Test fun shortAndEmptyInputsStayPlain() {
        assertArrayEquals(ByteArray(0), unpack(ByteArray(0)))
        assertArrayEquals(byteArrayOf(0x1f), unpack(byteArrayOf(0x1f)))
        assertArrayEquals("<tv/>".toByteArray(), unpack("<tv/>".toByteArray()))
    }

    @Test fun xzVariants() {
        for (f in listOf("sample.xz", "sample-9e.xz", "sample-crc32.xz", "sample-sha256.xz", "sample-none.xz", "sample-blocks.xz",
            "sample-blocks-mt.xz", "sample-dict4k.xz", "sample-lc0.xz", "sample-delta.xz", "sample-concat.xz"))
            assertArrayEquals(f, xml, unxz(res(f)))
    }

    /** Small reads cut matches in two and leave them pending; the result must not depend on how it is read. */
    @Test fun xzReadInSmallPieces() {
        for (f in listOf("sample-dict4k.xz", "sample-blocks.xz", "noise.xz")) {
            val whole = unxz(res(f))
            for (step in intArrayOf(1, 7, 4093)) {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(step)
                XzInputStream(ByteArrayInputStream(res(f))).use { x ->
                    if (step == 1) { while (true) { val b = x.read(); if (b < 0) break; out.write(b) } }
                    else while (true) { val n = x.read(buf, 0, step); if (n < 0) break; out.write(buf, 0, n) }
                    assertEquals(-1, x.read())
                }
                assertArrayEquals("$f by $step", whole, out.toByteArray())
            }
        }
    }

    /** Data that does not compress is stored in uncompressed LZMA2 chunks. */
    @Test fun xzStoredChunks() {
        var x = 42
        fun next(): Int { x = (x * 1103515245 + 12345) and 0x7FFFFFFF; return x shr 16 }
        val noise = ByteArray(20000) { next().toByte() }
        assertArrayEquals(noise + xml.copyOf(3000) + noise.copyOf(5000), unxz(res("noise.xz")))
    }

    @Test fun xzExecutableFilterIsRefusedClearly() {
        try { unxz(res("sample-x86.xz")); fail() } catch (e: IOException) { assertTrue(e.message, e.message!!.contains("x86")) }
    }

    @Test fun xzDamageIsDetected() {
        for (f in listOf("sample.xz", "sample-crc32.xz", "sample-sha256.xz", "sample-blocks-mt.xz", "noise.xz")) {
            val good = res(f)
            // every area of the file: headers, data, index, footer
            for (at in (0 until good.size step 97) + listOf(good.size - 1, good.size - 5, good.size - 13, good.size - 20)) {
                val bad = good.clone().also { it[at] = (it[at] + 1).toByte() }
                try { unxz(bad); fail("$f: change at $at went unnoticed") } catch (_: IOException) {}
            }
            for (cut in listOf(0, 5, 12, 100, good.size / 2, good.size - 12, good.size - 1))
                try { unxz(good.copyOf(cut)); fail("$f: cut at $cut went unnoticed") } catch (_: IOException) {}
        }
    }

    /** Without a check in the file, damaged data may decode to anything but must not crash or hang. */
    @Test fun xzDamageWithoutCheckNeverCrashes() {
        val good = res("sample-none.xz")
        for (at in 0 until good.size step 31) {
            val bad = good.clone().also { it[at] = (it[at].toInt() xor 0x55).toByte() }
            try { unxz(bad) } catch (_: IOException) {}
        }
    }

    @Test fun xzTrailingGarbageIsRefused() {
        try { unxz(res("sample.xz") + byteArrayOf(1, 2, 3, 4)); fail() } catch (_: IOException) {}
    }

    /**
     * Real guides, when a directory of them is given: TELUMA_EPG_DIR=/dir ./gradlew :app:testDebugUnitTest --tests '*UnpackTest*'
     * Files with the same name before the first dot are the same guide in different formats and must give the same bytes.
     */
    @Test fun realGuides() {
        val dir = System.getenv("TELUMA_EPG_DIR")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        val rt = Runtime.getRuntime()
        val seen = HashMap<String, String>()
        for (f in dir!!.listFiles()!!.sortedBy { it.name }) {
            if (!f.isFile) continue
            System.gc()
            val before = rt.totalMemory() - rt.freeMemory()
            var peak = before
            val crc = CRC32()
            var bytes = 0L; var channels = 0; var programmes = 0
            val t0 = System.nanoTime()
            Unpack.open { f.inputStream() }.use { s ->
                val c = count(s, crc) { peak = maxOf(peak, rt.totalMemory() - rt.freeMemory()) }
                bytes = c[0]; channels = c[1].toInt(); programmes = c[2].toInt()
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            val sum = "$bytes bytes, $channels channels, $programmes programmes, crc32 %08x".format(crc.value)
            println("EPG ${f.name}: $sum, $ms ms, +${(peak - before) shr 20} MiB heap at most")
            val key = f.name.substringBefore('.')
            assertEquals(f.name, seen.getOrPut(key) { sum }, sum)
            assertTrue(f.name, channels > 0 && programmes > 0)
        }
    }

    /** bytes, "<channel " and "<programme " openings of a stream */
    private fun count(s: InputStream, crc: CRC32, tick: () -> Unit): LongArray {
        val buf = ByteArray(1 shl 16)
        val ch = "<channel ".toByteArray(); val pr = "<programme ".toByteArray()
        var bytes = 0L; var nc = 0L; var np = 0L
        var ic = 0; var ip = 0
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            crc.update(buf, 0, n)
            bytes += n
            for (i in 0 until n) {
                val b = buf[i]
                ic = if (b == ch[ic]) ic + 1 else if (b == ch[0]) 1 else 0
                if (ic == ch.size) { nc++; ic = 0 }
                ip = if (b == pr[ip]) ip + 1 else if (b == pr[0]) 1 else 0
                if (ip == pr.size) { np++; ip = 0 }
            }
            tick()
        }
        return longArrayOf(bytes, nc, np)
    }
}
