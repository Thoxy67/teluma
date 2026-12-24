package com.thoxy.teluma

import com.thoxy.teluma.ui.PlayerNews
import com.thoxy.teluma.ui.barShare
import com.thoxy.teluma.ui.spoken
import com.thoxy.teluma.ui.timeUnits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a screen reader is told (ui/Spoken.kt). */
class SpokenTest {
    @Test fun wordsWithoutHolesNorRepeats() {
        assertEquals("News, 20:00", spoken("News", null, "", "  ", "20:00"))
        assertEquals("News", spoken(" News ", "News"))
        assertEquals("", spoken(null, ""))
    }

    @Test fun timeInUnits() {
        assertEquals(listOf('h' to 1, 'm' to 12, 's' to 5), timeUnits(4_325_000))
        // what is 0 is not said, unless there is nothing else
        assertEquals(listOf('h' to 2), timeUnits(7_200_000))
        assertEquals(listOf('m' to 1), timeUnits(60_999))
        assertEquals(listOf('s' to 0), timeUnits(0))
        assertEquals(listOf('s' to 0), timeUnits(-5_000))
    }

    @Test fun placeOnABar() {
        assertEquals(0.5f, barShare(30, 60), 0f)
        assertEquals(1f, barShare(90, 60), 0f)
        assertEquals(0f, barShare(-10, 60), 0f)
        // a live stream has no length
        assertEquals(0f, barShare(30, 0), 0f)
    }

    @Test fun anItemIsToldOnce() {
        val n = PlayerNews()
        assertTrue(n.item("a"))
        assertFalse(n.item("a"))
        assertTrue(n.item("b"))
        assertFalse(n.item(null))
        assertTrue(n.item("b"))
    }

    @Test fun anErrorIsToldWhenItComesAndWhenItIsGivenUp() {
        val n = PlayerNews()
        n.item("a")
        assertTrue(n.error(false))
        assertFalse(n.error(false))
        assertTrue(n.error(true))
        assertFalse(n.error(true))
        assertFalse(n.error(false))
        // it played in between, or another channel came: a new error
        n.plays()
        assertTrue(n.error(false))
        n.item("b")
        assertTrue(n.error(true))
    }
}
