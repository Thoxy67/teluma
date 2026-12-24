package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Join
import com.thoxy.teluma.feature.link.JoinKeys
import com.thoxy.teluma.feature.link.LinkCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Joining from the network: the joining device commits to its key before it sees the member's (LINK-02). */
class JoinTest {
    @Test fun aRevealThatDoesNotMatchItsCommitmentIsRefused() {
        val j = JoinKeys(); val nonce = LinkCrypto.randomBytes(16)
        val c = Join.commit(j.publicKey, nonce)
        assertTrue(Join.verify(c, j.publicKey, nonce))
        assertFalse(Join.verify(c, JoinKeys().publicKey, nonce))
        assertFalse(Join.verify(c, j.publicKey, LinkCrypto.randomBytes(16)))
    }

    @Test fun bothSidesShowTheSameDigitsOverBothKeys() {
        val j = JoinKeys(); val m = JoinKeys()
        val t = Join.transcript(j.publicKey, m.publicKey)
        val a = j.agree(m.publicKey, t); val b = m.agree(j.publicKey, t)
        assertEquals(a.first, b.first)
        assertTrue(a.second.contentEquals(b.second))
    }
}

class GuideLowsTest {
    @Test fun floorsFollowTheZone() {
        val h = 3_600_000L
        // 15:10 UTC is 20:40 at +5:30: the hour starts at 20:00 local, 14:30 UTC
        val t = 15 * h + 10 * 60_000L
        assertEquals(14 * h + 30 * 60_000L, com.thoxy.teluma.ui.GuideTime.floorHour(t, 5 * h + 30 * 60_000L))
        assertEquals(t - 10 * 60_000L, com.thoxy.teluma.ui.GuideTime.floor30(t, 0))
    }

    @Test fun gzipInsideGzip() {
        fun gz(b: ByteArray) = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
        val xml = "<tv></tv>".toByteArray()
        val got = com.thoxy.teluma.util.Unpack.open { java.io.ByteArrayInputStream(gz(gz(xml))) }.readBytes()
        assertEquals("<tv></tv>", String(got))
    }
}
