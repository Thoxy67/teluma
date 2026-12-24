package com.thoxy.teluma

import com.thoxy.teluma.player.Retry
import com.thoxy.teluma.player.StallWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLHandshakeException

class RetryTest {
    /**
     * A one-connection panel answers 403 to the stream asked right after a zap while it still counts the one just left
     * (seen with mock_provider.py --lazy-close: the old code took it for a format the channel lacks and played the
     * channel as .m3u8 from then on). Only fresh streams of a scarce account, the first two attempts, before a picture.
     */
    @Test fun aRefusalRightAfterAZapIsAskedAgainInTheSameFormat() {
        assertTrue(Retry.zapRefusal(true, 403, 1, false, 800))
        assertTrue(Retry.zapRefusal(true, 458, 2, false, 4_000))
        assertFalse(Retry.zapRefusal(false, 403, 1, false, 800))   // an account with room: a real refusal
        assertFalse(Retry.zapRefusal(true, 404, 1, false, 800))    // gone: not about connections
        assertFalse(Retry.zapRefusal(true, 403, 3, false, 6_000))  // the quick attempts are used up
        assertFalse(Retry.zapRefusal(true, 403, 1, true, 800))     // it played already: refused later for another reason
        assertFalse(Retry.zapRefusal(true, 403, 1, false, 20_000)) // not right after it opened
        assertEquals(2, Retry.ZAP_MS.size)
        assertTrue(Retry.ZAP_MS.all { it < Retry.DEFAULT_MS + 1 })
    }

    @Test fun busyAccountsWaitLonger() {
        for (c in listOf(458, 509, 429)) {
            assertEquals(5_000L, Retry.delayMs(c, 1)); assertEquals(30_000L, Retry.delayMs(c, 5))
        }
        // refusals and network errors keep the reference's pace
        for (c in listOf(0, 403, 404, 500)) for (a in 1..5) assertEquals(3_000L, Retry.delayMs(c, a))
        assertEquals(5, Retry.ATTEMPTS)
    }

    @Test fun timeoutsAreTold() {
        // a panel at its connection limit that holds the request: no answer in time
        assertTrue(Retry.timeout(java.net.SocketTimeoutException("connect timed out")))
        assertTrue(Retry.timeout(java.io.IOException("wrapped", java.net.SocketTimeoutException("read timed out"))))
        assertFalse(Retry.timeout(java.io.IOException("connection reset")))
        assertFalse(Retry.timeout(null))
    }

    @Test fun certificateErrors() {
        assertTrue(Retry.isTls(IOException("open", SSLHandshakeException("expired"))))
        assertTrue(Retry.isTls(RuntimeException(IOException(CertPathValidatorException("self signed")))))
        assertFalse(Retry.isTls(IOException("reset")))
        assertFalse(Retry.isTls(null))
    }

    @Test fun frozenPicture() {
        val w = StallWatch(frozenMs = 10_000, loadingMs = 20_000)
        var t = 0L
        // playing normally
        for (i in 0 until 30) { assertFalse(w.tick(t, true, false, t)); t += 1000 }
        // position stops moving
        val pos = t
        var fired = -1L
        for (i in 0 until 15) { if (w.tick(t, true, false, pos)) { fired = t; break }; t += 1000 }
        assertEquals(pos + 10_000, fired)
    }

    @Test fun endlessLoading() {
        val w = StallWatch(frozenMs = 10_000, loadingMs = 20_000)
        var fired = -1L
        for (s in 0..30) if (w.tick(s * 1000L, true, true, 0)) { fired = s * 1000L; break }
        assertEquals(20_000L, fired)
    }

    @Test fun pausedOrShortBufferingIsNotAStall() {
        val w = StallWatch(frozenMs = 10_000, loadingMs = 20_000)
        for (s in 0..60) assertFalse(w.tick(s * 1000L, false, false, 5))
        for (s in 0..60) assertFalse(w.tick(s * 1000L, true, s % 10 < 5, s * 1000L))
    }
}

class StreamEndTest {
    @Test fun aLiveStreamThatKeepsEndingIsAskedLessAndLessThenLeft() {
        assertEquals(listOf(1_500L, 3_000L, 6_000L, 10_000L, 15_000L, 15_000L, 15_000L, 15_000L, null), (1..9).map { com.thoxy.teluma.player.Retry.endDelayMs(it, relay = false) })
        // a relay ends where the provider's stream started again: opened at once, but not for ever
        assertEquals(listOf(100L, 100L, 100L, 10_000L), (1..4).map { com.thoxy.teluma.player.Retry.endDelayMs(it, relay = true) })
        assertEquals(null, com.thoxy.teluma.player.Retry.endDelayMs(9, relay = true))
    }

    @Test fun aFilmCutFarFromItsEndIsNotWatched() {
        val h = 3_600_000L
        assertTrue(com.thoxy.teluma.player.Retry.cutShort(h, 2 * h))
        // the credits, an episode a minute short of its stated length, a length nobody gave
        assertFalse(com.thoxy.teluma.player.Retry.cutShort(2 * h - 300_000, 2 * h))
        assertFalse(com.thoxy.teluma.player.Retry.cutShort(1_150_000, 1_200_000))
        assertFalse(com.thoxy.teluma.player.Retry.cutShort(h, 0))
        // never started: an error of its own, not a cut
        assertFalse(com.thoxy.teluma.player.Retry.cutShort(0, h))
    }

    @Test fun onlyStreamsWithoutEndLoseTheirLength() {
        for (p in listOf("/live/u/p/12.ts", "/u/p/12", "/live/u/p/12.TS")) assertTrue(p, com.thoxy.teluma.player.endlessAddress(p))
        for (p in listOf("/24-7/film.mp4", "/a/film.mkv", "/live/index.m3u8", "/a/x.mpd")) assertFalse(p, com.thoxy.teluma.player.endlessAddress(p))
    }
}

class PinGateTest {
    @Test fun aLockedChannelIsAskedForOnce() {
        val asks = { locked: Boolean, admitted: Boolean, same: Boolean -> com.thoxy.teluma.player.Playback.needsPin(locked, admitted, same) }
        assertTrue(asks(true, false, false))
        assertFalse(asks(false, false, false))
        // let through already (a retry), or a seek in the archive of the channel on screen
        assertFalse(asks(true, true, false)); assertFalse(asks(true, false, true))
    }

    @Test fun theBlockEndsWhateverTheClockDoes() {
        assertEquals(12_000L, com.thoxy.teluma.ui.pinBlockLeft(112_000, 100_000))
        assertEquals(0L, com.thoxy.teluma.ui.pinBlockLeft(0, 100_000))
        // the clock was set back a year: thirty seconds at most
        assertEquals(30_000L, com.thoxy.teluma.ui.pinBlockLeft(100_000_000, 100_000))
    }
}

class GuideWindowTest {
    private val h = 3_600_000L

    @Test fun windowAroundTheMoment() {
        val at = 1_796_151_600_000L
        val (from, to) = com.thoxy.teluma.data.Epg.windowFor(at)
        assertEquals(at - 6 * h, from); assertEquals(at + 18 * h, to)
        // read again only near an edge
        assertTrue(com.thoxy.teluma.data.Epg.covers(from, to, at + 11 * h))
        assertFalse(com.thoxy.teluma.data.Epg.covers(from, to, at + 13 * h))
        assertFalse(com.thoxy.teluma.data.Epg.covers(from, to, at - 5 * h))
        // a whole guide covers everything
        assertTrue(com.thoxy.teluma.data.Epg.covers(Long.MIN_VALUE, Long.MAX_VALUE, 0))
        assertEquals(3_600_000L, com.thoxy.teluma.feature.SyncJob.periodMs(0))
        assertEquals(24 * h, com.thoxy.teluma.feature.SyncJob.periodMs(48))
    }
}
