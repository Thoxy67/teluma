package com.thoxy.teluma

import android.view.KeyEvent
import com.thoxy.teluma.util.Rtl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The right-to-left interface (util/Rtl.kt): places, keys, and the rules its views keep. */
class RtlTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    // ---- places

    @Test fun aPlaceIsCountedFromTheOtherSide() {
        // what ends 300 px from the start of a screen of 1920 has its left edge at 1620
        assertEquals(1620, Rtl.mirror(300, 1920, rtl = true))
        assertEquals(0, Rtl.mirror(1920, 1920, rtl = true))
        assertEquals(1920f, Rtl.mirror(0f, 1920f, rtl = true), 0f)
        assertEquals(959.5f, Rtl.mirror(960.5f, 1920f, rtl = true), 0f)
    }

    @Test fun mirroringTwiceGivesThePlaceBack() {
        for (x in listOf(-40, 0, 1, 959, 960, 1920, 2100)) {
            assertEquals(x, Rtl.mirror(Rtl.mirror(x, 1920, rtl = true), 1920, rtl = true))
            assertEquals(x + 0.5f, Rtl.mirror(Rtl.mirror(x + 0.5f, 1920f, rtl = true), 1920f, rtl = true), 0f)
        }
    }

    @Test fun theOtherLanguagesKeepTheirPlaces() {
        assertFalse(Rtl.on)
        assertEquals(1, Rtl.sign)
        assertEquals(300, Rtl.mirror(300, 1920))
        assertEquals(300f, Rtl.mirror(300f, 1920f), 0f)
    }

    // ---- keys

    @Test fun leftAndRightChangePlaces() {
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, Rtl.key(KeyEvent.KEYCODE_DPAD_LEFT, rtl = true))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, Rtl.key(KeyEvent.KEYCODE_DPAD_RIGHT, rtl = true))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, Rtl.key(KeyEvent.KEYCODE_DPAD_LEFT, rtl = false))
    }

    @Test fun theOtherKeysStay() {
        for (k in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_CHANNEL_UP))
            assertEquals(k, Rtl.key(k, rtl = true))
    }

    // ---- texts

    @Test fun timesWithoutLettersTakeTheDirectionOfTheInterface() {
        assertTrue(Rtl.isSpan("20:00 \u2014 21:00"))
        assertTrue(Rtl.isSpan("20:00\u201321:00"))
        assertEquals("\u200F20:00 \u2014 21:00", Rtl.words("20:00 \u2014 21:00").toString())
        // a letter says the direction by itself; a lone time and a date have one part only
        for (t in listOf("", "20:00", "2026-12-24", "20:00 \u2014 21:00 News", "\u2014", "France 2"))
            assertEquals(t, Rtl.words(t).toString())
    }

    // ---- the rules

    @Test fun onlyTheTranslatedRightToLeftLanguagesAreMirrored() {
        val mirrored = File(main, "res").listFiles { d -> d.name.startsWith("values") && File(d, "bools.xml").isFile }!!
            .filter { Regex("name=\"rtl\">\\s*true").containsMatchIn(File(it, "bools.xml").readText()) }.map { it.name }.toSet()
        assertEquals(setOf("values-ar", "values-iw"), mirrored)
    }

    /**
     * A mirrored view writes and shows pictures through the helpers of Rtl.kt, else they come out reversed in Arabic
     * and Hebrew, which nobody testing in another language would see. Listed: the files whose views are not mirrored.
     */
    @Test fun nothingIsDrawnReversed() {
        // TouchFeel.kt: the glow at the end of a list, the same both ways
        val plain = setOf("SubtitleLayer.kt", "LogoAnim.kt", "Logo.kt", "Parental.kt", "Dialogs.kt", "RemoteScreen.kt", "TouchFeel.kt")
        val raw = Regex("\\.draw(Text|Bitmap)\\(|\\.draw\\((c|canvas)\\)")
        val found = File(main, "java/com/thoxy/teluma/ui").walkTopDown().filter { it.extension == "kt" && it.name !in plain }
            .flatMap { f -> f.readLines().withIndex().filter { raw.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}" } }.toList()
        assertEquals("use textAt, line, picture or drawUpright (util/Rtl.kt)", emptyList<String>(), found)
    }
}
