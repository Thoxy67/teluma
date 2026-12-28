package com.thoxy.teluma

import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.player.Chapter
import com.thoxy.teluma.player.Chapters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChaptersTest {
    @Test fun inOrderAndNamed() {
        val l = Chapters.tidy(listOf(Chapter(60_000, " The door "), Chapter(0, "00:00:00.000"), Chapter(60_400, "again"), Chapter(-1, "unknown"), Chapter(120_000, "")))
        assertEquals(listOf(Chapter(0, null), Chapter(60_000, "The door"), Chapter(120_000, null)), l)
        assertEquals("Chapter 2", Chapters.tidy(listOf(Chapter(0, "Chapter 1"), Chapter(9_000, "Chapter 2")))[1].title)
        assertTrue(Chapters.tidy(listOf(Chapter(0, "Film"))).isEmpty())
    }

    @Test fun whereAndMarks() {
        val l = listOf(Chapter(0, null), Chapter(50_000, null), Chapter(100_000, null), Chapter(250_000, null))
        assertEquals(0, Chapters.at(l, 49_999)); assertEquals(1, Chapters.at(l, 50_000)); assertEquals(3, Chapters.at(l, 999_999))
        assertEquals(-1, Chapters.at(l.drop(1), 10))
        assertArrayEquals(floatArrayOf(0.25f, 0.5f), Chapters.marks(l, 200_000), 0f)
        assertEquals(0, Chapters.marks(l, 0).size)
    }

    @Test fun ofAJellyfinItem() {
        val m = Json.parse("""{"Chapters":[{"StartPositionTicks":0,"Name":"Opening"},{"StartPositionTicks":6000000000,"Name":"Two"}]}""").obj()
        assertEquals(listOf(Chapter(0, "Opening"), Chapter(600_000, "Two")), Jellyfin.parseChapters(m))
        assertTrue(Jellyfin.parseChapters(Json.parse("{}").obj()).isEmpty())
    }
}
