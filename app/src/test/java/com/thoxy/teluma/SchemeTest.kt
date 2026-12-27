package com.thoxy.teluma

import com.thoxy.teluma.util.Scheme
import com.thoxy.teluma.util.T
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The colours of the touch interface (util/Scheme.kt): what is written on each can be read, whatever is picked. */
class SchemeTest {
    private fun reads(what: String, s: Scheme) {
        fun ok(name: String, c: Int, on: Int, ratio: Double = 4.5) = Scheme.contrast(c, on).let { assertTrue("$what: $name ${"%.2f".format(it)}", it >= ratio) }
        for ((n, on) in listOf("surface" to s.surface, "low" to s.low, "container" to s.container, "high" to s.high)) {
            ok("text on $n", s.text, on); ok("text2 on $n", s.text2, on)
            // a pictogram or a bar rather than words: 3 is enough
            ok("primary on $n", s.primary, on, 3.0)
        }
        ok("text3 on container", s.text3, s.container)
        ok("onPrimary", s.onPrimary, s.primary); ok("onPrimaryContainer", s.onPrimaryContainer, s.primaryContainer)
        ok("onSelected", s.onSelected, s.selected); ok("onTonal", s.onTonal, s.tonal); ok("onTertiary", s.onTertiary, s.tertiary)
    }

    @Test fun `every theme colour can be read`() {
        for (bg in 0..17) for (hl in T.HIGHLIGHTS) for (sel in 0..1) reads("bg $bg hl $hl sel $sel", T.themed(bg, hl, sel))
    }

    @Test fun `shades of every highlight colour can be read`() { for (hl in T.HIGHLIGHTS) reads("hl $hl", T.shades(hl)) }

    @Test fun `the TV keeps its own colours`() {
        T.applyTheme(T.BG_DEFAULT, T.HL_DEFAULT, 0)
        assertNull(T.touch)
        assertEquals(0xFF0E1013.toInt(), T.BG)
        assertEquals(0xFF2196F3.toInt(), T.ACCENT)
        assertEquals(T.FOCUS, T.pill(T.FOCUS))
    }
}
