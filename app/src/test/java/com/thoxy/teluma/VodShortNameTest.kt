package com.thoxy.teluma

import com.thoxy.teluma.data.Vod
import org.junit.Assert.assertEquals
import org.junit.Test

/** The name of a film without the year it ends with, where the year is shown beside it. */
class VodShortNameTest {
    @Test fun dropsTheYearShownBeside() {
        assertEquals("Dune", Vod.shortName("Dune (2021)", "2021"))
        assertEquals("Dune", Vod.shortName("Dune [2021]", "2021"))
        assertEquals("Dune", Vod.shortName("Dune - 2021", "2021"))
        assertEquals("Dune", Vod.shortName("Dune – 2021", "2021"))
        assertEquals("Dune", Vod.shortName("Dune ( 2021 )", "2021"))
        // a release date as the year
        assertEquals("Dune", Vod.shortName("Dune (2021)", "2021-10-22"))
    }

    @Test fun keepsWhatIsNotThatYear() {
        // no year shown: the name keeps it
        assertEquals("Dune (2021)", Vod.shortName("Dune (2021)", null))
        assertEquals("Dune (2021)", Vod.shortName("Dune (2021)", ""))
        // another year: the name's is part of the title or a remake's
        assertEquals("Dune (1984)", Vod.shortName("Dune (1984)", "2021"))
        assertEquals("Blade Runner 2049", Vod.shortName("Blade Runner 2049", "2017"))
        // a number that is the title itself
        assertEquals("2012", Vod.shortName("2012", "2009"))
        assertEquals("(2012)", Vod.shortName("(2012)", "2012"))
        // a year inside the name stays
        assertEquals("1917 (2019)", Vod.shortName("1917 (2019)", "1917"))
        assertEquals("1917", Vod.shortName("1917 (2019)", "2019"))
    }
}
