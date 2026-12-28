package com.thoxy.teluma

import com.thoxy.teluma.player.SubSync
import com.thoxy.teluma.player.VoiceMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SubSyncTest {
    private val rate = 16_000

    /** lines of a dialogue, ms of the film */
    private fun dialogue(seed: Long, from: Long, to: Long): List<LongRange> {
        val r = Random(seed); val out = ArrayList<LongRange>(); var t = from
        while (t < to) { val d = 900L + r.nextInt(3_600); out += t..t + d; t += d + longArrayOf(100, 300, 700, 1_500, 4_000)[r.nextInt(5)] }
        return out
    }

    /** the sound of the film from [from]: a steady loud music, and voices (syllables, four or five a second) during [talk] */
    private fun sound(talk: List<LongRange>, from: Long, seconds: Int, noise: Float = 0.05f): ByteBuffer {
        val r = Random(5); val n = seconds * rate
        val b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            val ms = from + i * 1000L / rate; val t = i.toDouble() / rate
            var x = 0.15 * sin(2 * PI * 440 * t) + noise * r.nextGaussian()
            if (talk.any { ms in it }) { val syllable = maxOf(0.0, sin(2 * PI * 4.4 * t)); for (h in intArrayOf(300, 700, 1_300, 2_100, 3_000)) x += 0.06 * syllable * sin(2 * PI * h * t) }
            val s = (x * 20_000).toInt().coerceIn(-32_768, 32_767).toShort()
            b.putShort(s); b.putShort(s)
        }
        b.flip()
        return b
    }

    private fun heard(b: ByteBuffer, from: Long): VoiceMeter.Heard {
        val m = VoiceMeter()
        // as a decoder gives it, a little at a time
        var at = 0L
        while (b.position() < b.limit()) {
            val part = b.duplicate().order(ByteOrder.LITTLE_ENDIAN); part.limit(minOf(b.position() + 1_024 * 4, b.limit()))
            m.add(part, from * 1000 + at * 1_000_000 / rate, rate, 2, false)
            at += part.remaining() / 4; b.position(part.limit())
        }
        return m.heard()
    }

    private fun VoiceMeter.Heard.against(cues: List<LongRange>) = SubSync.guess(SubSync.voice(levels, frames), fromMs, cues)

    @Test fun findsHowLateTheFileIs() {
        val talk = dialogue(1, 0, 400_000)
        val h = heard(sound(talk, 120_000, 75), 120_000)
        assertEquals(120_000L, h.fromMs); assertEquals(7_500, h.frames)
        for (late in intArrayOf(0, 2_350, -17_400, 41_000)) {
            // a file whose cues come [late] ms too early needs that delay
            val g = h.against(talk.map { it.first - late..it.last - late })!!
            assertTrue("$late: ${g.delayMs}", abs(g.delayMs - late) <= 150)
            assertTrue("$late: z ${g.z} ${g.peak} ${g.next}", g.clear)
        }
    }

    @Test fun aFileForAnotherFilmIsNotTakenForSure() {
        val b = sound(dialogue(1, 0, 400_000), 120_000, 75)
        val first = heard(b.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { limit(60 * rate * 4) }, 120_000); val h = heard(b, 120_000)
        var sure = 0
        // as it is done: twice the same answer, with more sound the second time
        for (seed in 2L..101L) { val g = h.against(dialogue(seed, 0, 400_000)) ?: continue; if (g.clear && g.agrees(first.against(dialogue(seed, 0, 400_000)))) sure++ }
        assertTrue("$sure of 100", sure <= 3)
    }

    @Test fun nothingToFind() {
        // nobody talks
        val quiet = heard(sound(emptyList(), 0, 65), 0).against(dialogue(3, 0, 200_000))
        assertFalse(quiet?.clear == true)
        val talk = dialogue(1, 0, 200_000)
        val h = heard(sound(talk, 0, 65), 0)
        // no cue around, or one that never leaves the screen
        assertNull(h.against(emptyList()))
        assertNull(h.against(listOf(-10_000_000L..10_000_000L)))
        assertNull(h.against(talk.map { it.first + 5_000_000..it.last + 5_000_000 }))
        // digital silence, and too little sound
        assertNull(SubSync.guess(FloatArray(1_400), 0, talk))
        assertNull(SubSync.guess(FloatArray(100) { it.toFloat() }, 0, talk))
    }

    @Test fun startsAgainWhenTheFilmIsMoved() {
        val m = VoiceMeter(); val b = sound(emptyList(), 0, 2)
        m.add(b, 0, rate, 2, false); m.add(b, 2_000_000, rate, 2, false)
        assertEquals(4, m.seconds)
        m.add(b, 60_000_000, rate, 2, false)
        assertEquals(60_000L, m.heard().fromMs); assertEquals(2, m.seconds)
        assertEquals(0, b.position())
        // never more than it can hold
        for (i in 1..100) m.add(b, 60_000_000L + i * 2_000_000, rate, 2, false)
        assertEquals(VoiceMeter.MAX_S, m.seconds)
    }
}
