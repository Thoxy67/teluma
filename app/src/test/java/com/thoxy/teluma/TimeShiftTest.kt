package com.thoxy.teluma

import com.thoxy.teluma.feature.link.ShiftWindow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** Live TV kept on disk: what is kept, where it can be joined, what is read back. */
class TimeShiftTest {
    private lateinit var dir: File
    private var now = 1_000_000L

    @Before fun make() { dir = Files.createTempDirectory("shift").toFile() }
    @After fun clean() { dir.deleteRecursively() }

    private fun packet(pid: Int, start: Boolean = false, key: Boolean = false, fill: Int = 0): ByteArray {
        val b = ByteArray(188) { fill.toByte() }
        b[0] = 0x47; b[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte(); b[2] = pid.toByte()
        b[3] = (if (key) 0x30 else 0x10).toByte()
        if (key) { b[4] = 7; b[5] = 0x40 }
        return b
    }

    /** one second of a stream: the program table, a keyframe, then plain packets */
    private fun second(n: Int, packets: Int = 10): ByteArray =
        packet(0, start = true, fill = n) + packet(256, start = true, key = true, fill = n) + ByteArray(0).let { (2 until packets).fold(it) { a, _ -> a + packet(256, fill = n) } }

    private fun window(max: Long = 1L shl 20, seg: Int = 4096) = ShiftWindow(dir, max, seg) { now }

    private fun read(w: ShiftWindow, wall: Long): ByteArray = ByteArrayOutputStream().also { w.read(wall, it) }.toByteArray()

    @Test fun joinsAtTheTableBeforeAKeyframe() {
        val w = window()
        // pieces of any size: a packet's header may be cut in two
        val all = (0 until 5).map { second(it) }
        for (s in all) { var o = 0; while (o < s.size) { val n = minOf(5 + o % 7, s.size - o); w.write(s, o, n); o += n }; now += 2_000 }
        assertEquals(1_000_000L, w.oldest)
        assertEquals(1_004_000L, w.mark(1_005_000))
        assertEquals("before the window: its start", 1_000_000L, w.mark(5))
        assertEquals(1_006_000L, w.mark(1_004_000, after = true))
        assertNull(w.mark(1_008_000, after = true))
        w.epoch()
        assertArrayEquals(all[2] + all[3] + all[4], read(w, 1_004_000))
    }

    @Test fun staysUnderItsSizeAndForgetsTheOldest() {
        val w = window(max = 5 * 4096L)
        repeat(60) { w.write(second(it), 0, 1880); now += 1_000 }
        assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 5 * 4096L)
        assertTrue(w.oldest > 1_000_000L)
        // what is left is whole from its first start on
        w.epoch()
        val got = read(w, w.oldest)
        assertEquals(0, got.size % 1880)
        assertEquals(59, got.last().toInt())
    }

    @Test fun readsUpToABreakOfTheStreamThenAfterIt() {
        val w = window()
        w.write(second(1), 0, 1880); now += 5_000
        w.epoch()
        w.write(second(2), 0, 1880)
        assertArrayEquals(second(1), read(w, 1_000_000))
        val next = w.mark(1_000_000, after = true)!!
        w.epoch()
        assertArrayEquals(second(2), read(w, next))
    }

    @Test fun aClosedWindowGivesNothing() {
        val w = window()
        w.write(second(1), 0, 1880)
        w.close()
        assertEquals(0L, w.oldest)
        assertNull(w.mark(1_000_000))
        assertFalse(w.write(second(2), 0, 1880))
        assertEquals(0, read(w, 1_000_000).size)
    }
}
