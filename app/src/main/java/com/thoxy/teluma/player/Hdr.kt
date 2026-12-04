package com.thoxy.teluma.player

/**
 * HDR and Dolby Vision rules kept apart from the engines (no Android class), so they can be checked on the JVM:
 * what a Dolby Vision profile needs, which decoder plays it, and how the kind of picture is named.
 */
object Hdr {
    // the transfer functions as Media3 names them (C.COLOR_TRANSFER_*)
    const val TRANSFER_SDR = 3
    const val TRANSFER_ST2084 = 6
    const val TRANSFER_HLG = 7

    const val MIME_DV = "video/dolby-vision"
    const val MIME_HEVC = "video/hevc"
    const val MIME_AVC = "video/avc"
    const val MIME_AV1 = "video/av01"

    /**
     * The Dolby Vision profile of a codecs string (RFC 6381: dvhe.08.06, dvh1.05.06, dav1.10.06, dva1 / dvav for
     * H.264), -1 when it is not Dolby Vision.
     */
    fun dvProfile(codecs: String?): Int {
        if (codecs == null) return -1
        for (c in codecs.split(',')) {
            val p = c.trim().split('.')
            if (p.size >= 2 && p[0].lowercase() in DV_TAGS) return p[1].toIntOrNull() ?: -1
        }
        return -1
    }

    private val DV_TAGS = setOf("dvhe", "dvh1", "dvav", "dva1", "dav1")

    /**
     * The codec of the base layer a decoder without Dolby Vision can play instead, as Media3 and Kodi do: HEVC for
     * profiles 4, 7 (the enhancement layer is left out) and 8, H.264 for 9, AV1 for 10 except 10.0 (its picture is
     * the Dolby Vision one, IPTPQc2: PQ in full range). Null for profile 5 (no compatible base layer) and unknown ones.
     */
    fun baseLayerMime(profile: Int, transfer: Int = -1, fullRange: Boolean = false): String? = when (profile) {
        4, 7, 8 -> MIME_HEVC
        9 -> MIME_AVC
        10 -> if (transfer == TRANSFER_ST2084 && fullRange) null else MIME_AV1
        else -> null
    }

    /**
     * The Dolby Vision compatibility of a profile 8 or 10 picture, read from the transfer of its base layer (the codecs
     * string does not carry it): .1 HDR10, .2 SDR, .4 HLG; 0 when unknown or another profile.
     */
    fun compatibility(profile: Int, transfer: Int): Int = if (profile != 8 && profile != 10) 0 else when (transfer) {
        TRANSFER_ST2084 -> 1
        TRANSFER_SDR -> 2
        TRANSFER_HLG -> 4
        else -> 0
    }

    /**
     * The kind of picture for the player's information line: "Dolby Vision P8.1", "Dolby Vision P7 → HDR10" when
     * its base layer plays, "HDR10", "HLG"; null for SDR or unknown. [dvDecoder]: the decoder playing it is a Dolby
     * Vision one (false: the base layer is what shows).
     */
    fun label(mime: String?, codecs: String?, transfer: Int, dvDecoder: Boolean): String? {
        val profile = if (mime == MIME_DV || codecs != null && dvProfile(codecs) >= 0) dvProfile(codecs) else -1
        val plain = when (transfer) { TRANSFER_ST2084 -> "HDR10"; TRANSFER_HLG -> "HLG"; else -> null }
        if (profile < 0) return if (mime == MIME_DV) "Dolby Vision" else plain
        val compat = compatibility(profile, transfer)
        val name = "Dolby Vision P$profile" + if (compat > 0) ".$compat" else ""
        return if (dvDecoder) name else "$name → ${plain ?: "SDR"}"
    }
}
