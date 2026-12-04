package com.thoxy.teluma

import com.thoxy.teluma.data.Connections.Ledger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionsTest {
    @Test fun countsPerPlaylist() {
        val l = Ledger()
        l.hold("mv:1", 1); l.hold("mv:2", 1); l.hold("rec:9", 2)
        assertEquals(2, l.count(1))
        assertEquals(1, l.count(2))
        assertEquals(0, l.count(3))
        assertEquals(1, l.count(1, except = "mv:1"))
        l.release("mv:1")
        assertEquals(1, l.count(1))
        l.release("unknown")
        assertEquals(1, l.count(1))
    }

    @Test fun limitOfTwo() {
        val l = Ledger()
        assertTrue(l.allows(2, 1, "mv:1")); l.hold("mv:1", 1)
        assertTrue(l.allows(2, 1, "mv:2")); l.hold("mv:2", 1)
        // a third screen of the same account: refused
        assertFalse(l.allows(2, 1, "mv:3"))
        // the same account's screen changing its channel keeps its own stream
        assertTrue(l.allows(2, 1, "mv:2"))
        // another account has its own count
        assertTrue(l.allows(2, 7, "mv:3"))
        // a recording of the same account, with the main player on it counted aside
        l.release("mv:2")
        assertTrue(l.allows(2, 1, "rec:5"))
        assertFalse(l.allows(2, 1, "rec:5", extra = 1))
    }

    @Test fun moveToAnotherPlaylist() {
        val l = Ledger()
        l.hold("mv:1", 1)
        l.hold("mv:1", 2) // the screen now plays a channel of playlist 2
        assertEquals(0, l.count(1))
        assertEquals(1, l.count(2))
    }

    @Test fun noLimit() {
        val l = Ledger()
        repeat(20) { l.hold("mv:$it", 1) }
        assertTrue(l.allows(0, 1, "mv:new"))
        assertTrue(l.allows(-1, 1, "mv:new"))
        assertFalse(l.allows(20, 1, "mv:new"))
        assertTrue(l.allows(21, 1, "mv:new"))
    }
}
