package com.thoxy.teluma.player

import android.content.Context
import android.view.View
import android.widget.FrameLayout

/**
 * One subtitle cue to draw: a text (with its styling spans) or a picture, placed in the video like ExoPlayer's Cue
 * ([UNSET] = not given: the bottom centre).
 */
class Sub(
    val text: CharSequence? = null,
    val bitmap: android.graphics.Bitmap? = null,
    /** fraction of the height (or a line number when [lineIsNumber]) */
    val line: Float = UNSET,
    val lineIsNumber: Boolean = false,
    /** 0 start, 1 middle, 2 end */
    val lineAnchor: Int = 0,
    /** fraction of the width */
    val position: Float = UNSET,
    val positionAnchor: Int = 1,
    /** width as a fraction of the video width */
    val size: Float = UNSET,
    /** picture height as a fraction of the video height */
    val bitmapHeight: Float = UNSET,
    val align: android.text.Layout.Alignment? = null,
    /** box behind the whole cue (CEA-708 windows), null = the caption style's */
    val windowColor: Int? = null,
) {
    companion object { const val UNSET = -Float.MAX_VALUE }
}

/** A subtitle file next to the video (a Jellyfin external subtitle): offered as a track of the stream. */
class SideSub(val url: String, val lang: String?, val title: String?, /** srt, ass, ssa, vtt */ val format: String)

/** What the UI needs from a player: ExoPlayer and mpv implement it. */
/** what a relayed stream waits for more than the settings say, at first ([Engine.relayed]) */
const val RELAY_START_EXTRA_MS = 1_500L
/** the most a relayed stream waits for before it starts again after stalls */
const val RELAY_MAX_WAIT_MS = 8_000L

interface Engine {
    val view: View
    var listener: Listener?
    val name: String

    /** [opts]: headers (user agent included), DRM and manifest type the playlist gives the stream; null = none. */
    fun play(url: String, opts: com.thoxy.teluma.data.StreamOpts?, startMs: Long = 0)
    fun stop()
    fun pause()
    fun resume()
    val isPlaying: Boolean
    /** Does nothing, except back to the start, when the stream cannot be sought in ([canSeek]). */
    fun seekTo(ms: Long)
    /**
     * false: the server gives the file in one go, without its length nor any part asked for: only its start can be
     * asked again. True while it is not known yet.
     */
    val canSeek: Boolean get() = true
    val position: Long
    val duration: Long
    /** type: TRACK_AUDIO / TRACK_TEXT / TRACK_VIDEO, in the order of the stream */
    fun tracks(type: Int): List<Track>
    /** the chapters the file says it has, tidied ([Chapters.tidy]); empty without */
    fun chapters(): List<Chapter> = emptyList()
    /** id null = off (subtitles) */
    fun selectTrack(type: Int, id: String?)
    /**
     * Languages (ISO 639-1) to pick first when the next stream opens, before [Listener.onTracksChanged] says what it has:
     * no flash of another sound. Empty [text] = no subtitles.
     */
    fun prefer(audio: List<String>, text: List<String>)
    /** true: the engine draws the subtitles into the picture itself (mpv); false: they come as [Listener.onCues] */
    val drawsSubtitles: Boolean
    fun info(): String
    /** short stream badges: resolution class, frame rate, audio layout (HD · 25 FPS · STEREO) */
    fun badges(): List<String>
    var volume: Float
    /** video frame rate when known (for auto frame rate), 0 otherwise */
    val frameRate: Float
    /** HTTP status of the last refused request (404, 403...), 0 when the error was something else */
    val lastHttpCode: Int get() = 0
    /** What plays next is an archive (catch-up): a finished recording, never a live stream (see [HlsSeal]). */
    var archive: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /**
     * The address is good for one connection (a Stalker temporary link): the engine must not open it again on an
     * error, the caller asks the provider for a new one ([Playback]).
     */
    var singleUse: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /**
     * The account takes the next stream while the last one's connection is still closing (it allows more connections
     * than are in use): the next [play] does not wait for that ([ConnGate]). False when unknown.
     */
    var overlapOk: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /** connections of the stream before this one are still open (an overlapping zap: [overlapOk]) */
    val overlapping: Boolean get() = false
    /**
     * The account allows one or two streams at once: a load that times out or gets no answer is not tried again by
     * the engine itself (a panel at its limit holds the request; each new try is one more connection for it). The
     * player tries again at the pace of an account busy with its connections ([Retry]).
     */
    var scarce: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /**
     * The stream comes through a linked device's relay: it cannot be read faster than it is produced, so the margin
     * it starts with is all it has against a Wi-Fi hiccup. The engine waits [RELAY_START_EXTRA_MS] more stream before
     * it starts (and after a stall), raised after each stall of the stream up to [RELAY_MAX_WAIT_MS] in all.
     */
    var relayed: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /**
     * What plays next is live TV: it has no end, whatever length its server gives (some make one up, and the end of
     * the stream is then looked for instead of its start).
     */
    var live: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") v) {}
    /** how long no picture has come while the stream plays and its pictures are on screen (ms); 0: all is well, or not known */
    val frozenMs: Long get() = 0
    /** where the last picture shown is in the stream (ms), -1 when not known: [position] can run on after the pictures ended */
    val pictureMs: Long get() = -1
    /** stream read ahead of what plays (ms), 0 when not known */
    val aheadMs: Long get() = 0
    /**
     * A new video surface for the next stream when the current one has shown a picture (another film, live TV left
     * for a film): no last picture of the previous stream goes back on screen, and its HDR mode with it. Returns true
     * when [view] changed (to be put on screen in place of the old one).
     */
    fun freshSurface(): Boolean = false
    /** Subtitle files to offer with the stream the next [play] opens (empty: none). */
    fun sideSubtitles(subs: List<SideSub>) {}
    /**
     * Adds a subtitle file of the device ([path], SubRip) to what plays and shows it (online subtitles, Teluma
     * addition); false when the engine cannot.
     */
    fun addSubtitle(path: String, lang: String?, label: String?): Boolean = false
    /**
     * The subtitle file added by [addSubtitle] that is shown now, when the sound can be compared with it ([listen]);
     * null: none, or the sound is passed on undecoded, or this engine cannot.
     */
    val fileToSync: String? get() = null
    /** The decoded sound goes to [meter] too, as it is played; null: no more. */
    fun listen(meter: VoiceMeter?) {}
    /** ms, positive = audio later; returns false when the engine cannot do it */
    fun setAudioDelay(ms: Int): Boolean
    /** ms, positive = subtitles later; returns false when the engine cannot do it */
    fun setSubtitleDelay(ms: Int): Boolean = false
    /** what the stream brings, in bits per second over the last seconds (0: not known) */
    val bitsPerSecond: Long get() = 0
    /** the picture is sent to the screen in HDR */
    val hdr: Boolean get() = false
    /** what is written for the hard of hearing leaves the subtitles the engine draws itself ([SdhFilter] for the others) */
    fun filterSdh(on: Boolean) {}
    /** the lines of the statistics over the picture ([info] and what the engine measures) */
    fun stats(): List<String> = listOf(info())
    /** playback speed (1 = normal); returns false when the engine cannot change it */
    fun setSpeed(speed: Float): Boolean = false
    /**
     * The sound [boostDb] louder than the stream's (softer below 0), and its loud and quiet passages brought closer
     * ([night]); returns false when this engine cannot do the second.
     */
    fun setSound(boostDb: Int, night: Boolean): Boolean = false
    /**
     * Pictures off (false) while only the sound is wanted (app in the background), back on (true): the stream goes on
     * without being opened again. Does nothing for an engine that cannot.
     */
    fun setVideoEnabled(on: Boolean) {}
    fun release()

    interface Listener {
        fun onBuffering(b: Boolean)
        fun onVideoSize(w: Int, h: Int)
        /** format = the stream plays but this engine cannot decode it (worth trying the other one) */
        fun onError(msg: String, format: Boolean)
        fun onEnded()
        fun onCues(cues: List<Sub>) {}
        /** The tracks of the stream are known, or changed (another one was selected). */
        fun onTracksChanged() {}
        /** [chapters] are known, or changed. */
        fun onChapters() {}
        /** The stream plays but this engine has no decoder for its sound and / or its picture. */
        fun onUnsupportedTracks(audio: Boolean, video: Boolean) {}
        /** The stream cannot be shown on this device by any engine ([msg] says why): no retry, no other engine. */
        fun onUnplayable(msg: String) {}
        /** The certificate of the stream's server was refused: asking again changes nothing. */
        fun onCertificate() = onUnplayable(Fault.CERTIFICATE_REFUSED)
        /**
         * The sound to start [tracks] on, asked by an engine before the stream plays (any thread); null: the engine's own
         * pick. Saves starting on one sound and switching to another a moment later.
         */
        fun startAudio(tracks: List<Track>): Track? = null
    }

    companion object {
        fun badgesOf(height: Int, fps: Float, channels: Int): List<String> = listOfNotNull(
            when { height >= 2000 -> "4K"; height >= 1000 -> "FHD"; height >= 700 -> "HD"; height > 0 -> "SD"; else -> null },
            if (fps > 1f) "%.0f FPS".format(fps) else null,
            // the words in the app's language, capitals ("STÉRÉO" in French), as the reference shows them
            when (channels) { 1 -> word(com.thoxy.teluma.R.string.p_mono); 2 -> word(com.thoxy.teluma.R.string.p_stereo); 6 -> "5.1"; 8 -> "7.1"; 0 -> null; else -> "${channels}CH" },
        )
        private fun word(id: Int): String = try {
            val r = com.thoxy.teluma.App.app.resources
            r.getString(id).uppercase(r.configuration.locales[0])
        } catch (_: Throwable) { if (id == com.thoxy.teluma.R.string.p_mono) "MONO" else "STEREO" }
        const val TRACK_VIDEO = 0
        const val TRACK_AUDIO = 1
        const val TRACK_TEXT = 2
        const val EXO = 0
        const val MPV = 1

        /**
         * false for schemes only mpv (ffmpeg) opens: rtsp, rtmp, rtp, mms, srt..., and for files in a container
         * ExoPlayer has no reader for ([MPV_CONTAINERS]): it would fail on them twice (as a file, then as HLS) before
         * mpv got them.
         */
        fun exoCanOpen(url: String): Boolean {
            val i = url.indexOf("://")
            // the name of the file, without the host (a .rm domain is not a RealMedia file) nor the query
            val path = if (i > 0) url.substring(i + 3).substringAfter('/', "") else url
            val ext = path.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()
            if (ext in MPV_CONTAINERS) return false
            if (i <= 0) return true // plain file path
            return when (url.substring(0, i).lowercase()) { "http", "https", "file", "content", "udp", "asset", "data", "android.resource", "rawresource" -> true; else -> false }
        }

        /**
         * File name endings of the containers Media3 has no extractor for and ffmpeg has a demuxer for: Windows Media
         * (ASF), RealMedia, Ogg with pictures (ExoPlayer reads the sound of an Ogg file only: it would play without
         * its picture), MXF, WTV, NUT.
         */
        private val MPV_CONTAINERS = setOf("wmv", "asf", "wma", "rm", "rmvb", "ogv", "ogm", "mxf", "wtv", "nut")

        fun create(ctx: Context, type: Int): Engine = if (type == MPV) MpvEngine(ctx) else ExoEngine(ctx)
    }
}

/** Holds the video surface and sizes it for the chosen aspect mode. */
class VideoFrame(ctx: Context) : FrameLayout(ctx) {
    var videoW = 0; private set
    var videoH = 0; private set
    var mode = 0
        set(v) { field = v; requestLayout() }
    private var child: View? = null

    private val curtain = View(ctx).apply { setBackgroundColor(0xFF000000.toInt()); visibility = GONE }

    init { setBackgroundColor(0xFF000000.toInt()); addView(curtain, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }

    /** Where the picture is, in this view (null before the first layout). */
    fun pictureRect(): android.graphics.Rect? = child?.let { if (it.width > 0) android.graphics.Rect(it.left, it.top, it.right, it.bottom) else null }

    /** Black over the video surface (between two channels). */
    fun blank(on: Boolean) { curtain.visibility = if (on) VISIBLE else GONE }

    fun attach(v: View) {
        child?.let { removeView(it) }
        child = v
        addView(v, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        videoW = 0; videoH = 0
    }

    fun setVideoSize(w: Int, h: Int) {
        if (w == videoW && h == videoH) return
        videoW = w; videoH = h; requestLayout()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val fw = r - l; val fh = b - t
        curtain.layout(0, 0, fw, fh)
        val v = child ?: return
        if (videoW <= 0 || videoH <= 0 || fw <= 0 || fh <= 0) { v.layout(0, 0, fw, fh); return }
        // modes: 0 normal (fit), 1 zoom (crop), 2 full (stretch), 3 16:9, 4 4:3, 5 zoom for 2.35:1 pictures, 6 reduced, 7 2.35:1
        val va = when (mode) { 3 -> 16f / 9; 4 -> 4f / 3; 7 -> 2.35f; else -> videoW.toFloat() / videoH }
        val fa = fw.toFloat() / fh
        var w: Int; var h: Int
        when (mode) {
            2 -> { w = fw; h = fh }
            1 -> if (va > fa) { h = fh; w = (fh * va).toInt() } else { w = fw; h = (fw / va).toInt() }
            // a 2.35:1 picture inside the frame fills the height
            5 -> { val z = (2.35f / va).coerceAtLeast(1f); if (va > fa) { w = (fw * z).toInt(); h = (fw * z / va).toInt() } else { h = (fh * z).toInt(); w = (fh * z * va).toInt() } }
            6 -> if (va > fa) { w = (fw * 0.9f).toInt(); h = (fw * 0.9f / va).toInt() } else { h = (fh * 0.9f).toInt(); w = (fh * 0.9f * va).toInt() }
            else -> if (va > fa) { w = fw; h = (fw / va).toInt() } else { h = fh; w = (fh * va).toInt() }
        }
        val x = (fw - w) / 2; val y = (fh - h) / 2
        v.layout(x, y, x + w, y + h)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        child?.measure(MeasureSpec.makeMeasureSpec(measuredWidth * 2, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(measuredHeight * 2, MeasureSpec.AT_MOST))
    }
}
