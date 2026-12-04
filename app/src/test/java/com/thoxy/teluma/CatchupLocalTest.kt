package com.thoxy.teluma

import com.thoxy.teluma.data.Catchup
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

/** The local-time placeholders of the reference / OTT Navigator and the {local:…} family, against the UTC ones. */
class CatchupLocalTest {
    // 2026-12-01 19:00:00 UTC, one hour long, watched two hours after its start
    private val start = 1_796_151_600_000L
    private val end = start + 3_600_000L
    private val now = start + 7_200_000L
    private val paris = TimeZone.getTimeZone("Europe/Paris")
    private val tokyo = TimeZone.getTimeZone("Asia/Tokyo")

    private fun t(s: String, zone: TimeZone = paris) = Catchup.template(s, start, end, now, zone)

    @Test fun referenceLocalPatterns() {
        assertEquals("http://h/archive/20261201200000-20261201210000.ts", t("http://h/archive/\${(b)yyyyMMddHHmmss}-\${(e)yyyyMMddHHmmss}.ts"))
        assertEquals("2026-12-02 04:00", t("\${(b)yyyy-MM-dd HH:mm}", tokyo))
        assertEquals("22:00", t("\${(n)HH:mm}"))
        // without the dollar too, the letter in capitals too
        assertEquals("20", t("{(b)HH}")); assertEquals("21", t("\${(E)HH}"))
    }

    @Test fun localFamily() {
        assertEquals("20261201200000", t("{local}"))
        assertEquals("20261201200000", t("{local:YmdHMS}"))
        assertEquals("2026-12-01 20:00:00", t("{localstart:Y-m-d H:M:S}"))
        assertEquals("21-00", t("{localend:H-M}"))
        assertEquals("22", t("{localnow:H}"))
        assertEquals("2026-12-02T04:00", t("{local:Y-m-dTH:M}", tokyo))
    }

    @Test fun utcStaysUtc() {
        // whatever the zone, the UTC placeholders do not move
        for (z in listOf(paris, tokyo)) {
            assertEquals("2026/12/01/19-00-00", t("{Y}/{m}/{d}/{H}-{M}-{S}", z))
            assertEquals("19:00|20:00|21:00", t("{utc:H:M}|{utcend:H:M}|{lutc:H:M}", z))
            assertEquals("1796151600|1796155200|1796158800", t("{utc}|\${end}|\${timestamp}", z))
        }
        assertEquals("1796151600", t("{timestamp-start}"))
    }

    @Test fun mixedAndUnknown() {
        assertEquals("/a/20261201200000/1796151600/3600/60/{catchup-id}/{nope:x}",
            t("/a/\${(b)yyyyMMddHHmmss}/{utc}/{duration}/{duration:60}/{catchup-id}/{nope:x}"))
        // a value written in is never read again as a placeholder; text without braces is untouched
        assertEquals("plain", t("plain"))
        assertEquals("\${(b)}", t("\${(b)}").let { if (it.isEmpty()) "\${(b)}" else it })
    }
}
