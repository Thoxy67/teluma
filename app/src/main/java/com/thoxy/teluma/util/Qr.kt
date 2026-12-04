package com.thoxy.teluma.util

import android.graphics.Bitmap
import android.graphics.Color

/**
 * A QR code encoder for short texts (an URL): byte mode, error correction level M, versions 1-10.
 * Follows the structure of Project Nayuki's reference encoder (MIT), cut down to what is needed here.
 *
 * Ported from the same author's TV Launcher (launcher/app/src/main/kotlin/com/thoxy/tvlauncher/Qr.kt),
 * MIT License, Copyright (c) 2026 Thoxy.
 */
object Qr {
    // level M, index = version
    private val ECC_PER_BLOCK = intArrayOf(-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val BLOCKS = intArrayOf(-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)

    private fun rawModules(ver: Int): Int {
        var r = (16 * ver + 128) * ver + 64
        if (ver >= 2) {
            val n = ver / 7 + 2
            r -= (25 * n - 10) * n - 55
            if (ver >= 7) r -= 36
        }
        return r
    }

    private fun dataCodewords(ver: Int) = rawModules(ver) / 8 - ECC_PER_BLOCK[ver] * BLOCKS[ver]

    /** true = dark, [y][x]. */
    fun encode(text: String): Array<BooleanArray> {
        val data = text.toByteArray(Charsets.UTF_8)
        val ver = (1..10).firstOrNull { v -> 4 + (if (v < 10) 8 else 16) + data.size * 8 <= dataCodewords(v) * 8 }
            ?: throw IllegalArgumentException("text too long for a QR code")
        // bit stream
        val bits = ArrayList<Boolean>()
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) bits += (v ushr i) and 1 != 0 }
        put(4, 4)
        put(data.size, if (ver < 10) 8 else 16)
        for (b in data) put(b.toInt() and 0xff, 8)
        val cap = dataCodewords(ver) * 8
        put(0, minOf(4, cap - bits.size))
        put(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < cap) { put(pad, 8); pad = pad xor 0xEC xor 0x11 }
        val cw = ByteArray(bits.size / 8) { i -> (0 until 8).fold(0) { acc, j -> (acc shl 1) or if (bits[i * 8 + j]) 1 else 0 }.toByte() }
        val all = addEcc(cw, ver)

        val size = ver * 4 + 17
        val m = Array(size) { BooleanArray(size) }
        val fn = Array(size) { BooleanArray(size) }
        fun set(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }

        for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    set(x, y, d != 2 && d != 4)
                }
            }
        }
        finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
        val align = alignPositions(ver, size)
        for (i in align.indices) for (j in align.indices) {
            if ((i == 0 && j == 0) || (i == 0 && j == align.size - 1) || (i == align.size - 1 && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) set(align[i] + dx, align[j] + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        }
        format(m, fn, size, 0)
        if (ver >= 7) {
            var rem = ver
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val vb = (ver shl 12) or rem
            for (i in 0 until 18) {
                val bit = (vb ushr i) and 1 != 0
                val a = size - 11 + i % 3; val b = i / 3
                set(a, b, bit); set(b, a, bit)
            }
        }
        // data, zigzag
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) for (j in 0 until 2) {
                val x = right - j
                val up = ((right + 1) and 2) == 0
                val y = if (up) size - 1 - vert else vert
                if (!fn[y][x] && i < all.size * 8) {
                    m[y][x] = ((all[i ushr 3].toInt() ushr (7 - (i and 7))) and 1) != 0
                    i++
                }
            }
            right -= 2
        }
        // best mask
        var best = 0; var bestScore = Int.MAX_VALUE
        for (mask in 0 until 8) {
            mask(m, fn, size, mask); format(m, fn, size, mask)
            val s = penalty(m, size)
            if (s < bestScore) { best = mask; bestScore = s }
            mask(m, fn, size, mask)
        }
        mask(m, fn, size, best); format(m, fn, size, best)
        return m
    }

    private fun alignPositions(ver: Int, size: Int): IntArray {
        if (ver == 1) return IntArray(0)
        val n = ver / 7 + 2
        val step = (ver * 4 + n * 2 + 1) / (n * 2 - 2) * 2
        val r = IntArray(n)
        r[0] = 6
        var pos = size - 7
        for (k in n - 1 downTo 1) { r[k] = pos; pos -= step }
        return r
    }

    private fun format(m: Array<BooleanArray>, fn: Array<BooleanArray>, size: Int, mask: Int) {
        val data = (0 shl 3) or mask // level M = 0b00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        fun bit(i: Int) = (bits ushr i) and 1 != 0
        fun set(x: Int, y: Int, d: Boolean) { m[y][x] = d; fn[y][x] = true }
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9 until 15) set(14 - i, 8, bit(i))
        for (i in 0 until 8) set(size - 1 - i, 8, bit(i))
        for (i in 8 until 15) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true)
    }

    private fun mask(m: Array<BooleanArray>, fn: Array<BooleanArray>, size: Int, k: Int) {
        for (y in 0 until size) for (x in 0 until size) {
            if (fn[y][x]) continue
            val inv = when (k) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> x * y % 2 + x * y % 3 == 0
                6 -> (x * y % 2 + x * y % 3) % 2 == 0
                else -> ((x + y) % 2 + x * y % 3) % 2 == 0
            }
            if (inv) m[y][x] = !m[y][x]
        }
    }

    /** Rules 1, 2 and 4 of the standard (rule 3 only fine-tunes the choice). */
    private fun penalty(m: Array<BooleanArray>, size: Int): Int {
        var s = 0
        for (pass in 0..1) for (a in 0 until size) {
            var run = 1
            for (b in 1 until size) {
                val same = if (pass == 0) m[a][b] == m[a][b - 1] else m[b][a] == m[b - 1][a]
                if (same) { run++; if (run == 5) s += 3 else if (run > 5) s++ } else run = 1
            }
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val c = m[y][x]
            if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) s += 3
        }
        val dark = m.sumOf { r -> r.count { it } }
        val total = size * size
        s += ((kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1).coerceAtLeast(0) * 10
        return s
    }

    private fun addEcc(data: ByteArray, ver: Int): ByteArray {
        val nBlocks = BLOCKS[ver]
        val ecc = ECC_PER_BLOCK[ver]
        val raw = rawModules(ver) / 8
        val nShort = nBlocks - raw % nBlocks
        val shortLen = raw / nBlocks
        val div = rsDivisor(ecc)
        val blocks = ArrayList<ByteArray>()
        var k = 0
        for (i in 0 until nBlocks) {
            val len = shortLen - ecc + if (i < nShort) 0 else 1
            val dat = data.copyOfRange(k, k + len)
            k += len
            val e = rsRemainder(dat, div)
            val block = ByteArray(shortLen + 1)
            // short blocks get a placeholder byte before their ECC so all blocks line up
            dat.copyInto(block, 0)
            e.copyInto(block, block.size - ecc)
            blocks += block
        }
        val out = ByteArray(raw)
        var o = 0
        for (i in 0 until shortLen + 1) for (j in blocks.indices) {
            if (i != shortLen - ecc || j >= nShort) out[o++] = blocks[j][i]
        }
        return out
    }

    private fun mul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z and 0xff
    }

    internal fun rsDivisor(degree: Int): IntArray {
        val r = IntArray(degree)
        r[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in r.indices) {
                r[j] = mul(r[j], root)
                if (j + 1 < r.size) r[j] = r[j] xor r[j + 1]
            }
            root = mul(root, 0x02)
        }
        return r
    }

    internal fun rsRemainder(data: ByteArray, div: IntArray): ByteArray {
        val r = IntArray(div.size)
        for (b in data) {
            val f = (b.toInt() and 0xff) xor r[0]
            System.arraycopy(r, 1, r, 0, r.size - 1)
            r[r.size - 1] = 0
            for (i in r.indices) r[i] = r[i] xor mul(div[i], f)
        }
        return ByteArray(r.size) { r[it].toByte() }
    }

    /** White square with a 4-module quiet zone, [px] pixels per module. */
    fun bitmap(text: String, px: Int): Bitmap {
        val m = encode(text)
        val n = m.size + 8
        val pixels = IntArray(n * n * px * px)
        val w = n * px
        for (y in 0 until n * px) for (x in 0 until w) {
            val my = y / px - 4; val mx = x / px - 4
            val dark = my in m.indices && mx in m.indices && m[my][mx]
            pixels[y * w + x] = if (dark) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, w, w, Bitmap.Config.RGB_565)
    }
}
