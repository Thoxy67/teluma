package com.thoxy.teluma

import com.thoxy.teluma.feature.JournalFile
import com.thoxy.teluma.feature.LogMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the report of a problem says, and above all what it does not (IMP-21). */
class JournalTest {
    @get:Rule val tmp = TemporaryFolder()
    private val mask = LogMask("salt", listOf("My Family TV", "One", "mynas", "Zoë's box", "p@ss word", ""))

    private fun hides(text: String, vararg secrets: String): String {
        val t = mask.text(text)
        for (s in secrets) assertFalse("$s in $t", t.contains(s, ignoreCase = true))
        // masked once more, as the journal is in the report: nothing changes
        assertEquals(t, mask.text(t))
        return t
    }

    @Test fun addresses() {
        val a = hides("open http://bob:s3cret@tv.example.org:8080/live/bob/s3cret/12.ts?token=abc|User-Agent=x failed", "example", "bob", "s3cret", "8080", "token", "abc", "User-Agent")
        assertTrue(a, Regex("open http://\\[host-[0-9a-f]{6}]/\\*\\.ts failed").matches(a))
        // the same server is seen to be the same, by this device's own mark
        val host = Regex("\\[host-\\w+]")
        assertEquals(host.find(a)!!.value, host.find(mask.text("https://TV.example.org/get.php?username=bob"))!!.value)
        assertNotEquals(host.find(a)!!.value, host.find(LogMask("other").text("http://tv.example.org/"))!!.value)
        hides("rtmp://[2001:db8::7]:1935/app", "2001", "db8")
        hides("net://k3j2/films/Movie.mkv and file:///storage/emulated/0/list.m3u", "k3j2", "films", "Movie", "storage", "list.m")
        hides("GET /live/bob/s3cret/12.ts", "bob", "s3cret")
    }

    @Test fun serversWithoutAnAddress() {
        hides("Unable to resolve host \"panel.example.com\": No address associated with hostname", "panel", "example")
        hides("failed to connect to line.example.tv/203.0.113.9 (port 80) from /192.168.1.20 (port 41234)", "example", "203.0", "192.168")
        hides("dev.example.co.uk refused", "example")
        hides("bob@example.com", "bob", "example")
    }

    @Test fun loginsAndTokens() {
        hides("""{"username":"bob","password":"hunter2","mac":"00:1A:79:AA:BB:CC"}""", "bob", "hunter2", "1A:79")
        hides("user=bob&pass=hunter2", "bob", "hunter2")
        hides("Authorization: Bearer abc.def", "abc", "def")
        hides("Cookie: sid=42", "42")
        hides("box 00:1a:79:aa:bb:cc on fe80::1c2:3ff:fe04:5%wlan0", "1a:79", "fe80", "fe04")
        hides("sent 9f86d081884c7d659a2feaa0c55ad015 and eyJhbGciOiJIUzI1NiIsInR5cCI6", "9f86", "eyJh")
    }

    @Test fun namesGiven() {
        val t = hides("update of my family tv from MYNAS for Zoë's box, p@ss word, on channel One, by phone", "family", "mynas", "Zoë", "p@ss")
        // a short name is a word, not a piece of others
        assertTrue(t, t.endsWith("on channel [name], by phone"))
    }

    @Test fun whatHelpsStays() {
        for (l in listOf("12-24 20:15:30.123 player error kind=0 engine=ExoPlayer http=403 attempt=2",
            "java.net.SocketTimeoutException: timeout", "io.example.Reader\$Fault: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            "\tat com.thoxy.teluma.data.Repo.sync(Repo.kt:120)", "recording 12 ended: TIME, state 2, 1200 MB in 1 files, missed 3 s", "code=404 in 1500 ms"))
            assertEquals(l, mask.text(l))
    }

    @Test fun theJournalIsBounded() {
        val dir = tmp.newFolder("journal")
        val j = JournalFile(dir, 1_000)
        for (i in 1..500) j.add("line $i")
        val l = j.read().trimEnd().lines()
        assertEquals("line 500", l.last())
        assertTrue(l.size < 250 && dir.listFiles()!!.sumOf { it.length() } <= 2_000)
        // no line is lost between the two files
        assertEquals((501 - l.size..500).map { "line $it" }, l)
        // and it goes on after a restart
        JournalFile(dir, 1_000).add("again")
        assertTrue(j.read().endsWith("line 500\nagain\n"))
    }

    /** Android's patterns read "[:" as a [:class:], this computer's do not: such a pattern stops the app as it starts */
    @Test fun noPatternOpensASetWithAColon() {
        val bad = java.io.File("src/main/java").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().withIndex().filter { (_, l) -> "[:" in l && ("Regex(" in l || "(?" in l) && "//" !in l.trimStart().take(2) }.map { "${f.name}:${it.index + 1}" } }.toList()
        org.junit.Assert.assertEquals(emptyList<String>(), bad)
    }
}
