package com.thoxy.teluma

import com.thoxy.teluma.player.CAP_FLOOR_US
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Fault
import com.thoxy.teluma.player.FrameWatch
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.Recovery
import com.thoxy.teluma.player.Recovery.Step
import com.thoxy.teluma.player.Retry
import com.thoxy.teluma.player.ShortEnd
import com.thoxy.teluma.player.Track
import com.thoxy.teluma.player.loadCapped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is done when a stream fails, gets stuck or ends too soon, with a player and a clock that are not real. */
class RecoveryTest {
    private class FakeEngine : Engine {
        override val view: android.view.View get() = throw UnsupportedOperationException()
        override var listener: Engine.Listener? = null
        override val name = "fake"
        override fun play(url: String, opts: com.thoxy.teluma.data.StreamOpts?, startMs: Long) {}
        override fun stop() {}
        override fun pause() { isPlaying = false }
        override fun resume() { isPlaying = true }
        override var isPlaying = true
        override fun seekTo(ms: Long) { position = ms }
        override var position = 0L
        override var duration = 0L
        override fun tracks(type: Int) = emptyList<Track>()
        override fun selectTrack(type: Int, id: String?) {}
        override fun prefer(audio: List<String>, text: List<String>) {}
        override val drawsSubtitles = false
        override fun info() = ""
        override fun badges() = emptyList<String>()
        override var volume = 1f
        override val frameRate = 25f
        override var lastHttpCode = 0
        override var scarce = false
        override var frozenMs = 0L
        override var pictureMs = -1L
        override var aheadMs = 0L
        override fun setAudioDelay(ms: Int) = true
        override fun release() {}
    }

    private var now = 100_000L
    private var offline = false
    private val e = FakeEngine()
    private val r = Recovery({ now }, { offline })

    private fun fail(kind: Int = Playing.LIVE, format: Boolean = false, mpv: Boolean = false) = r.failed(kind, "io", format, e, canMpv = mpv, archives = false)
    private fun live() = r.opened("live", new = true, again = false)
    private fun film(minutes: Int = 100) { r.opened("film", new = true, again = false); e.duration = minutes * 60_000L }

    @Test fun liveIsTriedFiveTimesThenElsewhere() {
        live()
        repeat(Retry.ATTEMPTS) { assertEquals(Step.RetryLive(Retry.DEFAULT_MS, false), fail()); assertEquals(it + 1, r.attempt) }
        assertEquals(Step.OtherSource, fail())
        assertTrue(r.gaveUp)
        // asked again by hand: from the start
        r.opened("live", new = false, again = true)
        assertEquals(0, r.attempt)
    }

    @Test fun aPictureForgetsTheAttempts() {
        live(); fail(); fail()
        r.picture()
        assertEquals(0, r.attempt)
    }

    @Test fun waitingForTheNetworkUsesNoAttempt() {
        live(); offline = true
        repeat(20) { assertEquals(Step.RetryLive(Retry.DEFAULT_MS, true), fail()) }
        assertEquals(1, r.attempt)
        film()
        repeat(20) { assertTrue((fail(Playing.VOD) as Step.RetryVod).waits) }
        offline = false
        assertFalse((fail(Playing.VOD) as Step.RetryVod).waits)
    }

    @Test fun aRefusalJustAfterAZapIsAskedAgainSoon() {
        live(); e.scarce = true; e.lastHttpCode = 403
        assertEquals(Step.RetryLive(Retry.ZAP_MS[0], false), fail())
        assertTrue(r.zapRefused)
        r.picture()
        assertEquals(Step.RetryLive(Retry.DEFAULT_MS, false), fail())
        assertFalse(r.zapRefused)
    }

    @Test fun aFormatGoesToMpvFirst() {
        live()
        assertEquals(Step.Mpv, fail(format = true, mpv = true))
        assertEquals(0, r.attempt)
    }

    @Test fun aFilmGoesOnWhereItWasThenGivesUp() {
        film(); e.position = 600_000
        repeat(Retry.VOD_ATTEMPTS) {
            assertTrue(fail(Playing.VOD) is Step.RetryVod)
            assertEquals(600_000L, r.vodAt)
            r.retrying("film"); r.opened("film", new = true, again = false)
        }
        assertEquals(Step.GiveUp, fail(Playing.VOD))
    }

    @Test fun aFilmThatPlaysOnHasItsAttemptsBack() {
        film(); e.position = 600_000
        repeat(6) {
            assertTrue(fail(Playing.VOD) is Step.RetryVod)
            r.retrying("film"); r.opened("film", new = true, again = false)
            repeat(25) { now += 1_000; e.position += 1_000; assertNull(r.tick(Playing.VOD, e, buffering = false, failed = false)) }
        }
    }

    @Test fun aCutFilmIsOpenedAgainButNotTwiceAtTheSamePlace() {
        film(); r.tick(Playing.VOD, e, buffering = false, failed = false)
        e.position = 1_800_000
        assertTrue(r.ended(Playing.VOD, e, false) is Step.RetryVod)
        assertEquals(1_800_000L, r.vodAt)
        r.retrying("film"); r.opened("film", new = true, again = false)
        assertEquals("that is where the file ends", Step.Over, r.ended(Playing.VOD, e, false))
    }

    @Test fun aFilmAtItsEndIsOver() {
        film(); r.tick(Playing.VOD, e, buffering = false, failed = false)
        e.position = 99 * 60_000L
        assertEquals(Step.Over, r.ended(Playing.VOD, e, false))
    }

    @Test fun theLengthKnownAtTheStartTellsACutFile() {
        film(); r.tick(Playing.VOD, e, buffering = false, failed = false)
        // the end of the data met, the engine takes it as the length
        e.position = 1_800_000; e.duration = 1_800_000
        assertTrue(r.ended(Playing.VOD, e, false) is Step.RetryVod)
    }

    @Test fun aClockRunningOnAStillPictureIsACut() {
        film(); r.tick(Playing.VOD, e, buffering = false, failed = false)
        e.position = 2_000_000; e.pictureMs = 1_800_000; e.frozenMs = Recovery.FROZEN_MS
        val s = r.tick(Playing.VOD, e, buffering = false, failed = false)
        assertTrue(s?.film is Step.RetryVod)
        assertEquals(1_800_000L, r.vodAt)
    }

    private fun tickLive(): Recovery.Stuck? { now += 1_000; e.position += 1_000; return r.tick(Playing.LIVE, e, buffering = false, failed = false) }

    @Test fun aFrozenLivePictureIsOpenedAgainThenGivenToMpvThenLeftAlone() {
        live()
        assertNull(tickLive())
        e.frozenMs = Recovery.FROZEN_MS
        assertFalse(tickLive()!!.format)
        assertTrue(tickLive()!!.format)
        repeat(Recovery.FREEZES - 2) { assertTrue(tickLive() != null) }
        repeat(50) { assertNull(tickLive()) }
    }

    @Test fun loadingWithEnoughReadIsTheEnginesFault() {
        live(); e.aheadMs = Recovery.STUCK_AHEAD_MS
        var s: Recovery.Stuck? = null
        repeat(30) { now += 1_000; if (s == null) s = r.tick(Playing.LIVE, e, buffering = true, failed = false) }
        assertTrue(s!!.format)
    }

    @Test fun aLiveStreamThatKeepsEndingIsLeft() {
        live()
        repeat(Retry.ENDS) { assertTrue(r.ended(Playing.LIVE, e, false) is Step.Reopen) }
        assertEquals(Step.OtherSource, r.ended(Playing.LIVE, e, false))
    }

    // ---- what it is told by

    @Test fun aBodyShortOfItsLengthIsACutOnce() {
        val s = ShortEnd()
        assertFalse("a few bytes", s.cut(9_990_000, 10_000_000))
        assertTrue(s.cut(4_000_000, 10_000_000))
        assertFalse("again at the same place: the file is so", s.cut(4_000_100, 10_000_000))
        assertTrue(s.cut(6_000_000, 10_000_000))
    }

    @Test fun picturesDroppedOneAfterTheOtherAreAFrozenPicture() {
        val w = FrameWatch()
        var t = 0L; var dropped = 0L
        repeat(10) { t += 1_000; assertEquals(0L, w.look(t, t, 25.0, dropped)) }
        repeat(10) { t += 1_000; dropped += 25; w.look(t, t, 25.0, dropped) }
        assertEquals(10_000L, w.look(t, t, 25.0, dropped))
        t += 1_000
        assertEquals("a picture came", 0L, w.look(t, t, 25.0, dropped + 10))
        t += 1_000
        assertEquals("no rate known", 0L, w.look(t, t, 0.0, dropped + 35))
    }

    @Test fun theMemoryCapNeverStarvesPlayback() {
        assertFalse(loadCapped(50, 100, 10_000_000))
        assertTrue(loadCapped(100, 100, CAP_FLOOR_US))
        assertFalse(loadCapped(500, 100, CAP_FLOOR_US - 1))
    }

    @Test fun errorsHaveWords() {
        assertEquals(Fault.TIMEOUT, Fault.of("io network connection timeout"))
        assertEquals(Fault.NETWORK, Fault.of("io network connection failed — Source error"))
        assertEquals(Fault.FORMAT, Fault.of("parsing container unsupported"))
        assertEquals(Fault.DECODER, Fault.of("decoder init failed"))
        assertEquals(Fault.DRM, Fault.of("drm license acquisition failed"))
        assertEquals(Fault.ENDED, Fault.of("live stream ended"))
        assertNull(Fault.of("Le portail refuse ce compte"))
    }
}
