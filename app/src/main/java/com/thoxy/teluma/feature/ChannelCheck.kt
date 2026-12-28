package com.thoxy.teluma.feature

import com.thoxy.teluma.App
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.util.Http
import java.io.IOException

/**
 * "Check channels" (Teluma addition): the channels of a group are opened one after the other for a moment, to know which
 * ones send something. One stream at a time, in the account's place like any other ([Link]); a refusal of the account
 * (too many streams, a block) says nothing of the channel.
 */
class ChannelCheck(val channels: List<Channel>, private val changed: () -> Unit) {
    enum class Verdict { OK, DEAD, UNKNOWN }

    @Volatile var done = 0; private set
    @Volatile var running = false; private set
    /** the check gave up: no place among the account's streams, or the server does not answer at all */
    @Volatile var gaveUp = false; private set
    private val bad = java.util.concurrent.CopyOnWriteArrayList<Channel>()
    val dead: List<Channel> get() = bad
    @Volatile private var stop = false

    fun start() {
        if (running) return
        running = true
        Thread({
            try { work() } catch (e: Exception) { android.util.Log.w("Teluma", "channel check: $e"); gaveUp = true }
            finally { running = false; App.main.post { Link.release(HOLD); changed() } }
        }, "channel-check").start()
    }

    fun stop() { stop = true }

    private fun work() {
        var away = 0
        for (c in channels) {
            if (stop) return
            val pl = Repo.playlistOf(c)
            val g = Link.acquireBlocking(HOLD, pl, c.key, c.name, lost = { stop = true })
            if (g != Link.Grant.OK) { gaveUp = true; return }
            var v = look(c, pl)
            // the panel may still count the stream just left
            if (v == Verdict.UNKNOWN && !stop) { Thread.sleep(4_000); v = look(c, pl) }
            if (v == Verdict.DEAD) bad += c
            away = if (v == Verdict.OK) 0 else away + 1
            done++
            App.main.post(changed)
            // that many in a row: the server or the network, not the channels
            if (away >= AWAY) { gaveUp = true; bad.removeAll(channels.subList(done - away, done).toSet()); return }
            Thread.sleep(700)
        }
    }

    private fun look(c: Channel, pl: com.thoxy.teluma.data.Playlist?): Verdict {
        var conn: java.net.HttpURLConnection? = null
        return try {
            val url = Repo.resolveNow(Repo.liveUrl(c), pl ?: Repo.playlist)
            if (!url.startsWith("http", true)) return Verdict.UNKNOWN
            val h = com.thoxy.teluma.player.Playback.optsFor(c.opts ?: com.thoxy.teluma.data.StreamOpts(), pl?.let { Http.uaFor(it) })?.headers
            conn = Http.open(url.substringBefore('|'), readTimeout = 8_000, headers = h, connectTimeout = 5_000, compressed = false)
            val b = ByteArray(HEAD); var n = 0
            Http.input(conn).let { s -> while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r } }
            verdict(b, n)
        } catch (e: Http.Status) { verdict(e.code) } catch (_: IOException) { Verdict.DEAD } catch (_: IllegalStateException) { Verdict.DEAD } finally { Http.close(conn) }
    }

    companion object {
        private const val HOLD = "check"
        private const val HEAD = 188 * 40
        /** as many channels in a row without an answer */
        const val AWAY = 12

        internal fun verdict(code: Int) = if (code in setOf(401, 403, 407, 429, 456, 458, 509) || code in 460..470) Verdict.UNKNOWN else Verdict.DEAD

        /** the first [n] bytes a channel sent: a transport stream, a playlist with something in it, any other media; not a page or nothing */
        internal fun verdict(b: ByteArray, n: Int): Verdict {
            if (n < 16) return Verdict.DEAD
            val t = String(b, 0, minOf(n, 2048), Charsets.ISO_8859_1).trimStart('\u00EF', '\u00BB', '\u00BF', ' ', '\n', '\r')
            if (t.startsWith("#EXTM3U")) return if (String(b, 0, n, Charsets.ISO_8859_1).lineSequence().any { it.isNotBlank() && !it.startsWith("#") }) Verdict.OK else Verdict.DEAD
            if (t.startsWith("<!DOCTYPE", true) || t.startsWith("<html", true) || t.startsWith("{")) return Verdict.DEAD
            return Verdict.OK
        }
    }
}
