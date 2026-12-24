package com.thoxy.teluma.player

/** What mpv is told about the network, kept apart from [MpvEngine] (native) so it can be checked on the JVM. */
object MpvOptions {
    /**
     * ffmpeg's HTTP reconnection (stream-lavf-o): a live TS cut mid-stream, a socket reset or a 5xx of an overloaded
     * panel reconnect at once instead of ending the stream. 4xx are left alone: a 403 / 404 of a one-use link or an
     * account at its connection limit has to reach the player, which asks for a new address.
     */
    const val RECONNECT = "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5,reconnect_on_network_error=1,reconnect_on_http_error=5xx"

    /** the same for an account of one or two streams: a stream cut is opened again, a server that refuses the connection or does not answer is not */
    const val RECONNECT_SCARCE = "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5"

    /** the sounds mpv can hand over undecoded, by its names (audio-spdif) */
    val SPDIF = listOf("ac3", "eac3", "dts", "dts-hd", "truehd")

    /**
     * audio-spdif: the sounds passed to the TV or amplifier as they are, the others are decoded. With passthrough on,
     * only those the sound output says it takes ([takes], asked as ExoPlayer asks): a DTS-HD or TrueHD bitstream sent
     * to a TV that knows Dolby Digital only gives silence, while mpv decodes it to PCM without a hitch.
     */
    fun spdif(passthrough: Boolean, takes: (String) -> Boolean): String =
        if (!passthrough) "" else SPDIF.filter(takes).joinToString(",")

    /**
     * The playlist's headers as mpv takes them: the Referer as its referrer, the others as http-header-fields items
     * ("Name: value", commas in values kept). A User-Agent among them is mpv's user-agent option, not a header field
     * (two User-Agent lines confuse some panels).
     */
    class Headers(val referrer: String, val userAgent: String?, val fields: List<String>)

    fun headers(h: Map<String, String>): Headers {
        var ref = ""
        var ua: String? = null
        val fields = ArrayList<String>()
        for ((k, v) in h) when {
            k.equals("Referer", true) || k.equals("Referrer", true) -> if (ref.isEmpty()) ref = v
            k.equals("User-Agent", true) -> if (ua == null) ua = v.ifBlank { null }
            k.isBlank() || '\n' in k || '\n' in v || '\r' in v -> {}
            else -> fields += "$k: $v"
        }
        return Headers(ref, ua, fields)
    }
}
