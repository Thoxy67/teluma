package com.thoxy.teluma

import com.thoxy.teluma.ui.GuideFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuideFactsTest {
    @Test fun qualityOfAName() {
        assertEquals("FHD", GuideFacts.quality("FR| beIN SPORTS 1 FHD"))
        assertEquals("4K", GuideFacts.quality("Canal+ UHD"))
        assertEquals("HD", GuideFacts.quality("TF1 ᴴᴰ"))
        assertEquals("4K", GuideFacts.quality("Sky Sports HD 4K"))
        assertEquals("FHD", GuideFacts.quality("M6 [1080p]"))
        assertNull(GuideFacts.quality("France 2"))
        // a word that only holds the letters says nothing
        assertNull(GuideFacts.quality("HDR Cinema"))
        assertNull(GuideFacts.quality("SDTV5"))
    }

    @Test fun chipsThatFit() {
        assertEquals(2, GuideFacts.fit(listOf(40f, 40f, 40f), 10f, 95f))
        assertEquals(3, GuideFacts.fit(listOf(40f, 40f, 40f), 10f, 140f))
        assertEquals(0, GuideFacts.fit(listOf(100f, 10f), 10f, 60f))
        assertEquals(0, GuideFacts.fit(emptyList(), 10f, 60f))
    }
}
