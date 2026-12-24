package com.thoxy.teluma

import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Refile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is kept of films and channels follows its playlist, its login and its key. */
class RefileTest {
    private fun xt(id: Long, url: String, user: String, pass: String) = Playlist(id, "P$id", Playlist.TYPE_XTREAM, url, user, pass, "", "", 0, 0, "")
    private fun m3u(id: Long, url: String) = Playlist(id, "P$id", Playlist.TYPE_M3U, url, "", "", "", "", 0, 0, "")

    @Test fun rowsGoToThePlaylistTheyComeFrom() {
        val a = xt(1, "http://a", "u", "p"); val b = xt(2, "http://b", "v", "q")
        val pls = listOf(a, b)
        assertEquals(setOf(2L), Refile.byAddress("http://b/movie/v/q/9.mkv", pls))
        assertEquals(2L, Refile.owner(1, setOf(2L), pls))
        // its own playlist has it too, none has it, or several others: it stays
        assertEquals(1L, Refile.owner(1, setOf(1L, 2L), pls))
        assertEquals(1L, Refile.owner(1, emptySet(), pls))
        assertEquals(7L, Refile.owner(7, setOf(1L, 2L), pls))
    }

    @Test fun anotherPasswordKeepsWhatIsStored() {
        val old = xt(1, "http://h:80", "u", "p"); val now = xt(1, "http://h", "u", "new pass")
        assertEquals(Refile.Change.SAME, Refile.change(old, now))
        assertFalse(Refile.forgets(old, now))
        assertEquals("http://h:80/movie/u/new%20pass/9.mkv", Refile.relogin("http://h:80/movie/u/p/9.mkv", old, now))
        assertNull(Refile.relogin("http://h/movie/other/p/9.mkv", old, now))
        assertEquals(Refile.Change.NONE, Refile.change(old, xt(1, "http://h", "u", "p")))
    }

    @Test fun anotherAccountForgetsTheLimit() {
        val old = xt(1, "http://h", "u", "p")
        val login = xt(1, "http://h", "v", "q"); val server = xt(1, "http://other", "u", "p"); val other = xt(1, "http://other", "v", "q")
        for (n in listOf(login, server, other)) assertTrue(Refile.forgets(old, n))
        assertTrue(Refile.otherLogin(old, login)); assertFalse(Refile.otherLogin(old, server))
        assertEquals(Refile.Change.OTHER, Refile.change(old, other))
        // the provider moved: the address follows, unless the streams come from another server already
        assertEquals("http://other/movie/u/p/9.mkv", Refile.relogin("http://h/movie/u/p/9.mkv", old, server))
        assertEquals("http://cdn/movie/u/p/9.mkv", Refile.relogin("http://cdn/movie/u/p/9.mkv", old, server))
        // the login of an M3U address counts
        assertTrue(Refile.forgets(m3u(1, "http://h/get.php?username=a&password=b"), m3u(1, "http://h/get.php?username=c&password=d")))
    }

    @Test fun anM3uFilmHasAnXtreamKey() {
        assertEquals("v:42", Refile.xtreamKey("http://h/movie/u/p/42.mkv"))
        assertEquals("e:http://h/series/u/p/7.mp4", Refile.xtreamKey("http://h/series/u/p/7.mp4"))
        assertNull(Refile.xtreamKey("http://h/films/42.mkv"))
    }

    private fun ch(key: String, name: String, url: String, sid: String? = null) = Refile.Chan(key, name, url, sid)

    @Test fun channelsAreFoundUnderTheirNewKey() {
        // an M3U list turned into its Xtream account: another address form, the same stream number
        assertEquals(mapOf("m:TF1" to "x:7", "m:M6" to "x:8"), Refile.renamed(
            listOf(ch("m:TF1", "TF1", "http://h/u/p/7"), ch("m:M6", "M6", "http://h/u/p/8.ts")),
            listOf(ch("x:7", "TF1 HD", "http://h/live/u/p/7.ts", "7"), ch("x:8", "M6", "http://h/live/u/p/8.ts", "8"))))
        // a provider renaming a channel (same address), and one renumbering it (same name)
        assertEquals(mapOf("m:TF1" to "m:TF1 HD"), Refile.renamed(listOf(ch("m:TF1", "TF1", "http://h/a.ts")), listOf(ch("m:TF1 HD", "TF1 HD", "http://h/a.ts"))))
        assertEquals(mapOf("x:1" to "x:100"), Refile.renamed(listOf(ch("x:1", "Arte", "http://h/live/u/p/1.ts", "1")), listOf(ch("x:100", "ARTE", "http://h/live/u/p/100.ts", "100"))))
        // a name found twice tells nothing
        assertEquals(emptyMap<String, String>(), Refile.renamed(listOf(ch("m:A", "A", "http://h/1")), listOf(ch("m:B", "A", "http://h/2"), ch("m:C", "a", "http://h/3"))))
    }

    @Test fun groupsFollowTheirChannels() {
        assertEquals(mapOf("FR" to "France"), Refile.renamedGroups(listOf("FR" to "France", "FR" to "France", "FR" to "France", "FR" to null)))
        // split in two, or merged into one: no new name
        assertEquals(emptyMap<String, String>(), Refile.renamedGroups(listOf("FR" to "France", "FR" to "Sport")))
        assertEquals(emptyMap<String, String>(), Refile.renamedGroups(listOf("FR" to "All", "UK" to "All")))
    }

    @Test fun storedNamesOfARename() {
        val n = Refile.Renames(mapOf("m:A" to "x:1"), mapOf("G" to "H"))
        assertEquals("c:x:1", n.item("c:m:A")); assertEquals("g:H", n.item("g:G")); assertNull(n.item("vg0:G"))
        assertEquals("p:x:1|1000" to "x:1", n.programme("p:m:A|1000"))
        assertNull(n.programme("v:m:A"))
    }

    /** an Xtream account read as M3U again: a film's key is its address */
    @Test fun filmsGoBackToTheirAddress() {
        val films = mapOf("42" to "http://h/movie/u/p/42.mkv")
        assertEquals("http://h/movie/u/p/42.mkv", Refile.m3uAddress("v:42", "http://h/movie/u/p/42.mp4", films))
        // not in the new list: the address stored with it, if it is that film's
        assertEquals("http://h/movie/u/p/9.mp4", Refile.m3uAddress("v:9", "http://h/movie/u/p/9.mp4", films))
        assertNull(Refile.m3uAddress("v:9", "http://h/movie/u/p/8.mp4", films))
        assertNull(Refile.m3uAddress("v:9", null, films))
        // already an address, or no film
        assertNull(Refile.m3uAddress("v:http://h/movie/u/p/42.mkv", null, films))
        assertNull(Refile.m3uAddress("e:42", null, films))
        // there and back
        assertEquals("v:42", Refile.xtreamKey(Refile.m3uAddress("v:42", null, films)!!))
    }

    @Test fun numbersOfAddresses() {
        assertEquals("42", Refile.filmNumber("http://h/movie/u/p/42.mkv")); assertNull(Refile.filmNumber("http://h/series/u/p/42.mkv"))
        assertEquals("42", Refile.keyNumber("v:42")); assertNull(Refile.keyNumber("v:")); assertNull(Refile.keyNumber("v:Dune")); assertNull(Refile.keyNumber("x:42"))
        assertEquals("7", Refile.liveNumber("http://h/live/u/p/7.ts")); assertEquals("7", Refile.liveNumber("http://h:80/u/p/7")); assertNull(Refile.liveNumber("http://h/a/b/c.ts"))
    }

    @Test fun aChannelOfSeveralGroupsTellsOfEach() {
        assertEquals(listOf("FR" to "France", "Sport" to "Sports"), Refile.movedGroups(listOf("FR", "Sport"), listOf("France", "Sports")))
        assertEquals(listOf("FR" to "France", "Sport" to "France"), Refile.movedGroups(listOf("FR", "Sport"), listOf("France")))
        assertEquals(listOf<Pair<String, String?>>("FR" to null), Refile.movedGroups(listOf("FR"), emptyList()))
    }
}
