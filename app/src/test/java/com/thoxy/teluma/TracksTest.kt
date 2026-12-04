package com.thoxy.teluma

import com.thoxy.teluma.player.Codecs
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Languages
import com.thoxy.teluma.player.Track
import com.thoxy.teluma.player.TrackChoice
import com.thoxy.teluma.player.TrackRules
import com.thoxy.teluma.ui.TrackLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TracksTest {
    private val A = Engine.TRACK_AUDIO
    private val S = Engine.TRACK_TEXT
    private fun a(id: String, lang: String?, codec: String = "aac", ch: Int = 2, flags: Int = 0, sel: Boolean = false) =
        Track(id, A, lang, null, codec, ch, 0, 0, 0, flags, sel)
    private fun s(id: String, lang: String?, codec: String = "dvbsub", flags: Int = 0, sel: Boolean = false, title: String? = null) =
        Track(id, S, lang, title, codec, 0, 0, 0, 0, flags, sel)

    @Test fun languageCodes() {
        assertEquals("fr", Languages.normalize("fra"))
        assertEquals("fr", Languages.normalize("fre"))
        assertEquals("fr", Languages.normalize("fr-FR"))
        assertEquals("de", Languages.normalize("ger"))
        assertEquals("de", Languages.normalize("DEU"))
        assertEquals("en", Languages.normalize("eng"))
        assertEquals("nl", Languages.normalize("dut"))
        assertNull(Languages.normalize("und"))
        assertNull(Languages.normalize("qaa"))
        assertNull(Languages.normalize(""))
        assertNull(Languages.normalize(null))
        assertEquals("Français", Languages.displayName("fra", Locale.FRENCH))
        assertEquals("Anglais", Languages.displayName("eng", Locale.FRENCH))
        assertEquals("German", Languages.displayName("ger", Locale.ENGLISH))
        assertNull(Languages.displayName("und", Locale.FRENCH))
    }

    @Test fun codecs() {
        assertEquals("ac3", Codecs.ofMime("audio/ac3"))
        assertEquals("aac", Codecs.ofMime("audio/mp4a-latm"))
        assertEquals("dvbsub", Codecs.ofMime("application/dvbsubs"))
        assertEquals("cea608", Codecs.ofMime("application/cea-608"))
        assertEquals("dvbsub", Codecs.ofFfmpeg("dvb_subtitle"))
        assertEquals("cea608", Codecs.ofFfmpeg("eia_608"))
        assertEquals("tx3g", Codecs.ofFfmpeg("mov_text"))
        assertEquals("ac3", Codecs.ofFfmpeg("ac3"))
    }

    @Test fun choiceRoundTrip() {
        val tracks = listOf(a("0:0", "fra"), a("1:0", "eng", "ac3", 6), a("2:0", "deu", ch = 1))
        val c = TrackChoice.of(tracks, tracks[1])
        assertEquals(c, TrackChoice.decode(c.encode()))
        assertEquals(TrackChoice.OFF, TrackChoice.decode("off"))
        assertNull(TrackChoice.decode(""))
        assertNull(TrackChoice.decode("garbage"))
    }

    @Test fun choiceFollowsTheTrackAcrossEngines() {
        // ExoPlayer ids, then the same stream in mpv (other ids, 3-letter vs 2-letter codes)
        val exo = listOf(a("0:0", "fra"), a("1:0", "eng", "ac3", 6), a("2:0", "deu", ch = 1))
        val mpv = listOf(a("1", "fr"), a("2", "en", "ac3", 6), a("3", "de", ch = 1))
        assertEquals("2", TrackChoice.of(exo, exo[1]).match(mpv)?.id)
        // the order changed: the language wins over the place
        val moved = listOf(a("1", "eng", "ac3", 6), a("2", "fra"), a("3", "deu", ch = 1))
        assertEquals("2", TrackChoice.of(exo, exo[0]).match(moved)?.id)
        // two tracks of one language: the kind of sound decides
        val two = listOf(a("1", "eng"), a("2", "eng", "ac3", 6))
        assertEquals("2", TrackChoice(false, "en", "ac3", 6, 0).match(two)?.id)
        // a language that is not there: no match
        assertNull(TrackChoice(false, "it", "aac", 2, 0).match(mpv))
        // no language at all: by place
        val none = listOf(a("1", null), a("2", null, ch = 1))
        assertEquals("8", TrackChoice.of(none, none[1]).match(listOf(a("7", null), a("8", null, ch = 1)))?.id)
    }

    @Test fun audioRules() {
        val t = listOf(a("1", "eng", "ac3", 6), a("2", "fra"), a("3", "deu", ch = 1))
        // nothing chosen: the device language
        assertEquals("2", TrackRules.audio(t, null, listOf("fr"), false)?.id)
        assertEquals("3", TrackRules.audio(t, null, listOf("de", "fr"), false)?.id)
        // chosen before
        assertEquals("1", TrackRules.audio(t, TrackChoice(false, "en", "ac3", 6, 0), listOf("fr"), false)?.id)
        // surround preferred within the language
        val fr = listOf(a("1", "fra"), a("2", "fra", "ac3", 6), a("3", "eng", "eac3", 6))
        assertEquals("2", TrackRules.audio(fr, null, listOf("fr"), true)?.id)
        assertEquals("1", TrackRules.audio(fr, null, listOf("fr"), false)?.id)
        // the default track of the stream comes before the device language (HLS DEFAULT=YES)
        val hls = listOf(a("1", "fr", flags = Track.DEFAULT), a("2", "en"))
        assertEquals("1", TrackRules.audio(hls, null, listOf("en"), false)?.id)
        // no language known: the default track, else the first
        val nolang = listOf(a("1", null), a("2", null, flags = Track.DEFAULT))
        assertEquals("2", TrackRules.audio(nolang, null, listOf("fr"), false)?.id)
        // a single track: nothing to do
        assertNull(TrackRules.audio(listOf(a("1", "eng")), null, listOf("fr"), false))
        // commentary is not picked by default
        val comm = listOf(a("1", "fra", flags = Track.COMMENTARY), a("2", "fra"))
        assertEquals("2", TrackRules.audio(comm, null, listOf("fr"), false)?.id)
    }

    @Test fun textRules() {
        val t = listOf(s("1", "fra"), s("2", "eng"), s("9", null, "cea608", Track.SDH))
        // off by default
        assertNull(TrackRules.text(t, null, false, listOf("fr"), "fr"))
        // "all channels": the closed captions of the picture first (the reference picks them over a track of the
        // device language), else the device language
        assertEquals("9", TrackRules.text(t, null, true, listOf("en", "fr"), "fr")?.id)
        val noCc = t.take(2)
        assertEquals("1", TrackRules.text(noCc, null, true, listOf("fr"), "fr")?.id)
        assertEquals("2", TrackRules.text(noCc, null, true, listOf("en", "fr"), "fr")?.id)
        // chosen for this channel
        assertEquals("2", TrackRules.text(t, TrackChoice(false, "en", "dvbsub", 0, 1), false, listOf("fr"), "fr")?.id)
        assertEquals("9", TrackRules.text(t, TrackChoice.of(t, t[2]), false, listOf("fr"), "fr")?.id)
        // switched off on this channel even with "all channels"
        assertNull(TrackRules.text(t, TrackChoice.OFF, true, listOf("fr"), "fr"))
        // only closed captions: "all channels" shows them
        val cc = listOf(s("9", null, "cea608", Track.SDH))
        assertEquals("9", TrackRules.text(cc, null, true, listOf("fr"), "fr")?.id)
        // forced subtitles of the language playing are shown even when subtitles are off
        val forced = listOf(s("1", "fra", "subrip"), s("2", "eng", "ass"), s("3", "deu", "subrip", Track.FORCED))
        assertEquals("3", TrackRules.text(forced, null, false, listOf("fr"), "de")?.id)
        assertNull(TrackRules.text(forced, null, false, listOf("fr"), "fr"))
        // "all channels" does not pick the forced one
        assertEquals("1", TrackRules.text(forced, null, true, listOf("it"), "de")?.id)
    }

    @Test fun startLanguages() {
        assertEquals(listOf("en"), TrackRules.audioLanguages(TrackChoice(false, "en")))
        assertTrue(TrackRules.audioLanguages(null).isEmpty())
        assertTrue(TrackRules.textLanguages(null, false, listOf("fr")).isEmpty())
        assertTrue(TrackRules.textLanguages(TrackChoice.OFF, true, listOf("fr")).isEmpty())
        assertEquals(listOf("fr"), TrackRules.textLanguages(null, true, listOf("fr")))
        assertEquals(listOf("de", "fr"), TrackRules.textLanguages(TrackChoice(false, "de"), false, listOf("fr")))
    }

    private val fr = TrackLabels(object : TrackLabels.Words {
        override val mono = "Mono"; override val stereo = "Stéréo"; override val surround = "Son surround"
        override val surround51 = "Son surround 5.1"; override val surround71 = "Son surround 7.1"
        override val alternate = "Piste alternative"; override val supplementary = "Piste supplémentaire"
        override val commentary = "Commentaires"; override val cc = "Sous-titres"; override val unknown = "Non précisé"
        override fun join(a: String, b: String) = "$a, $b"
        override fun mbps(v: Float) = "%.2f Mbit/s".format(Locale.FRENCH, v)
        override fun size(w: Int, h: Int) = "$w × $h"
        override fun numbered(n: Int) = "Sous-titres $n"
    }, Locale.FRENCH)

    @Test fun labels() {
        assertEquals("Mono", fr.label(a("1", null, ch = 1), 0))
        assertEquals("Français, Stéréo", fr.label(a("1", "fra"), 0))
        assertEquals("Anglais, Son surround 5.1", fr.label(a("1", "eng", "ac3", 6), 0))
        assertEquals("Allemand, Commentaires, Stéréo", fr.label(a("1", "deu", flags = Track.COMMENTARY), 0))
        assertEquals("Non précisé", fr.label(a("1", null, ch = 0), 0))
        assertEquals("Français", fr.label(s("1", "fra"), 0))
        // the reference's menu bar: every comma-separated part on its own line, the decimal comma too
        assertEquals("Anglais\nSon surround 5.1\n0\n38 Mbit/s", fr.menuLabel(Track("1", A, "eng", null, "ac3", 6, 384_000), 0))
        assertEquals("Mono\n0\n07 Mbit/s", fr.menuLabel(Track("1", A, null, null, "aac", 1, 70_000), 0))
        assertEquals("Stéréo", fr.menuLabel(a("1", null), 0))
        assertEquals("1280 × 720, 2,50 Mbit/s", fr.menuLabel(Track("v", Engine.TRACK_VIDEO, width = 1280, height = 720, bitrate = 2_500_000), 0))
        assertEquals("1280 × 720", fr.menuLabel(Track("v", Engine.TRACK_VIDEO, width = 1280, height = 720), 0))
        assertEquals("Sous-titres 1", fr.label(s("9", null, "cea608", Track.SDH), 0))
        assertEquals("Sous-titres 3", fr.label(s("9", "und", "cea608", Track.SDH), 2))
        assertEquals("Forced", fr.label(s("3", null, "subrip", title = "Forced"), 0))
        assertEquals("1280 × 720", fr.label(Track("v", Engine.TRACK_VIDEO, width = 1280, height = 720), 0))
        assertEquals("1280 × 720, 2,50 Mbit/s", fr.label(Track("v", Engine.TRACK_VIDEO, width = 1280, height = 720, bitrate = 2_500_000), 0))
    }
}
