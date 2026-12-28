package com.thoxy.teluma

import com.thoxy.teluma.player.Charsets8
import com.thoxy.teluma.player.Hamming
import com.thoxy.teluma.player.TeletextLine
import com.thoxy.teluma.player.TeletextPage
import com.thoxy.teluma.player.TeletextStream
import com.thoxy.teluma.player.teletextTimeUs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TeletextTest {
    // ---- a small teletext encoder

    private fun odd(c: Int) = if (Integer.bitCount(c) and 1 == 0) c or 0x80 else c
    private fun address(mag: Int, packet: Int) = intArrayOf(Hamming.code84(mag and 7 or (packet and 1 shl 3)), Hamming.code84(packet shr 1))

    private fun header(page: Int, erase: Boolean = true, serial: Boolean = false, national: Int = 0, hidden: Boolean = false): IntArray {
        val a = address(page shr 8, 0)
        val h = intArrayOf(page and 15, page shr 4 and 15, 0, if (erase) 8 else 0, 0, 8, if (hidden) 8 else 0, (if (serial) 1 else 0) or (national shl 1)).map { Hamming.code84(it) }
        return a + h + IntArray(32) { odd(0x20) }
    }

    private fun row(mag: Int, n: Int, text: String): IntArray = address(mag, n) + IntArray(40) { odd(text.getOrElse(it) { ' ' }.code) }

    private fun h2418(v: Int): IntArray {
        var w = (v and 1 shl 2) or (v shr 1 and 7 shl 4) or (v shr 4 and 0x7F shl 8) or (v shr 11 and 0x7F shl 16)
        for (p in intArrayOf(1, 2, 4, 8, 16)) if ((1..23).count { it and p != 0 && w shr (it - 1) and 1 == 1 } % 2 == 0) w = w or (1 shl (p - 1))
        if (Integer.bitCount(w) % 2 == 0) w = w or (1 shl 23)
        return intArrayOf(w and 0xFF, w shr 8 and 0xFF, w shr 16 and 0xFF)
    }

    private fun triplet(address: Int, mode: Int, data: Int) = address or (mode shl 6) or (data shl 11)
    private fun extra(mag: Int, vararg t: Int) = address(mag, 26) + intArrayOf(Hamming.code84(0)) + (0 until 13).flatMap { h2418(t.getOrElse(it) { triplet(63, 0x1F, 0) }).toList() }

    private fun pes(vararg lines: IntArray): ByteArray = ByteArrayOutputStream().apply {
        write(0x10)
        for (l in lines) {
            write(0x03); write(0x2C); write(0xE7); write(0xE4)
            assertEquals(42, l.size)
            for (b in l) write(Integer.reverse(b) ushr 24)
        }
        // stuffing
        write(0xFF); write(0x2C); repeat(44) { write(0xFF) }
    }.toByteArray()

    private class Shown(val page: Int, val at: Long, val lines: List<TeletextLine>) { val text get() = lines.joinToString("\n") { it.text } }
    private val out = ArrayList<Shown>()
    private fun stream(vararg pages: TeletextPage) = TeletextStream(pages.toList()) { p, t, l -> out += Shown(p, t, l) }
    private fun TeletextStream.feed(b: ByteArray, at: Long) = payload(b, 0, b.size, at)
    private fun boxed(s: String) = "\u000B\u000B$s\u000A\u000A"
    private val p888 = TeletextPage(0x888, "eng", false)

    @Test fun errorCorrection() {
        assertEquals(0x15, Hamming.code84(0))
        for (v in 0..15) for (bit in -1..7) assertEquals(v, Hamming.h84((Hamming.code84(v) xor (if (bit < 0) 0 else 1 shl bit)).toByte()))
        assertEquals(-1, Hamming.h84((Hamming.code84(5) xor 3).toByte()))
        for (v in intArrayOf(0, 1, 0x3FFFF, 0x2A5C3, 0x15A3C)) {
            val b = h2418(v)
            assertEquals(v, Hamming.h2418(ByteArray(3) { b[it].toByte() }, 0))
            for (bit in 0..23) assertEquals(v, Hamming.h2418(ByteArray(3) { (b[it] xor (if (bit / 8 == it) 1 shl bit % 8 else 0)).toByte() }, 0))
            assertEquals(-1, Hamming.h2418(ByteArray(3) { (b[it] xor (if (it == 0) 0x11 else 0)).toByte() }, 0))
        }
    }

    @Test fun descriptors() {
        fun entry(lang: String, type: Int, mag: Int, page: Int) = lang.map { it.code }.toIntArray() + intArrayOf(type shl 3 or mag, page)
        val body = entry("fra", 1, 1, 0x00) + entry("fra", 2, 0, 0x88) + entry("fra", 5, 0, 0x89) + entry("ger", 2, 7, 0x77)
        val d = intArrayOf(0x52, 1, 9, 0x56, body.size) + body
        val pages = TeletextPage.of(ByteArray(d.size) { d[it].toByte() })
        assertEquals(listOf(0x888, 0x889, 0x777), pages.map { it.number })
        assertEquals(listOf("fra", "fra", "ger"), pages.map { it.language })
        assertEquals(listOf(false, true, false), pages.map { it.sdh })
        // the index page only: a subtitle page there may be
        val index = intArrayOf(0x56, 5) + entry("ger", 1, 1, 0x00)
        assertEquals(listOf(TeletextPage.ANY to "ger"), TeletextPage.of(ByteArray(index.size) { index[it].toByte() }).map { it.number to it.language })
        // cut short, or without any
        assertTrue(TeletextPage.of(byteArrayOf(0x56, 40, 1)).isEmpty())
        assertTrue(TeletextPage.of(ByteArray(0)).isEmpty())
    }

    @Test fun aSubtitleComesAndGoes() {
        val s = stream(p888)
        s.feed(pes(header(0x888), row(8, 20, "   " + boxed("Hello there,")), row(8, 22, "  " + boxed("General."))), 1_000_000)
        assertEquals("Hello there,\nGeneral.", out.single().text)
        assertEquals(1_000_000L, out[0].at)
        assertEquals(listOf(20, 22), out[0].lines.map { it.row })
        // the same again: nothing new; much later: said once more
        s.feed(pes(header(0x888), row(8, 20, boxed("Hello there,")), row(8, 22, boxed("General."))), 3_000_000)
        assertEquals(1, out.size)
        s.feed(pes(header(0x888), row(8, 20, boxed("Hello there,")), row(8, 22, boxed("General."))), 9_000_000)
        assertEquals(2, out.size)
        s.feed(pes(header(0x888)), 10_000_000)
        assertEquals("", out.last().text)
        assertEquals(3, out.size)
        // cleared already
        s.feed(pes(header(0x888)), 20_000_000)
        assertEquals(3, out.size)
    }

    /** every picture brings a few lines: a page spread over two packets is shown whole, from its header on */
    @Test fun spreadOverPackets() {
        val s = stream(p888)
        s.feed(pes(header(0x100)), 0)
        s.feed(pes(header(0x888)), 40_000)
        s.feed(pes(row(8, 20, boxed("One"))), 80_000)
        assertTrue(out.isEmpty())
        s.feed(pes(row(8, 22, boxed("Two")), header(0x8FF)), 120_000)
        assertEquals("One\nTwo", out.single().text)
        assertEquals(40_000L, out[0].at)
        // without an end told, once its rows stop coming
        s.feed(pes(header(0x888), row(8, 22, boxed("Three"))), 160_000)
        assertEquals(1, out.size)
        for (i in 1..4) s.feed(pes(row(1, 5, "news")), 160_000L + i * 40_000)
        assertEquals("Three", out.last().text)
        assertEquals(160_000L, out.last().at)
    }

    @Test fun magazinesSideBySideOrInTurn() {
        val s = stream(p888)
        // side by side: another magazine's header does not end the page
        s.feed(pes(header(0x888), row(8, 20, boxed("One")), header(0x101), row(1, 21, "no"), row(8, 21, boxed("Two"))), 0)
        assertEquals("One\nTwo", out.single().text)
        out.clear()
        // in turn: it does, and the rows that follow are not of this page
        val t = stream(p888)
        t.feed(pes(header(0x888, serial = true), row(8, 20, boxed("One")), header(0x101, serial = true), row(8, 21, boxed("stray"))), 0)
        assertEquals("One", out.single().text)
        out.clear()
        // another page of the same magazine
        val u = stream(p888)
        u.feed(pes(header(0x888), row(8, 20, boxed("One")), header(0x801), row(8, 21, boxed("other"))), 0)
        assertEquals("One", out.single().text)
    }

    @Test fun severalPages() {
        val s = stream(p888, TeletextPage(0x889, "deu", true))
        s.feed(pes(header(0x888), row(8, 20, boxed("One")), header(0x889, national = 4), row(8, 20, boxed("Gr}~e [{"))), 0)
        assertEquals(listOf(0 to "One", 1 to "Grüße Ää"), out.map { it.page to it.text })
    }

    @Test fun pageNotNamed() {
        val s = stream(TeletextPage(TeletextPage.ANY, "ger", false))
        val news = header(0x101).also { it[7] = Hamming.code84(0) }
        s.feed(pes(news, row(1, 5, "news")), 0)
        assertTrue(out.isEmpty())
        s.feed(pes(header(0x777), row(7, 20, boxed("One")), header(0x150), row(1, 20, boxed("other"))), 1_000_000)
        s.feed(pes(header(0x150), row(1, 20, boxed("other"))), 2_000_000)
        assertEquals("One", out.single().text)
        // the page is gone for good
        s.feed(pes(header(0x150), row(1, 20, boxed("other"))), 100_000_000)
        assertEquals("other", out.last().text)
    }

    @Test fun rowsKeptWithoutErase() {
        val s = stream(p888)
        s.feed(pes(header(0x888), row(8, 20, boxed("One"))), 0)
        s.feed(pes(header(0x888, erase = false), row(8, 22, boxed("Two"))), 1_000_000)
        assertEquals("One\nTwo", out.last().text)
        s.feed(pes(header(0x888, erase = false, hidden = true)), 2_000_000)
        assertEquals("", out.last().text)
    }

    @Test fun coloursBoxesAndHeight() {
        val s = stream(p888)
        s.feed(pes(header(0x888), row(8, 20, "\u000D\u0003\u000B\u000BYellow\u0006cyan\u000A\u000A hidden \u000B\u000Bend\u000A\u000A"), row(8, 21, boxed("lower half")), row(8, 22, boxed("\u0011##\u0007text\u0018secret"))), 0)
        val l = out.single().lines
        assertEquals(listOf("Yellow cyan   end", "text"), l.map { it.text })
        assertEquals(listOf(0xFFFF00, 0x00FFFF), l[0].runs.map { it.color })
        assertEquals(TeletextLine.WHITE, l[1].runs.single().color)
        // a page without boxes: its rows as they are
        out.clear()
        stream(p888).feed(pes(header(0x888), row(8, 20, "  plain row")), 0)
        assertEquals("plain row", out.single().text)
    }

    @Test fun nationalSets() {
        fun of(lang: String?, national: Int) = Charsets8.of(Charsets8.regionOf(lang), national)
        fun String.at(c: Char) = this[c.code - 0x20]
        // the header's bits C12 (lowest) to C14
        assertEquals('£', of("eng", 0).at('#'))
        assertEquals('é', of("fra", 1).at('#'))
        assertEquals('å', of("swe", 2).at('}'))
        assertEquals('ř', of("cze", 3).at('_'))
        assertEquals('ß', of("ger", 4).at('~'))
        assertEquals('ñ', of("spa", 5).at('|'))
        assertEquals('ò', of("ita", 6).at('|'))
        assertEquals('ł', of("pol", 0).at('}'))
        assertEquals('ş', of("tur", 3).at('{'))
        assertEquals('đ', of("hrv", 5).at('}'))
        assertEquals('ț', of("rum", 7).at('`'))
        assertEquals('Я', of("rus", 1).at('Q'))
        assertEquals('І', of("ukr", 5).at('Y'))
        assertEquals('Ω', of("gre", 7).at('Y'))
        // an option the region has not
        assertEquals('é', of("pol", 1).at('#'))
        for (r in 0..15) for (n in 0..7) assertEquals(96, Charsets8.of(r, n).length)
        assertEquals(96, Charsets8.G2.length)
    }

    @Test fun regionToldByTheMagazine() {
        val s = stream(TeletextPage(0x888, null, false))
        // group 1 (Polish), an ordinary page
        val p29 = address(8, 29) + intArrayOf(Hamming.code84(0)) + h2418(1 shl 10) + IntArray(36)
        s.feed(pes(p29, header(0x888), row(8, 20, boxed("|{d}"))), 0)
        assertEquals("śżdł", out.single().text)
    }

    @Test fun accentsSentApart() {
        val s = stream(p888)
        // row 20: e acute at column 3, a c with a caron at 4, the music note at 5
        s.feed(pes(header(0x888), extra(8, triplet(60, 0x04, 0), triplet(3, 0x12, 'e'.code), triplet(4, 0x1F, 'c'.code), triplet(5, 0x0F, 0x55)),
            row(8, 20, boxed("aeci!"))), 0)
        assertEquals("aéč♪!", out.single().text)
    }

    @Test fun damagedAndForeignData() {
        val s = stream(p888)
        val r = row(8, 20, boxed("Hello")).also { it[2 + 3] = it[2 + 3] xor 1 }
        s.feed(pes(header(0x888), r), 0)
        assertEquals("H llo", out.single().text)
        out.clear()
        val b = pes(header(0x888), row(8, 20, boxed("x")))
        for (n in 0 until b.size) stream(p888).payload(b, 0, n, 0)
        // another kind of data
        out.clear()
        stream(p888).feed(b.copyOf().also { it[0] = 0x20 }, 0)
        assertTrue(out.isEmpty())
        val rnd = java.util.Random(1)
        val noise = stream(p888, TeletextPage(0x100, null, true))
        repeat(2_000) { val a = pes(*Array(3) { IntArray(42) { rnd.nextInt(256) } }); noise.feed(a, it * 40_000L) }
    }

    @Test fun times() {
        // 10 s of the stream's clock, which the player started at 8 s
        assertEquals(2_000_000L, teletextTimeUs(900_000, -8_000_000, 2_500_000))
        // not stamped, or with a clock of its own
        assertEquals(2_500_000L, teletextTimeUs(-1, -8_000_000, 2_500_000))
        assertEquals(2_500_000L, teletextTimeUs(900_000L * 3_600, -8_000_000, 2_500_000))
        // the stream's clock started again from 0 a second ago
        val turn = (1L shl 33) * 100 / 9
        val offset = -(turn - 5_000_000)
        assertTrue(kotlin.math.abs(6_000_000L - teletextTimeUs(90_000, offset, 5_900_000)) < 5)
        assertTrue(kotlin.math.abs(4_000_000L - teletextTimeUs((1L shl 33) - 90_000, offset, 5_900_000)) < 5)
    }
}
