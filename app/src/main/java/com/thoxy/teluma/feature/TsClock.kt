package com.thoxy.teluma.feature

/**
 * How much time an MPEG transport stream has carried so far, by its clock references (PCR): what was received of a
 * replay that comes faster or slower than it was broadcast. Fed as the bytes come, in pieces of any size.
 */
internal class TsClock {
    private val pkt = ByteArray(PACKET)
    private var n = 0
    private var pid = -1
    private var last = -1L
    private var ticks = 0L

    /** in milliseconds; 0 when the stream carries no clock */
    val ms get() = ticks / 90

    fun feed(b: ByteArray, off: Int, len: Int) {
        var i = off; val end = off + len
        while (i < end) {
            // between two packets: the next one starts at a sync byte
            if (n == 0 && b[i] != SYNC) { i++; continue }
            val k = minOf(PACKET - n, end - i)
            System.arraycopy(b, i, pkt, n, k)
            n += k; i += k
            if (n == PACKET) { n = 0; packet() }
        }
    }

    /** What comes next does not follow (connected again): the time in between is not counted. */
    fun cut() { n = 0; last = -1 }

    private fun u(i: Int) = pkt[i].toInt() and 0xFF

    private fun packet() {
        // an adaptation field, long enough for a clock, that says it has one
        if (u(3) and 0x20 == 0 || u(4) < 7 || u(5) and 0x10 == 0) return
        val p = (u(1) and 0x1F shl 8) or u(2)
        if (pid < 0) pid = p else if (p != pid) return
        val t = (u(6).toLong() shl 25) or (u(7).toLong() shl 17) or (u(8).toLong() shl 9) or (u(9).toLong() shl 1) or (u(10).toLong() shr 7)
        if (last >= 0) (t - last).let { d ->
            // the clock starts again after 26 hours; any other jump is a new timeline
            val step = if (d < 0 && last - t > WRAP / 2) d + WRAP else d
            if (step in 1..MAX_STEP) ticks += step
        }
        last = t
    }

    private companion object { const val PACKET = 188; const val SYNC: Byte = 0x47; const val WRAP = 1L shl 33; const val MAX_STEP = 90_000L * 10 }
}
