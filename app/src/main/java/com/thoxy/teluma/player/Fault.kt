package com.thoxy.teluma.player

import android.content.Context
import com.thoxy.teluma.R

/**
 * What went wrong, in the user's language: the engines say it in English, in their own words ("io network connection
 * failed — Source error", "mpv error -13"). Those words stay what the player reasons on, and what the traces keep.
 */
enum class Fault(val text: Int) {
    NETWORK(R.string.jf_err_network), TIMEOUT(R.string.jf_err_timeout), NOT_FOUND(R.string.jf_err_not_found), FORMAT(R.string.p_err_format), DECODER(R.string.p_err_decoder),
    DRM(R.string.p_err_drm), AUDIO(R.string.p_err_audio), ENDED(R.string.p_err_ended),
    CERTIFICATE(R.string.p_err_certificate);

    companion object {
        const val CERTIFICATE_REFUSED = "certificate refused"

        /** [raw] as an engine or [Playback] says it; null: a message of another kind (a portal's, a text of the app), shown as it is */
        fun of(raw: String): Fault? {
            val s = raw.lowercase()
            return when {
                s.startsWith("live stream ended") -> ENDED
                s == CERTIFICATE_REFUSED -> CERTIFICATE
                s.startsWith("mpv error") -> when {
                    "(timeout)" in s -> TIMEOUT
                    " -14" in s -> AUDIO
                    " -15" in s -> DECODER
                    " -16" in s || " -17" in s -> FORMAT
                    else -> NETWORK
                }
                "unknownhost" in s || "unable to resolve host" in s -> NOT_FOUND
                "timeout" in s || "timed out" in s -> TIMEOUT
                s.startsWith("io ") || s.startsWith("behind live") -> NETWORK
                s.startsWith("parsing ") -> FORMAT
                s.startsWith("decoder ") || s.startsWith("decoding ") || s.startsWith("video frame") -> DECODER
                s.startsWith("drm ") -> DRM
                s.startsWith("audio track") -> AUDIO
                else -> null
            }
        }

        fun text(ctx: Context, raw: String): String = of(raw)?.let { f -> ctx.getString(f.text).replaceFirstChar { it.uppercaseChar() } } ?: raw
    }
}
