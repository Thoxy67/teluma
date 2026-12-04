package com.thoxy.teluma

import com.sun.net.httpserver.HttpServer
import com.thoxy.teluma.util.Http
import com.thoxy.teluma.util.Unpack
import com.thoxy.teluma.util.ZstdInputStream
import com.thoxy.teluma.util.brotli.BrotliInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

/** HTTP Content-Encoding (gzip, deflate, br, zstd, stacked) and the Brotli and Zstandard decoders. Fixtures: resources/enc/make.py. */
class EncodingTest {
    private fun res(name: String): ByteArray = javaClass.getResourceAsStream("/$name")!!.use { it.readBytes() }
    private val xml by lazy { res("epg/sample.xml") }
    private val large by lazy { big() }

    private fun decode(b: ByteArray, enc: String?): ByteArray = Http.decode(ByteArrayInputStream(b), enc).use { it.readBytes() }
    private fun unzstd(b: ByteArray): ByteArray = ZstdInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
    private fun gzip(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun deflate(b: ByteArray, raw: Boolean) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o, Deflater(6, raw)).use { it.write(b) } }.toByteArray()

    private fun assertFails(what: String, block: () -> Unit) {
        try { block(); fail("$what: no error") } catch (e: IOException) { /* expected */ }
    }

    @Test fun identityAndNone() {
        assertArrayEquals(xml, decode(xml, null))
        assertArrayEquals(xml, decode(xml, ""))
        assertArrayEquals(xml, decode(xml, "identity"))
    }

    @Test fun gzipAndXGzip() {
        assertArrayEquals(xml, decode(gzip(xml), "gzip"))
        assertArrayEquals(xml, decode(gzip(xml), "x-gzip"))
        assertArrayEquals(xml, decode(gzip(xml), "GZIP"))
    }

    @Test fun deflateZlibAndRaw() {
        assertArrayEquals(xml, decode(deflate(xml, raw = false), "deflate"))
        assertArrayEquals(xml, decode(deflate(xml, raw = true), "deflate"))
        assertArrayEquals(large, decode(deflate(large, raw = true), "deflate"))
    }

    @Test fun brotli() {
        assertArrayEquals(xml, decode(res("enc/sample.br"), "br"))
        assertArrayEquals(large, decode(res("enc/large.br"), "br"))
    }

    @Test fun zstd() {
        for (f in listOf("sample.zst", "sample-19.zst", "sample-nocheck.zst", "sample-long.zst", "multi.zst"))
            assertArrayEquals(f, xml, decode(res("enc/$f"), "zstd"))
        assertArrayEquals(large, decode(res("enc/large.zst"), "zstd"))
        assertArrayEquals(large, decode(res("enc/large-nosize.zst"), "zstd"))
    }

    @Test fun zstdRawAndRleBlocks() {
        val r = lcg(5)
        assertArrayEquals(ByteArray(140_000) { (r() and 0xFF).toByte() }, unzstd(res("enc/noise.zst")))
        assertArrayEquals(ByteArray(400_000) { 'A'.code.toByte() } + ByteArray(200_000) { 'B'.code.toByte() }, unzstd(res("enc/runs.zst")))
    }

    /** Small reads must give the same bytes as large ones. */
    @Test fun zstdAndBrotliReadInSmallPieces() {
        for (step in intArrayOf(1, 7, 4093)) {
            assertArrayEquals(xml, readBy(ZstdInputStream(ByteArrayInputStream(res("enc/multi.zst"))), step))
            assertArrayEquals(xml, readBy(BrotliInputStream(ByteArrayInputStream(res("enc/sample.br"))), step))
        }
    }

    @Test fun stackedEncodingsAreUndoneInReverseOrder() {
        // "br, gzip": Brotli first, then gzip over it
        assertArrayEquals(xml, decode(gzip(res("enc/sample.br")), "br, gzip"))
        assertArrayEquals(xml, decode(res("enc/sample.zst").let { gzip(it) }.let { deflate(it, raw = false) }, "zstd,gzip ,deflate"))
        assertArrayEquals(xml, decode(gzip(xml), "identity, gzip"))
    }

    /** A .xml.gz guide served with Content-Encoding: gzip is unwrapped twice: the transfer, then the file. */
    @Test fun contentEncodingIsKeptApartFromTheFileFormat() {
        val file = gzip(xml)
        assertArrayEquals(xml, Unpack.open { Http.decode(ByteArrayInputStream(gzip(file)), "gzip") }.use { it.readBytes() })
        assertArrayEquals(xml, Unpack.open { Http.decode(ByteArrayInputStream(res("enc/sample.br")), "br") }.use { it.readBytes() })
        // and a .zst file is recognised by its first bytes, like .gz and .xz
        assertArrayEquals(xml, Unpack.open { ByteArrayInputStream(res("enc/sample.zst")) }.use { it.readBytes() })
    }

    @Test fun compressIsAnError() = assertFails("compress") { decode(xml, "compress") }

    @Test fun unknownEncodingIsReadAsIs() {
        // misconfigured servers name the charset or anything else: the body is plain, the download must not fail
        for (e in listOf("none", "UTF-8", "binary", "text", "8bit", "chunked")) assertArrayEquals(e, xml, decode(xml, e))
        assertArrayEquals(xml, decode(gzip(xml), "gzip, none"))
        // a gzip body behind a bogus name is still found by its first bytes when the file is unpacked
        assertArrayEquals(xml, Unpack.open { Http.decode(ByteArrayInputStream(gzip(xml)), "binary") }.use { it.readBytes() })
    }

    @Test fun zstdRefusesWhatItCannotDo() {
        try { unzstd(res("enc/sample-toolong.zst")); fail("128 MiB window accepted") } catch (e: IOException) { assertTrue(e.message!!, e.message!!.contains("window")) }
        // a frame that needs dictionary 5: magic, header with a one-byte dictionary id, window 1 KiB
        val dict = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x01, 0x00, 0x05)
        try { unzstd(dict); fail("dictionary accepted") } catch (e: IOException) { assertTrue(e.message!!, e.message!!.contains("dictionary")) }
    }

    @Test fun damagedInputsThrow() {
        for (f in listOf("sample.zst", "large.zst", "sample-nocheck.zst", "multi.zst")) {
            val good = res("enc/$f")
            for (at in intArrayOf(good.size / 3, good.size / 2, good.size - 6)) {
                val bad = good.copyOf().also { it[at] = (it[at].toInt() xor 0x5A).toByte() }
                // without a checksum a flipped byte may still decode: it must then at least differ or fail
                try { val out = unzstd(bad); if (f != "sample-nocheck.zst") fail("$f damaged at $at: decoded") else assertTrue(!out.contentEquals(xml)) }
                catch (_: IOException) {}
            }
            assertFails("$f truncated") { unzstd(good.copyOf(good.size - 3)) }
            assertFails("$f cut in half") { unzstd(good.copyOf(good.size / 2)) }
        }
        val br = res("enc/sample.br")
        assertFails("br damaged") { decode(br.copyOf().also { it[br.size / 2] = (it[br.size / 2].toInt() xor 0x5A).toByte() }, "br") }
        assertFails("br truncated") { decode(br.copyOf(br.size / 2), "br") }
        assertFails("gzip truncated") { decode(gzip(xml).let { it.copyOf(it.size / 2) }, "gzip") }
        assertFails("not zstd") { decode(xml, "zstd") }
    }

    /** The same bodies over real HTTP: what a server sends with each Content-Encoding, read through Http.decode. */
    @Test fun overHttp() {
        val bodies = mapOf("identity" to xml, "gzip" to gzip(xml), "deflate" to deflate(xml, raw = false), "br" to res("enc/sample.br"),
            "zstd" to res("enc/sample.zst"), "br, gzip" to gzip(res("enc/sample.br")))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val enc = ex.requestURI.query.removePrefix("enc=").replace("+", " ")
            val b = bodies.getValue(enc)
            ex.responseHeaders.add("Content-Encoding", enc)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.start()
        try {
            for (enc in bodies.keys) {
                val c = URL("http://127.0.0.1:${server.address.port}/?enc=${enc.replace(" ", "+")}").openConnection() as HttpURLConnection
                c.setRequestProperty("Accept-Encoding", Http.ACCEPT_ENCODING)
                assertArrayEquals(enc, xml, Http.decode(c.inputStream, c.getHeaderField("Content-Encoding")).use { it.readBytes() })
                c.disconnect()
            }
        } finally { server.stop(0) }
    }

    /**
     * Bodies saved from real servers, when a directory of them is given: TELUMA_ENC_DIR=/dir ./gradlew :app:testDebugUnitTest --tests '*EncodingTest*'
     * Each NAME.ENCODING (br, zstd, gzip, deflate) is decoded; static ones (NAME.static.ENCODING) must equal NAME.static.identity.
     */
    @Test fun realBodies() {
        val dir = System.getenv("TELUMA_ENC_DIR")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        for (f in dir!!.listFiles()!!.sortedBy { it.name }) {
            val enc = f.name.substringAfterLast('.')
            if (enc == "identity") continue
            val out = Http.decode(f.inputStream(), enc).use { it.readBytes() }
            val plain = File(dir, f.name.substringBeforeLast('.') + ".identity")
            println("${f.name}: ${f.length()} -> ${out.size} bytes")
            assertTrue(f.name, out.isNotEmpty())
            if (f.name.contains(".static.")) assertArrayEquals(f.name, plain.readBytes(), out)
        }
    }

    private fun readBy(s: InputStream, step: Int): ByteArray {
        val out = ByteArrayOutputStream()
        s.use { x ->
            if (step == 1) { while (true) { val b = x.read(); if (b < 0) break; out.write(b) } }
            else { val buf = ByteArray(step); while (true) { val n = x.read(buf); if (n < 0) break; out.write(buf, 0, n) } }
        }
        return out.toByteArray()
    }

    private fun lcg(seed: Long): () -> Int {
        var x = seed
        return { x = (x * 1103515245 + 12345) and 0x7FFFFFFF; (x shr 16).toInt() }
    }

    /** The same text as big() in make.py. */
    private fun big(size: Int = 12 shl 20): ByteArray {
        val r = lcg(11)
        val words = "le la journal de vingt heures film serie meteo sport ete magazine enquete ecran nuit coeur documentaire ou ca".split(" ")
        val blocks = ArrayList<ByteArray>()
        for (k in 0 until 64) {
            val sb = StringBuilder()
            for (i in 0 until 40) {
                val n = 2 + r() % 5
                val t = (0 until n).joinToString(" ") { words[r() % words.size] }
                val ch = r() % 300
                sb.append("<programme start=\"2026%04d%04d\" channel=\"c%d\"><title>%s</title><n>%d</n></programme>\n".format(k, i, ch, t, r()))
            }
            blocks += sb.toString().toByteArray()
        }
        val out = ByteArrayOutputStream(size + 8192)
        while (out.size() < size) { out.write(blocks[r() % blocks.size]); out.write("${r()}\n".toByteArray()) }
        return out.toByteArray().copyOf(size)
    }
}
