package com.thoxy.teluma

import com.thoxy.teluma.data.Pin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinTest {
    @Test fun storedWithoutItsDigits() {
        val s = Pin.stored("4821")
        assertFalse("4821" == s)
        assertTrue(Pin.matches(s, "4821"))
        assertFalse(Pin.matches(s, "4822"))
        assertFalse(Pin.matches(s, ""))
        // the stored value itself is not a code
        assertFalse(Pin.matches(s, s))
    }

    @Test fun eachWithItsOwnSalt() = assertNotEquals(Pin.stored("0000"), Pin.stored("0000"))

    @Test fun onceIsEnough() {
        val s = Pin.stored("1234")
        assertEquals(s, Pin.stored(s))
        assertEquals("", Pin.stored(""))
    }

    /** a PIN set before it was hashed, or a damaged value */
    @Test fun olderAndBrokenValues() {
        assertTrue(Pin.matches("1234", "1234"))
        assertFalse(Pin.matches("1234", "4321"))
        assertFalse(Pin.matches("", ""))
        assertFalse(Pin.matches("pbkdf2:x", "1234"))
        assertFalse(Pin.matches("pbkdf2:many:AAAA:AAAA", "1234"))
    }
}
