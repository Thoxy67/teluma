package com.thoxy.teluma

import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.player.Hdr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrTest {
    @Test fun dolbyVisionProfileFromCodecs() {
        assertEquals(8, Hdr.dvProfile("dvhe.08.06"))
        assertEquals(5, Hdr.dvProfile("dvh1.05.06"))
        assertEquals(10, Hdr.dvProfile("dav1.10.06"))
        assertEquals(7, Hdr.dvProfile("hvc1.2.4.L153.B0,dvhe.07.06"))
        assertEquals(-1, Hdr.dvProfile("hvc1.2.4.L153.B0"))
        assertEquals(-1, Hdr.dvProfile(null))
    }

    @Test fun baseLayerOfEachProfile() {
        assertEquals(Hdr.MIME_HEVC, Hdr.baseLayerMime(7))
        assertEquals(Hdr.MIME_HEVC, Hdr.baseLayerMime(8, Hdr.TRANSFER_HLG))
        assertEquals(Hdr.MIME_HEVC, Hdr.baseLayerMime(4))
        assertEquals(Hdr.MIME_AVC, Hdr.baseLayerMime(9))
        assertEquals(Hdr.MIME_AV1, Hdr.baseLayerMime(10, Hdr.TRANSFER_ST2084, fullRange = false))
        // profile 5 and 10.0 carry the Dolby Vision picture only
        assertNull(Hdr.baseLayerMime(5))
        assertNull(Hdr.baseLayerMime(10, Hdr.TRANSFER_ST2084, fullRange = true))
    }

    @Test fun labels() {
        assertEquals("Dolby Vision P8.1", Hdr.label(Hdr.MIME_DV, "dvhe.08.06", Hdr.TRANSFER_ST2084, dvDecoder = true))
        assertEquals("Dolby Vision P8.4", Hdr.label(Hdr.MIME_DV, "dvhe.08.06", Hdr.TRANSFER_HLG, dvDecoder = true))
        assertEquals("Dolby Vision P5", Hdr.label(Hdr.MIME_DV, "dvhe.05.06", -1, dvDecoder = true))
        assertEquals("Dolby Vision P7 → HDR10", Hdr.label(Hdr.MIME_DV, "dvhe.07.06", Hdr.TRANSFER_ST2084, dvDecoder = false))
        assertEquals("HDR10", Hdr.label(Hdr.MIME_HEVC, "hvc1.2.4.L153", Hdr.TRANSFER_ST2084, dvDecoder = false))
        assertEquals("HLG", Hdr.label(Hdr.MIME_HEVC, null, Hdr.TRANSFER_HLG, dvDecoder = false))
        assertNull(Hdr.label(Hdr.MIME_AVC, "avc1.640028", Hdr.TRANSFER_SDR, dvDecoder = false))
    }

    /** this box: Dolby Vision decoders for 5 / 8 / 10, 10-bit HEVC and AV1, a TV with DV, HDR10 and HLG */
    private val box = Jellyfin.Companion.VideoCaps(hevc = true, hevcMain10 = true, av1 = true, av1Main10 = true, vp9 = true, vp9Profile2 = true,
        dvProfiles = setOf(5, 8, 10), displayDv = true, displayHdr10 = true, displayHlg = true)

    @Test fun rangesWithDolbyVision() {
        val hevc = Jellyfin.videoRanges(box, tenBit = true, dvBase = 8)
        for (r in listOf("SDR", "HDR10", "HDR10Plus", "HLG", "DOVI", "DOVIWithHDR10", "DOVIWithHLG", "DOVIWithSDR", "DOVIWithEL")) assertTrue(r, r in hevc)
        val av1 = Jellyfin.videoRanges(box, tenBit = true, dvBase = 10)
        assertTrue("DOVI" in av1 && "DOVIWithHDR10" in av1 && "DOVIWithEL" !in av1)
        assertEquals(listOf("SDR", "HDR10", "HDR10Plus", "HLG"), Jellyfin.videoRanges(box, tenBit = true))
    }

    @Test fun rangesWithoutDolbyVision() {
        // an HDR10 TV: Dolby Vision files play their HDR10 base layer, profile 5 is converted by the server
        val hdrTv = Jellyfin.Companion.VideoCaps(hevc = true, hevcMain10 = true, dvProfiles = setOf(5, 8), displayHdr10 = true)
        val r = Jellyfin.videoRanges(hdrTv, tenBit = true, dvBase = 8)
        assertTrue("DOVIWithHDR10" in r && "DOVIWithEL" in r && "DOVIWithSDR" in r)
        assertFalse("DOVI" in r || "HLG" in r || "DOVIWithHLG" in r)
        // an SDR TV: SDR only (the server tone-maps)
        val sdr = Jellyfin.videoRanges(Jellyfin.Companion.VideoCaps(hevc = true, hevcMain10 = true), tenBit = true, dvBase = 8)
        assertEquals(listOf("SDR", "DOVIWithSDR"), sdr)
        // 8-bit HEVC only: no HDR
        assertEquals(listOf("SDR"), Jellyfin.videoRanges(hdrTv, tenBit = false))
    }

    @Test fun profileCarriesTheConditions() {
        val b = Jellyfin.playbackBody("u", 0, false, caps = box)
        @Suppress("UNCHECKED_CAST")
        val cp = (b["DeviceProfile"] as Map<*, *>)["CodecProfiles"] as List<Map<String, Any?>>
        assertEquals(listOf("hevc", "av1", "vp9"), cp.map { it["Codec"] })
        val hevc = cp[0]["Conditions"] as List<*>
        val profile = hevc[0] as Map<*, *>
        assertEquals("VideoProfile", profile["Property"]); assertEquals("main|main 10", profile["Value"])
        val range = hevc[1] as Map<*, *>
        assertEquals("VideoRangeType", range["Property"]); assertEquals(false, range["IsRequired"])
        assertTrue((range["Value"] as String).split('|').containsAll(listOf("DOVIWithHDR10", "DOVI", "HDR10")))
        // unknown decoders: no condition, as before
        assertEquals(emptyList<Any>(), (Jellyfin.playbackBody("u", 0, false)["DeviceProfile"] as Map<*, *>)["CodecProfiles"])
    }

    @Test fun rangeOfTheSource() {
        val src = mapOf<String, Any?>("MediaStreams" to listOf(mapOf("Type" to "Audio"), mapOf("Type" to "Video", "VideoRangeType" to "DOVIWithHDR10")))
        assertEquals("DOVIWithHDR10", Jellyfin.videoRange(src))
        assertEquals("", Jellyfin.videoRange(emptyMap()))
    }
}
