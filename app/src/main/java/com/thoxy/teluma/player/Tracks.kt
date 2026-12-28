package com.thoxy.teluma.player

import java.util.Locale

/**
 * One video / audio / subtitle track as an engine describes it. [id] means something to that engine only;
 * the other fields are what both engines know and what a choice is remembered by.
 */
class Track(
    val id: String,
    val type: Int,
    /** as the stream gives it ("fra", "fre", "fr-FR", "und"...), null when it has none */
    val language: String? = null,
    /** label / title of the stream ("Français", "Commentary"...) */
    val title: String? = null,
    /** short codec name, lower case: aac, ac3, eac3, dts, mp2, opus, dvbsub, cea608, webvtt, subrip, ass, pgs, tx3g, h264... */
    val codec: String? = null,
    val channels: Int = 0,
    val bitrate: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val flags: Int = 0,
    val selected: Boolean = false,
    /** false: this engine has no decoder for it (ExoPlayer and AC-3 without a decoder): picking it moves to mpv */
    val supported: Boolean = true,
) {
    val lang: String? get() = Languages.normalize(language)
    fun has(flag: Int) = flags and flag != 0

    override fun toString() = "Track($id $type ${language ?: "-"} ${title ?: "-"} ${codec ?: "-"} ${channels}ch flags=$flags${if (selected) " *" else ""})"

    companion object {
        const val FORCED = 1
        const val DEFAULT = 2
        /** for the deaf and hard of hearing, or closed captions */
        const val SDH = 4
        const val COMMENTARY = 8
        const val ALTERNATE = 16
        const val SUPPLEMENTARY = 32
        const val DESCRIBES_VIDEO = 64
    }
}

/** ISO 639 codes as streams write them (639-1, 639-2/T, 639-2/B, BCP 47 tags) brought to one form. */
object Languages {
    /** 639-2/B codes Locale does not know */
    private val bibliographic = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs", "dut" to "nl", "fre" to "fr",
        "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is", "mac" to "mk", "mao" to "mi", "may" to "ms", "per" to "fa",
        "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy", "scc" to "sr", "scr" to "hr",
    )
    private val iso3: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (l in Locale.getISOLanguages()) try { m[Locale.forLanguageTag(l).isO3Language] = l } catch (_: Exception) {}
        m
    }

    /** "fra" / "fre" / "fr-FR" / "FR" -> "fr"; null for none, "und", "mis", "mul", "zxx", "qaa"... */
    fun normalize(code: String?): String? {
        val c = code?.trim()?.lowercase()?.replace('_', '-')?.substringBefore('-')?.takeIf { it.isNotEmpty() } ?: return null
        if (c in setOf("und", "mis", "mul", "zxx", "unk", "xx", "none", "nar") || c.startsWith("qa")) return null
        if (!c.all { it in 'a'..'z' }) return null
        return when (c.length) {
            2 -> c
            3 -> bibliographic[c] ?: iso3[c] ?: c
            else -> null
        }
    }

    /** "fr" in [display] -> "Français" (first letter upper case, like the track names of the reference) */
    fun displayName(code: String?, display: Locale = Locale.getDefault()): String? {
        val n = normalize(code) ?: return null
        val name = Locale.forLanguageTag(n).getDisplayLanguage(display)
        if (name.isBlank() || name.equals(n, true)) return null
        return name.substring(0, 1).uppercase(display) + name.substring(1)
    }
}

/**
 * What the user picked, kept per channel / movie: enough to find "the same track" again when the stream comes back
 * with other ids (another engine, another order, the provider changed the stream).
 */
data class TrackChoice(val off: Boolean, val lang: String? = null, val codec: String? = null, val channels: Int = 0, val index: Int = -1, val flags: Int = 0) {

    fun encode(): String = if (off) "off" else listOf(lang ?: "", codec ?: "", channels, index, flags).joinToString("|")

    /** The track of [tracks] that is this choice: same language and kind of sound first, the same place last. */
    fun match(tracks: List<Track>): Track? {
        if (off || tracks.isEmpty()) return null
        val l = lang
        var best: Track? = null; var bestScore = 0
        tracks.forEachIndexed { i, t ->
            var s = 0
            if (l != null) { if (t.lang == l) s += 100 else if (t.lang != null) return@forEachIndexed }
            if (codec != null && t.codec == codec) s += 20
            if (channels > 0 && t.channels == channels) s += 10
            if ((t.flags and MEANING) == (flags and MEANING)) s += 8
            if (i == index) s += 5
            if (s > bestScore) { bestScore = s; best = t }
        }
        // a language that is not there at all: nothing matches, the engine keeps its own pick
        return best
    }

    companion object {
        /** flags that make two tracks of one language different things */
        private const val MEANING = Track.FORCED or Track.SDH or Track.COMMENTARY or Track.DESCRIBES_VIDEO

        val OFF = TrackChoice(true)

        fun of(tracks: List<Track>, t: Track): TrackChoice =
            TrackChoice(false, t.lang, t.codec, t.channels, tracks.indexOfFirst { it.id == t.id }, t.flags and MEANING)

        fun decode(s: String?): TrackChoice? {
            if (s.isNullOrEmpty()) return null
            if (s == "off") return OFF
            val p = s.split('|')
            if (p.size < 5) return null
            return TrackChoice(false, p[0].ifEmpty { null }, p[1].ifEmpty { null }, p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: -1, p[4].toIntOrNull() ?: 0)
        }
    }
}

/** Short codec names out of MIME types (ExoPlayer) and ffmpeg codec names (mpv), the same for both engines. */
object Codecs {
    fun ofMime(mime: String?): String? = when (val m = mime?.lowercase()) {
        null -> null
        "audio/mp4a-latm", "audio/aac" -> "aac"
        "audio/ac3" -> "ac3"
        "audio/eac3", "audio/eac3-joc" -> "eac3"
        "audio/ac4" -> "ac4"
        "audio/vnd.dts", "audio/vnd.dts.hd", "audio/vnd.dts.hd;profile=lbr", "audio/vnd.dts.uhd;profile=p2" -> "dts"
        "audio/true-hd" -> "truehd"
        "audio/mpeg", "audio/mpeg-l1", "audio/mpeg-l2" -> "mp2"
        "audio/opus" -> "opus"
        "audio/vorbis" -> "vorbis"
        "audio/flac" -> "flac"
        "audio/raw" -> "pcm"
        "application/dvbsubs" -> "dvbsub"
        "application/cea-608", "application/x-mp4-cea-608" -> "cea608"
        "application/cea-708" -> "cea708"
        "text/vtt", "application/x-mp4-vtt" -> "webvtt"
        "application/x-subrip" -> "subrip"
        "text/x-ssa" -> "ass"
        "application/ttml+xml" -> "ttml"
        "application/x-quicktime-tx3g" -> "tx3g"
        "application/pgs" -> "pgs"
        "application/vobsub" -> "vobsub"
        "video/avc" -> "h264"
        "video/hevc" -> "hevc"
        "video/mpeg2" -> "mpeg2"
        else -> m.substringAfter('/').substringAfter("x-")
    }

    /** MIME type of a short codec name, for the sounds (null: unknown) */
    private fun audioMime(codec: String?): String? = when (codec) {
        "aac" -> "audio/mp4a-latm"; "ac3" -> "audio/ac3"; "eac3" -> "audio/eac3"; "ac4" -> "audio/ac4"; "dts" -> "audio/vnd.dts"
        "truehd" -> "audio/true-hd"; "mp2" -> "audio/mpeg"; "opus" -> "audio/opus"; "vorbis" -> "audio/vorbis"; "flac" -> "audio/flac"
        "pcm" -> "audio/raw"; else -> null
    }
    private val decodes = HashMap<String, Boolean>()

    /** The device has a decoder of its own for this sound (MediaCodec), as ExoPlayer would use. Unknown codecs count as decoded. */
    fun platformDecodes(codec: String?): Boolean {
        val mime = audioMime(codec) ?: return true
        if (mime == "audio/raw") return true
        return synchronized(decodes) {
            decodes.getOrPut(mime) {
                try { android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.any { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } } }
                catch (_: Throwable) { true }
            }
        }
    }

    fun ofFfmpeg(name: String?): String? = when (val n = name?.lowercase()) {
        null -> null
        "aac_latm" -> "aac"
        "dts_hd", "dca" -> "dts"
        "mp2", "mp3", "mp1" -> "mp2"
        "dvb_subtitle" -> "dvbsub"
        "eia_608" -> "cea608"
        "mov_text" -> "tx3g"
        "hdmv_pgs_subtitle" -> "pgs"
        "dvd_subtitle" -> "vobsub"
        "ssa" -> "ass"
        "srt" -> "subrip"
        "mpeg2video" -> "mpeg2"
        else -> n
    }
}

/** Which tracks a stream starts on, from what was chosen before and the languages of the device. Same rules for both engines. */
object TrackRules {
    /** Languages of the device, most wanted first (ISO 639-1). */
    fun systemLanguages(): List<String> {
        val out = ArrayList<String>()
        try {
            // the device's languages, not the app's own (Appearance > Language / per-app language), as ExoPlayer does
            val l = (if (android.os.Build.VERSION.SDK_INT >= 33) com.thoxy.teluma.App.app.getSystemService(android.app.LocaleManager::class.java)?.systemLocales else null)
                ?: android.content.res.Resources.getSystem()?.configuration?.locales
            if (l != null) for (i in 0 until l.size()) Languages.normalize(l[i].language)?.let { if (it !in out) out += it }
        } catch (_: Throwable) {}
        Languages.normalize(Locale.getDefault().language)?.let { if (it !in out) out += it }
        return out
    }

    /** Settings > Playback > audio / subtitle language (ISO 639-1); null: the stream's own sound, the device's language */
    var wantedAudio: String?
        get() = com.thoxy.teluma.App.prefs.sv("audio_lang")
        set(v) = com.thoxy.teluma.App.prefs.setSv("audio_lang", v)
    var wantedText: String?
        get() = com.thoxy.teluma.App.prefs.sv("text_lang")
        set(v) = com.thoxy.teluma.App.prefs.setSv("text_lang", v)
    /** Teluma addition: subtitles come by themselves when the sound is in none of the viewer's languages */
    var foreignSubs: Boolean
        get() = com.thoxy.teluma.App.prefs.b("cc_foreign", false)
        set(v) = com.thoxy.teluma.App.prefs.setB("cc_foreign", v)

    /**
     * Languages to open the next stream with: the one chosen before, else the one of the settings. Without either the
     * engine goes by its own rules (the default track of the stream, then the device language), as the reference does.
     */
    fun audioLanguages(choice: TrackChoice?, wanted: String? = null): List<String> = listOfNotNull(choice?.lang ?: wanted)

    /** Subtitle languages to open the next stream with; empty = no subtitles. */
    fun textLanguages(choice: TrackChoice?, all: Boolean, system: List<String>): List<String> = when {
        choice?.off == true -> emptyList()
        choice != null -> (listOfNotNull(choice.lang) + system).distinct()
        all -> system
        else -> emptyList()
    }

    /**
     * The sound to play once the tracks are known (null: a single track, nothing to choose); [langs] = device languages.
     * [surround]: Settings > Playback > select the surround track by default; [wanted]: the audio language chosen there.
     */
    fun audio(tracks: List<Track>, choice: TrackChoice?, langs: List<String>, surround: Boolean, wanted: String? = null): Track? {
        if (tracks.size < 2) return null
        choice?.match(tracks)?.let { return it }
        // the language of the settings, the stream's default track, then the language of the device (ExoPlayer's order)
        val pool = (if (wanted == null) null else tracks.filter { it.lang == wanted }.ifEmpty { null })
            ?: tracks.filter { it.has(Track.DEFAULT) }.ifEmpty { null }
            ?: langs.firstNotNullOfOrNull { l -> tracks.filter { it.lang == l }.ifEmpty { null } } ?: tracks.take(1)
        val ordinary = pool.filter { !it.has(Track.COMMENTARY) && !it.has(Track.DESCRIBES_VIDEO) }.ifEmpty { pool }
        return if (surround) ordinary.maxByOrNull { it.channels } else ordinary.first()
    }

    /**
     * The subtitles to show once the tracks are known, null = none.
     * [all]: "show closed captions for all channels if available"; [audioLang]: language of the sound playing
     * (forced subtitles of that language are shown even when subtitles are off, as ExoPlayer does); [foreign]: subtitles
     * in the viewer's language [langs] when the sound is known to be in none of them.
     */
    fun text(tracks: List<Track>, choice: TrackChoice?, all: Boolean, langs: List<String>, audioLang: String?, foreign: Boolean = false): Track? {
        if (tracks.isEmpty()) return null
        val forced = tracks.firstOrNull { it.has(Track.FORCED) && it.lang != null && it.lang == audioLang }
        if (choice?.off == true) return forced
        choice?.match(tracks)?.let { return it }
        if (choice == null && !all) return (if (foreign && audioLang != null && audioLang !in langs)
            langs.firstNotNullOfOrNull { l -> tracks.firstOrNull { it.lang == l && !it.has(Track.FORCED) } } else null) ?: forced
        // "closed captions for all channels": the captions of the picture when the stream has them, as the reference picks
        if (choice == null) tracks.firstOrNull { it.codec == "cea608" || it.codec == "cea708" }?.let { return it }
        val ordinary = tracks.filter { !it.has(Track.FORCED) }.ifEmpty { tracks }
        return langs.firstNotNullOfOrNull { l -> ordinary.firstOrNull { it.lang == l } }
            ?: ordinary.firstOrNull { it.has(Track.DEFAULT) } ?: ordinary.first()
    }
}
