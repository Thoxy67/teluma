package com.thoxy.teluma

import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Prefs
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.feature.ChannelCheck
import com.thoxy.teluma.feature.ChannelCheck.Verdict
import com.thoxy.teluma.feature.Profiles
import com.thoxy.teluma.feature.SportProg
import com.thoxy.teluma.feature.TeamGames
import com.thoxy.teluma.ui.GoBack
import com.thoxy.teluma.ui.SettingsMenu
import com.thoxy.teluma.ui.match
import org.junit.Assert.*
import org.junit.Test

/** The checking of channels, the recording of games, "Go back to…", the search of the settings and the profiles, without Android. */
class LittleHelpsTest {
    private val min = 60_000L
    private val now = 1_800_000_000_000L

    @Test fun whatAChannelSends() {
        fun v(s: String) = s.toByteArray().let { ChannelCheck.verdict(it, it.size) }
        assertEquals(Verdict.OK, ByteArray(1880) { if (it % 188 == 0) 0x47 else 0 }.let { ChannelCheck.verdict(it, it.size) })
        assertEquals(Verdict.OK, v("#EXTM3U\n#EXTINF:4,\nseg1.ts\n"))
        assertEquals(Verdict.DEAD, v("#EXTM3U\n#EXT-X-VERSION:3\n"))
        assertEquals(Verdict.DEAD, v("<!DOCTYPE html><html>expired</html>")); assertEquals(Verdict.DEAD, v(""))
        // the account's refusals say nothing of the channel
        for (c in listOf(401, 403, 429, 458, 461)) assertEquals(Verdict.UNKNOWN, ChannelCheck.verdict(c))
        for (c in listOf(404, 410, 500, 503)) assertEquals(Verdict.DEAD, ChannelCheck.verdict(c))
    }

    private fun ch(key: String) = com.thoxy.teluma.data.Channel(1, 1, key, null, "Sport", "http://a/$key", "", null, 0, null, null, key, null).also { it.pl = 1 }
    private fun game(title: String, start: Long, ch: String = "c1", mine: Boolean = true, matchup: Boolean = true) =
        SportProg(Program(start, start + 120 * min, title), listOf(ch(ch)), "football", null, mine, matchup)
    private fun rec(id: Long, title: String, start: Long, ch: String = "c1", rule: Long = TeamGames.RULE, state: Int = Db.Recording.SCHEDULED) =
        Db.Recording(id, 1, ch, ch, title, start, start + 120 * min, "", null, state, 0, rule = rule)

    @Test fun gamesAreRecordedOnce() {
        val g = game("PSG - Lens", now + 60 * min)
        val p = TeamGames.plan(listOf(g, game("PSG - Lens", now + 65 * min, "c2"), game("Nice - Brest", now + 60 * min, mine = false), game("PSG : le mag", now + 90 * min, matchup = false),
            game("PSG - Lyon", now - 5 * min)), emptyList(), emptySet(), now, 0)
        assertEquals(listOf("PSG - Lens"), p.add.map { it.p.title }); assertTrue(p.drop.isEmpty())
        // planned already, by hand too, or with minutes added before
        assertTrue(TeamGames.plan(listOf(g), listOf(rec(1, "PSG - Lens", now + 60 * min)), emptySet(), now, 0).add.isEmpty())
        assertTrue(TeamGames.plan(listOf(g), listOf(rec(1, "PSG - Lens", now + 50 * min, rule = 0)), emptySet(), now, 10 * min).add.isEmpty())
        // cancelled by the user
        assertTrue(TeamGames.plan(listOf(g), emptyList(), setOf(TeamGames.mark("PSG - Lens", now + 60 * min)), now, 0).add.isEmpty())
    }

    @Test fun aGameThatMovedIsPlannedAtItsNewHour() {
        val p = TeamGames.plan(listOf(game("PSG - Lens", now + 200 * min)), listOf(rec(7, "PSG - Lens", now + 60 * min), rec(8, "PSG - Lens", now + 60 * min, rule = 0)), emptySet(), now, 0)
        assertEquals(listOf(7L), p.drop.map { it.id }); assertEquals(1, p.add.size)
        // the guide no longer has it at all: what was planned stays
        assertTrue(TeamGames.plan(listOf(game("PSG - Lyon", now + 300 * min)), listOf(rec(7, "PSG - Lens", now + 60 * min)), emptySet(), now, 0).drop.isEmpty())
    }

    @Test fun anHourOfTheArchiveWithoutAGuide() {
        val p = GoBack.blank("One", now + 12_345)
        assertEquals(now, p.start); assertEquals(120 * min, p.stop - p.start); assertTrue(p.title.startsWith("One"))
    }

    @Test fun settingsAreFoundByTheirWords() {
        fun h(l: String, path: String, v: String? = null) = SettingsMenu.Hit(l, v, path, 0) {}
        val all = listOf(h("Décalage du son", "Lecteur"), h("Taille du texte", "Apparence"), h("Langue des sous-titres", "Lecteur"), h("Son plus fort", "Lecteur"), h("Tampon", "Lecteur", "1,5 s"))
        assertEquals(listOf("Son plus fort", "Décalage du son"), match(all, "SON").map { it.label })
        assertEquals(listOf("Décalage du son"), match(all, "decalage").map { it.label })
        assertEquals(listOf("Langue des sous-titres"), match(all, "titres langue").map { it.label })
        assertEquals(listOf("Taille du texte"), match(all, "texte apparence").map { it.label })
        assertTrue(match(all, " ").isEmpty()); assertTrue(match(all, "zzz").isEmpty())
    }

    @Test fun profilesAndWhatIsTheirs() {
        assertEquals(listOf("Main"), Profiles.decode(null, "Main").map { it.name }); assertEquals(listOf("Main"), Profiles.decode("{oops", "Main").map { it.name })
        val l = listOf(Profiles.Profile(0, "Me"), Profiles.Profile(3, "Kids \"A\"", true))
        assertEquals(listOf("0Mefalse", "3Kids \"A\"true"), Profiles.decode(Profiles.encode(l), "Main").map { "${it.id}${it.name}${it.pin}" })
        for (k in listOf("vhist0_4", "ap_wt_4", "ap_neweps|4|s:1", "search_list")) assertTrue(k, Profiles.own("teluma", k))
        for (k in listOf("ap_profile", "ap_profiles", "pl_enabled", "conn_user_4", "ap_trakt")) assertFalse(k, Profiles.own("teluma", k))
        assertTrue(Profiles.own(Prefs.ZAP, "history_4")); assertTrue(Profiles.own(Prefs.ZAP, "last_channel"))
        assertEquals(4L, Profiles.playlistOf("vhist0_4")); assertEquals(0L, Profiles.playlistOf("last_channel")); assertEquals(0L, Profiles.playlistOf("search_list"))
        assertEquals(listOf("i5", "l5", "btrue", "s"), listOf<Any>(5, 5L, true, "").map { Profiles.typed(it) })
    }
}
