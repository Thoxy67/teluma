package com.thoxy.teluma

import com.thoxy.teluma.data.Xmltv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The set of longs the XMLTV parser spots repeated programmes with (Xmltv.duplicate). */
class LongSetTest {
    @Test fun addAndContainsAcrossGrowth() {
        val s = Xmltv.LongSet(4)
        val values = (1L..50_000L).map { it * 1_000_003L - 25_000L * 1_000_003L }   // negatives, zero, positives
        for (v in values) assertTrue("first add of $v", s.add(v))
        for (v in values) assertFalse("second add of $v", s.add(v))
        for (v in values) assertTrue(v in s)
        assertEquals(values.size, s.count)
        assertFalse(7L in s)
        assertFalse(Long.MIN_VALUE in s)
    }

    @Test fun reservedValueAndExtremes() {
        val s = Xmltv.LongSet()
        assertFalse(0L in s)
        assertTrue(s.add(0L))
        assertFalse(s.add(0L))
        assertTrue(0L in s)
        assertTrue(s.add(Long.MIN_VALUE)); assertTrue(s.add(Long.MAX_VALUE)); assertTrue(s.add(-1L))
        assertTrue(Long.MIN_VALUE in s && Long.MAX_VALUE in s && -1L in s)
        assertFalse(1L in s)
        assertEquals(4, s.count)
    }

    @Test fun collidingValuesStayApart() {
        // values that differ only in high bits, then only in low bits: the probing keeps every one
        val s = Xmltv.LongSet(2)
        for (i in 0 until 2000) { assertTrue(s.add(i.toLong() shl 40)); assertTrue(s.add((i.toLong() shl 40) + 1)) }
        for (i in 0 until 2000) { assertTrue((i.toLong() shl 40) in s); assertTrue(((i.toLong() shl 40) + 1) in s) }
        assertFalse((2000L shl 40) in s)
        assertEquals(4000, s.count)
    }
}
