package com.thoxy.teluma.bridge

import android.os.SystemClock
import com.thoxy.teluma.App
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.player.Engine
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.ui.MainActivity

/**
 * Watches the app from the main thread (every 50 ms while a stream opens, 250 ms otherwise) and turns what changes into
 * structured events: the playback state (IDLE LOADING READY BUFFERING PAUSED ERROR), time to first frame and
 * rebuffers, the screen on top and its panels, the updates' status line. The `playing` state field reads from here.
 */
object Watch {
    @Volatile var state = "IDLE"; private set
    private var item: Playing? = null
    private var itemAt = 0L
    private var stateAt = 0L
    @Volatile var ttff: Long? = null; private set
    @Volatile var rebuffers = 0; private set
    @Volatile var rebufferMs = 0L; private set
    @Volatile var lastError: String? = null; private set
    private var readyOnce = false
    private var screenSig: String? = null
    private var syncStatus: String? = null

    fun start() {
        App.main.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            try { sample() } catch (_: Throwable) {}
            App.main.postDelayed(this, if (state == "LOADING" || state == "BUFFERING") 50 else 250)
        }
    }

    private fun sample() {
        val a = MainActivity.current
        val now = SystemClock.elapsedRealtime()
        val p = a?.playing
        if (p !== item) {
            item = p; itemAt = now; ttff = null; readyOnce = false; rebuffers = 0; rebufferMs = 0
            Events.event("item", linkedMapOf("kind" to p?.let { kind(it.kind) }, "title" to p?.title, "ch" to p?.channel?.key, "engine" to a?.engineName))
        }
        val s = when {
            p == null -> "IDLE"
            a.error != null -> "ERROR"
            a.buffering -> if (readyOnce) "BUFFERING" else "LOADING"
            a.engine?.isPlaying == false -> if (readyOnce) "PAUSED" else "LOADING"
            else -> "READY"
        }
        if (s != state) {
            val from = state; val held = now - stateAt
            state = s; stateAt = now
            if (s == "READY" && !readyOnce) { readyOnce = true; ttff = now - itemAt }
            if (from == "BUFFERING") rebufferMs += held
            if (s == "BUFFERING") rebuffers++
            if (s == "ERROR") lastError = a?.error
            Events.event("play", linkedMapOf("state" to s, "from" to from, "after" to held, "ttff" to (if (s == "READY" && rebuffers == 0) ttff else null), "err" to (if (s == "ERROR") a?.error else null)))
        }
        // the screen on top, the panels over it, the windows
        if (a != null) {
            val panels = Ui.panels(a).filter { it.owner === a.top }.map { Ui.panelTitle(it) }
            val sig = "${a.top?.javaClass?.simpleName}|$panels"
            if (sig != screenSig) { screenSig = sig; Events.event("screen", linkedMapOf("top" to a.top?.javaClass?.simpleName, "panels" to panels)) }
        }
        val st = Repo.status
        if (st != syncStatus) { syncStatus = st; Events.event("sync", linkedMapOf("status" to (st ?: "idle"), "busy" to Repo.busy)) }
    }

    fun kind(k: Int) = when (k) { Playing.LIVE -> "live"; Playing.CATCHUP -> "catchup"; else -> "vod" }

    /** The `playing` field (main thread). */
    fun playing(reveal: Boolean): Map<String, Any?> {
        val a = MainActivity.current ?: return linkedMapOf("state" to "IDLE", "app" to "no activity")
        val p = a.playing ?: return linkedMapOf("state" to state)
        val e = a.engine
        val m = linkedMapOf<String, Any?>(
            "state" to state, "kind" to kind(p.kind), "title" to p.title, "ch" to p.channel?.key, "chName" to p.channel?.name,
            "group" to p.group?.name, "pl" to p.channel?.pl?.takeIf { it != 0L }, "url" to Mask.url(p.url, reveal),
            "engine" to (e?.name ?: a.engineName), "pos" to e?.position, "dur" to e?.duration?.takeIf { it > 0 },
            "err" to a.error, "errCode" to a.errorCode.takeIf { it != 0 }, "attempt" to a.errorAttempt.takeIf { it != 0 },
            "ttff" to ttff, "rebuf" to rebuffers.takeIf { it > 0 }, "rebufMs" to rebufferMs.takeIf { it > 0 },
            "for" to (SystemClock.elapsedRealtime() - itemAt), "via" to p.via, "fallback" to p.fallbackOf?.key,
        )
        if (e != null) m["stats"] = stats(e)
        return m
    }

    /** buffer, bitrate, dropped frames, picture size: from the engine itself */
    fun stats(e: Engine): Map<String, Any?> = try {
        when (e.name) {
            "mpv" -> {
                val mpv = Ui.fieldOf(e, "mpv")
                fun prop(kind: String, name: String): Any? = try { mpv?.javaClass?.getMethod("getProperty$kind", String::class.java)?.invoke(mpv, name) } catch (_: Throwable) { null }
                linkedMapOf(
                    "buf" to (prop("Double", "demuxer-cache-duration") as? Double)?.let { (it * 1000).toLong() },
                    "kbps" to (prop("Int", "video-bitrate") as? Int)?.let { it / 1000 },
                    "drop" to ((prop("Int", "frame-drop-count") as? Int ?: 0) + (prop("Int", "decoder-frame-drop-count") as? Int ?: 0)),
                    "w" to prop("Int", "video-params/w"), "h" to prop("Int", "video-params/h"),
                    "fps" to e.frameRate.takeIf { it > 0 }, "hw" to prop("String", "hwdec-current"),
                )
            }
            else -> {
                val pl = Ui.fieldOf(e, "player") as? androidx.media3.exoplayer.ExoPlayer
                if (pl == null) emptyMap() else linkedMapOf(
                    "buf" to pl.totalBufferedDuration,
                    "kbps" to (pl.videoFormat?.bitrate?.takeIf { it > 0 } ?: pl.videoFormat?.averageBitrate?.takeIf { it > 0 })?.let { it / 1000 },
                    "drop" to pl.videoDecoderCounters?.droppedBufferCount,
                    "w" to pl.videoSize.width.takeIf { it > 0 }, "h" to pl.videoSize.height.takeIf { it > 0 },
                    "fps" to e.frameRate.takeIf { it > 0 }, "vcodec" to pl.videoFormat?.sampleMimeType, "acodec" to pl.audioFormat?.sampleMimeType,
                    "exo" to pl.playbackState,
                )
            }
        }
    } catch (t: Throwable) { mapOf("error" to t.toString()) }
}
