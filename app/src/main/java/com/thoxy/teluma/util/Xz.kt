package com.thoxy.teluma.util

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32

/*
 * Streaming .xz decoder (Android ships none, and this app adds no library).
 *
 * A Kotlin port of the design of XZ for Java and XZ Embedded by Lasse Collin and Igor Pavlov
 * (https://tukaani.org/xz/java.html, https://tukaani.org/xz/embedded.html), both in the public domain:
 * stream header / footer / index, block headers, the LZMA2 chunk layer, the LZMA decoder (range coder,
 * literal / match / rep coders) and the CRC32, CRC64 and SHA-256 integrity checks.
 *
 * Memory stays bounded by the dictionary of the file (and by the size of the data when that is smaller: the
 * window grows as it fills), whatever the size of what comes out; nothing else is buffered than one LZMA2
 * chunk (64 KiB at most).
 *
 * Filters: LZMA2, and Delta in front of it. The BCJ filters (x86, ARM...) are for executables and are refused
 * with a clear error.
 */
class XzInputStream(private val src: InputStream) : InputStream() {
    private var consumed = 0L
    private var tap: CRC32? = null
    private var inStream = false
    private var first = true
    private var done = false
    private var failure: IOException? = null
    private var flags0 = 0
    private var checkType = 0
    private var block: Block? = null
    private var lzma2: Lzma2Decoder? = null
    private val one = ByteArray(1)
    private val tmp = ByteArray(64)

    // what the index must say about the blocks, kept in constant memory
    private var blocks = 0L
    private var unpaddedSum = 0L
    private var uncompressedSum = 0L
    private val records = CRC32()

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        failure?.let { throw it }
        if (done) return -1
        try {
            while (true) {
                val bl = block ?: nextBlock() ?: run { done = true; return -1 }
                val n = bl.read(b, off, len)
                if (n > 0) return n
                block = null
            }
        } catch (e: IOException) {
            failure = e; throw e
        } catch (e: IndexOutOfBoundsException) {
            // a damaged file can send the decoder anywhere: it is corrupt, not a bug to crash on
            throw corrupt("damaged data").also { failure = it }
        }
    }

    override fun close() { lzma2 = null; block = null; src.close() }

    // ---- bytes of the compressed file

    internal fun readFully(b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = src.read(b, off + n, len - n)
            if (r < 0) throw EOFException("xz: file is truncated")
            n += r
        }
        consumed += len
        tap?.update(b, off, len)
    }

    internal fun readByte(): Int {
        val r = src.read()
        if (r < 0) throw EOFException("xz: file is truncated")
        consumed++
        tap?.update(r)
        return r
    }

    private fun readVli(): Long {
        var r = 0L
        var shift = 0
        while (true) {
            val b = readByte()
            r = r or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) { if (b == 0 && shift != 0) throw corrupt("number"); return r }
            shift += 7
            if (shift >= 63) throw corrupt("number")
        }
    }

    private fun le32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun crc32(b: ByteArray, off: Int, len: Int): Long = CRC32().apply { update(b, off, len) }.value

    // ---- stream

    /** False at the clean end of the file (after the last stream and its padding). */
    private fun streamHeader(): Boolean {
        var b = src.read()
        if (first) {
            if (b < 0) throw EOFException("xz: empty file")
        } else {
            // streams may follow each other, with zeros in between by groups of four
            var pad = 0
            while (b == 0) { pad++; b = src.read() }
            if (pad and 3 != 0) throw corrupt("stream padding")
            if (b < 0) return false
        }
        first = false
        tmp[0] = b.toByte()
        consumed++
        readFully(tmp, 1, 11)
        for (i in MAGIC.indices) if (tmp[i] != MAGIC[i]) throw IOException("xz: not an xz file")
        if (crc32(tmp, 6, 2) != le32(tmp, 8)) throw corrupt("stream header")
        flags0 = tmp[6].toInt() and 0xFF
        val f = tmp[7].toInt() and 0xFF
        if (flags0 != 0 || f and 0xF0 != 0) throw IOException("xz: unsupported stream options")
        checkType = f
        blocks = 0; unpaddedSum = 0; uncompressedSum = 0; records.reset()
        return true
    }

    private fun nextBlock(): Block? {
        while (true) {
            if (!inStream) { if (!streamHeader()) return null; inStream = true }
            val sz = readByte()
            if (sz != 0) return blockHeader(sz).also { block = it }
            index()
            inStream = false
        }
    }

    private fun blockHeader(sz: Int): Block {
        val size = (sz + 1) * 4
        val h = ByteArray(size)
        h[0] = sz.toByte()
        readFully(h, 1, size - 1)
        val end = size - 4
        if (crc32(h, 0, end) != le32(h, end)) throw corrupt("block header")
        val fl = h[1].toInt() and 0xFF
        if (fl and 0x3C != 0) throw IOException("xz: unsupported block options")
        var p = 2
        fun vli(): Long {
            var r = 0L
            var shift = 0
            while (true) {
                if (p >= end) throw corrupt("block header")
                val b = h[p++].toInt() and 0xFF
                r = r or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) { if (b == 0 && shift != 0) throw corrupt("block header"); return r }
                shift += 7
                if (shift >= 63) throw corrupt("block header")
            }
        }
        val compressed = if (fl and 0x40 != 0) vli().also { if (it == 0L) throw corrupt("block header") } else -1L
        val uncompressed = if (fl and 0x80 != 0) vli() else -1L
        val n = (fl and 3) + 1
        var dict = -1L
        val deltas = ArrayList<Int>()
        for (i in 0 until n) {
            val id = vli()
            val ps = vli()
            if (ps > end - p) throw corrupt("block header")
            val last = i == n - 1
            when {
                id == 0x21L && last && ps == 1L -> {
                    val d = h[p].toInt() and 0xFF
                    if (d > 40) throw corrupt("dictionary size")
                    dict = if (d == 40) 0xFFFFFFFFL else (2L or (d and 1).toLong()) shl (d / 2 + 11)
                }
                id == 0x03L && !last && ps == 1L -> deltas += (h[p].toInt() and 0xFF) + 1
                id in 0x04L..0x0BL -> throw IOException("xz: the ${BCJ[(id - 4).toInt()]} executable filter is not supported")
                else -> throw IOException("xz: unsupported filter chain")
            }
            p += ps.toInt()
        }
        while (p < end) if (h[p++] != 0.toByte()) throw IOException("xz: unsupported block options")
        val lz = lzma2?.takeIf { it.dictSize == dict } ?: Lzma2Decoder(this, dict).also { lzma2 = it }
        lz.start()
        // the filters undo each other from the last one (LZMA2) to the first
        var chain: Source = lz
        for (i in deltas.indices.reversed()) chain = Delta(chain, deltas[i])
        return Block(size, compressed, uncompressed, chain)
    }

    internal interface Source { fun read(b: ByteArray, off: Int, len: Int): Int }

    private class Delta(private val up: Source, private val dist: Int) : Source {
        private val hist = ByteArray(256)
        private var pos = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = up.read(b, off, len)
            for (i in off until off + n) {
                b[i] = (b[i] + hist[(dist + pos) and 0xFF]).toByte()
                hist[pos-- and 0xFF] = b[i]
            }
            return n
        }
    }

    private inner class Block(val headerSize: Int, val compressed: Long, val uncompressed: Long, val chain: Source) {
        private val startAt = consumed
        private var produced = 0L
        private val crc = if (checkType == 1) CRC32() else null
        private var crc64 = -1L
        private val sha = if (checkType == 10) MessageDigest.getInstance("SHA-256") else null

        fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = chain.read(b, off, len)
            if (n > 0) {
                produced += n
                if (uncompressed in 0 until produced) throw corrupt("block is longer than announced")
                when (checkType) {
                    1 -> crc!!.update(b, off, n)
                    4 -> { var c = crc64; for (i in off until off + n) c = CRC64[(b[i].toInt() xor c.toInt()) and 0xFF] xor (c ushr 8); crc64 = c }
                    10 -> sha!!.update(b, off, n)
                }
                return n
            }
            val size = consumed - startAt
            if ((compressed >= 0 && size != compressed) || (uncompressed >= 0 && produced != uncompressed)) throw corrupt("block size")
            var pad = size
            while (pad and 3L != 0L) { if (readByte() != 0) throw corrupt("block padding"); pad++ }
            val cs = CHECK_SIZE[checkType]
            readFully(tmp, 0, cs)
            // a check of a kind we cannot compute (reserved ids) is skipped, as the format allows
            val ok = when (checkType) {
                1 -> le32(tmp, 0) == crc!!.value
                4 -> (le32(tmp, 0) or (le32(tmp, 4) shl 32)) == crc64.inv()
                10 -> { val d = sha!!.digest(); (0 until 32).all { d[it] == tmp[it] } }
                else -> true
            }
            if (!ok) throw corrupt("integrity check (${CHECK_NAME[checkType] ?: checkType}) failed")
            val unpadded = headerSize + size + cs
            blocks++; unpaddedSum += unpadded; uncompressedSum += produced
            record(records, unpadded, produced)
            return -1
        }
    }

    private fun record(c: CRC32, a: Long, b: Long) {
        for (i in 0 until 8) c.update((a ushr (8 * i)).toInt() and 0xFF)
        for (i in 0 until 8) c.update((b ushr (8 * i)).toInt() and 0xFF)
    }

    /** The index (its first byte, zero, is already read) and the stream footer: both must agree with the blocks decoded. */
    private fun index() {
        val startAt = consumed - 1
        val crc = CRC32().apply { update(0) }
        tap = crc
        val n = readVli()
        if (n != blocks) throw corrupt("index")
        val seen = CRC32()
        var unp = 0L
        var unc = 0L
        for (i in 0 until n) {
            val a = readVli()
            val b = readVli()
            unp += a; unc += b
            record(seen, a, b)
        }
        if (unp != unpaddedSum || unc != uncompressedSum || seen.value != records.value) throw corrupt("index")
        while ((consumed - startAt) and 3L != 0L) if (readByte() != 0) throw corrupt("index")
        tap = null
        readFully(tmp, 0, 4)
        if (le32(tmp, 0) != crc.value) throw corrupt("index")
        val indexSize = consumed - startAt

        readFully(tmp, 0, 12)
        if (tmp[10] != 'Y'.code.toByte() || tmp[11] != 'Z'.code.toByte()) throw corrupt("stream footer")
        if (crc32(tmp, 4, 6) != le32(tmp, 0)) throw corrupt("stream footer")
        if ((le32(tmp, 4) + 1) * 4 != indexSize) throw corrupt("stream footer")
        if ((tmp[8].toInt() and 0xFF) != flags0 || (tmp[9].toInt() and 0xFF) != checkType) throw corrupt("stream footer")
    }

    internal companion object {
        private val MAGIC = byteArrayOf(0xFD.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0)
        private val CHECK_SIZE = intArrayOf(0, 4, 4, 4, 8, 8, 8, 16, 16, 16, 32, 32, 32, 64, 64, 64)
        private val CHECK_NAME = mapOf(1 to "CRC32", 4 to "CRC64", 10 to "SHA-256")
        private val BCJ = arrayOf("x86", "PowerPC", "IA-64", "ARM", "ARM-Thumb", "SPARC", "ARM64", "RISC-V")
        private val CRC64 = LongArray(256).also { t ->
            for (i in 0 until 256) {
                var c = i.toLong()
                repeat(8) { c = if (c and 1L != 0L) (c ushr 1) xor -0x3693a86a2878f0beL else c ushr 1 }
                t[i] = c
            }
        }

        fun corrupt(what: String) = IOException("xz: file is corrupt ($what)")
    }
}

/**
 * LZMA2: chunks of at most 2 MiB of data, each either stored or LZMA-coded in at most 64 KiB, with the
 * dictionary shared along the block. The window is circular; it starts small and doubles until it reaches
 * the dictionary size of the file, so a short file never costs its (often 8 to 64 MiB) dictionary.
 */
internal class Lzma2Decoder(private val xz: XzInputStream, val dictSize: Long) : XzInputStream.Source {
    // ---- window
    private var buf = ByteArray(minOf(dictSize, FIRST_WINDOW.toLong()).toInt())
    private var cap = buf.size
    private var start = 0
    private var pos = 0
    private var full = 0
    private var limit = 0
    private var pendingLen = 0
    private var pendingDist = 0

    // ---- chunk layer
    private var left = 0
    private var lzmaChunk = false
    private var needDictReset = true
    private var needProps = true
    private var end = false

    // ---- range decoder, over the bytes of one chunk
    private val rc = ByteArray(0x10000 + SLACK)
    private var rcPos = 0
    private var rcEnd = 0
    private var range = 0
    private var code = 0

    // ---- LZMA
    private var lc = 0
    private var lpMask = 0
    private var posMask = 0
    private var state = 0
    private var rep0 = 0
    private var rep1 = 0
    private var rep2 = 0
    private var rep3 = 0
    private val isMatch = ShortArray(STATES shl 4)
    private val isRep = ShortArray(STATES)
    private val isRep0 = ShortArray(STATES)
    private val isRep1 = ShortArray(STATES)
    private val isRep2 = ShortArray(STATES)
    private val isRep0Long = ShortArray(STATES shl 4)
    private val distSlots = ShortArray(4 shl 6)
    private val distSpecial = ShortArray(10 shl 5)
    private val distAlign = ShortArray(16)
    private val literals = ShortArray(0x300 shl 4)
    /** per length coder: choice 2, low 16x8, mid 16x8, high 256 */
    private val matchLen = ShortArray(LEN_PROBS)
    private val repLen = ShortArray(LEN_PROBS)

    /** A new block: nothing is carried over from the one before. */
    fun start() {
        needDictReset = true; needProps = true; end = false; left = 0
        resetWindow()
    }

    private fun resetWindow() {
        start = 0; pos = 0; full = 0; limit = 0; pendingLen = 0
        buf[cap - 1] = 0
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (end) return -1
        var o = off
        var n = len
        while (n > 0) {
            if (left == 0) {
                chunkHeader()
                if (end) return if (o == off) -1 else o - off
            }
            val want = minOf(left, n)
            if (lzmaChunk) {
                limit = if (cap - pos <= want) cap else pos + want
                decode()
            } else {
                val c = minOf(cap - pos, want)
                xz.readFully(buf, pos, c)
                pos += c
                if (full < pos) full = pos
            }
            val c = pos - start
            System.arraycopy(buf, start, b, o, c)
            if (pos == cap) { if (cap < dictSize) grow() else pos = 0 }
            start = pos
            o += c; n -= c; left -= c
            if (left == 0 && lzmaChunk && (rcPos != rcEnd || code != 0 || pendingLen != 0)) throw XzInputStream.corrupt("LZMA2 chunk")
        }
        return o - off
    }

    private fun grow() {
        val to = minOf(dictSize, cap * 2L)
        if (to > MAX_WINDOW) throw IOException("xz: the dictionary of this file (${dictSize shr 20} MiB) is too large")
        buf = try { buf.copyOf(to.toInt()) } catch (_: OutOfMemoryError) {
            throw IOException("xz: not enough memory for the dictionary of this file (${dictSize shr 20} MiB)")
        }
        cap = buf.size
    }

    private fun chunkHeader() {
        val control = xz.readByte()
        if (control == 0) { end = true; return }
        if (control >= 0xE0 || control == 1) {
            needProps = true; needDictReset = false
            resetWindow()
        } else if (needDictReset) throw XzInputStream.corrupt("LZMA2 chunk")
        if (control >= 0x80) {
            lzmaChunk = true
            left = ((control and 0x1F) shl 16) + (xz.readByte() shl 8) + xz.readByte() + 1
            val size = (xz.readByte() shl 8) + xz.readByte() + 1
            if (control >= 0xC0) {
                needProps = false
                props(xz.readByte())
            } else if (needProps) throw XzInputStream.corrupt("LZMA2 chunk")
            else if (control >= 0xA0) resetState()
            if (size < 5) throw XzInputStream.corrupt("LZMA2 chunk")
            xz.readFully(rc, 0, size)
            java.util.Arrays.fill(rc, size, size + SLACK, 0)
            if (rc[0] != 0.toByte()) throw XzInputStream.corrupt("LZMA2 chunk")
            code = ((rc[1].toInt() and 0xFF) shl 24) or ((rc[2].toInt() and 0xFF) shl 16) or ((rc[3].toInt() and 0xFF) shl 8) or (rc[4].toInt() and 0xFF)
            range = -1
            rcPos = 5; rcEnd = size
        } else if (control > 2) throw XzInputStream.corrupt("LZMA2 chunk")
        else {
            lzmaChunk = false
            left = (xz.readByte() shl 8) + xz.readByte() + 1
        }
    }

    private fun props(p0: Int) {
        var p = p0
        if (p > (4 * 5 + 4) * 9 + 8) throw XzInputStream.corrupt("LZMA properties")
        val pb = p / 45; p -= pb * 45
        val lp = p / 9
        lc = p - lp * 9
        if (lc + lp > 4) throw XzInputStream.corrupt("LZMA properties")
        lpMask = (1 shl lp) - 1
        posMask = (1 shl pb) - 1
        resetState()
    }

    private fun resetState() {
        state = 0; rep0 = 0; rep1 = 0; rep2 = 0; rep3 = 0
        for (a in arrayOf(isMatch, isRep, isRep0, isRep1, isRep2, isRep0Long, distSlots, distSpecial, distAlign, literals, matchLen, repLen)) a.fill(PROB_INIT)
    }

    // ---- range decoder

    private fun bit(probs: ShortArray, i: Int): Int {
        if (range and TOP_MASK == 0) { code = (code shl 8) or (rc[rcPos++].toInt() and 0xFF); range = range shl 8 }
        val p = probs[i].toInt()
        val bound = (range ushr 11) * p
        // unsigned compare
        return if ((code xor Int.MIN_VALUE) < (bound xor Int.MIN_VALUE)) {
            range = bound
            probs[i] = (p + ((2048 - p) ushr 5)).toShort()
            0
        } else {
            range -= bound; code -= bound
            probs[i] = (p - (p ushr 5)).toShort()
            1
        }
    }

    private fun tree(probs: ShortArray, off: Int, size: Int): Int {
        var s = 1
        do s = (s shl 1) or bit(probs, off + s) while (s < size)
        return s - size
    }

    private fun reverseTree(probs: ShortArray, off: Int, bits: Int): Int {
        var s = 1
        var r = 0
        for (i in 0 until bits) {
            val b = bit(probs, off + s)
            s = (s shl 1) or b
            r = r or (b shl i)
        }
        return r
    }

    private fun direct(count: Int): Int {
        var r = 0
        var c = count
        do {
            if (range and TOP_MASK == 0) { code = (code shl 8) or (rc[rcPos++].toInt() and 0xFF); range = range shl 8 }
            range = range ushr 1
            val t = (code - range) ushr 31
            code -= range and (t - 1)
            r = (r shl 1) or (1 - t)
        } while (--c != 0)
        return r
    }

    // ---- LZMA

    private fun decode() {
        if (pendingLen > 0) repeat(pendingDist, pendingLen)
        while (pos < limit) {
            if (rcPos > rcEnd) throw XzInputStream.corrupt("LZMA data")
            val posState = pos and posMask
            if (bit(isMatch, (state shl 4) + posState) == 0) {
                literal()
            } else {
                val len = if (bit(isRep, state) == 0) match(posState) else repMatch(posState)
                repeat(rep0, len)
            }
        }
        if (range and TOP_MASK == 0) { code = (code shl 8) or (rc[rcPos++].toInt() and 0xFF); range = range shl 8 }
        if (rcPos > rcEnd) throw XzInputStream.corrupt("LZMA data")
    }

    private fun literal() {
        val prev = buf[if (pos == 0) cap - 1 else pos - 1].toInt() and 0xFF
        val off = ((prev ushr (8 - lc)) + ((pos and lpMask) shl lc)) * 0x300
        var s = 1
        if (state < 7) {
            do s = (s shl 1) or bit(literals, off + s) while (s < 0x100)
        } else {
            var back = pos - rep0 - 1
            if (back < 0) back += cap
            var mb = buf[back].toInt() and 0xFF
            var o = 0x100
            do {
                mb = mb shl 1
                val matchBit = mb and o
                val b = bit(literals, off + o + matchBit + s)
                s = (s shl 1) or b
                o = o and ((0 - b) xor matchBit.inv())
            } while (s < 0x100)
        }
        buf[pos++] = s.toByte()
        if (full < pos) full = pos
        state = if (state <= 3) 0 else if (state <= 9) state - 3 else state - 6
    }

    private fun len(probs: ShortArray, posState: Int): Int = when {
        bit(probs, 0) == 0 -> tree(probs, 2 + (posState shl 3), 8) + 2
        bit(probs, 1) == 0 -> tree(probs, 2 + 128 + (posState shl 3), 8) + 10
        else -> tree(probs, 2 + 256, 256) + 18
    }

    private fun match(posState: Int): Int {
        state = if (state < 7) 7 else 10
        rep3 = rep2; rep2 = rep1; rep1 = rep0
        val len = len(matchLen, posState)
        val slot = tree(distSlots, (if (len < 6) len - 2 else 3) shl 6, 64)
        if (slot < 4) rep0 = slot
        else {
            val n = (slot shr 1) - 1
            rep0 = (2 or (slot and 1)) shl n
            rep0 = if (slot < 14) rep0 or reverseTree(distSpecial, (slot - 4) shl 5, n)
            else rep0 or (direct(n - 4) shl 4) or reverseTree(distAlign, 0, 4)
        }
        return len
    }

    private fun repMatch(posState: Int): Int {
        if (bit(isRep0, state) == 0) {
            if (bit(isRep0Long, (state shl 4) + posState) == 0) {
                state = if (state < 7) 9 else 11
                return 1
            }
        } else {
            val t: Int
            if (bit(isRep1, state) == 0) t = rep1
            else {
                if (bit(isRep2, state) == 0) t = rep2 else { t = rep3; rep3 = rep2 }
                rep2 = rep1
            }
            rep1 = rep0; rep0 = t
        }
        state = if (state < 7) 8 else 11
        return len(repLen, posState)
    }

    /** Copies [len] bytes from [dist] + 1 bytes back; what does not fit before the limit is kept for the next call. */
    private fun repeat(dist: Int, len: Int) {
        if (dist < 0 || dist >= full) throw XzInputStream.corrupt("LZMA distance")
        var n = minOf(limit - pos, len)
        pendingLen = len - n
        pendingDist = dist
        var back = pos - dist - 1
        if (back < 0) {
            // the source starts at the end of the circular window
            back += cap
            val c = minOf(cap - back, n)
            System.arraycopy(buf, back, buf, pos, c)
            pos += c; n -= c; back = 0
        }
        if (n > 0) {
            if (n >= 16 && back + n <= pos) {
                System.arraycopy(buf, back, buf, pos, n)
                pos += n
            } else {
                // overlapping: the bytes just written are part of the source
                val b = buf
                var p = pos
                val e = p + n
                while (p < e) b[p++] = b[back++]
                pos = p
            }
        }
        if (full < pos) full = pos
    }

    private companion object {
        const val STATES = 12
        const val LEN_PROBS = 2 + 128 + 128 + 256
        const val PROB_INIT: Short = 1024
        const val TOP_MASK = -0x1000000
        /** zeros after a chunk: one symbol never reads further than this past its end before the check */
        const val SLACK = 64
        const val FIRST_WINDOW = 1 shl 20
        /** xz -9 needs 64 MiB; a file that asks for more than the app can spare is refused instead of taking all of it */
        val MAX_WINDOW = minOf(256L shl 20, Runtime.getRuntime().maxMemory() / 3)
    }
}
