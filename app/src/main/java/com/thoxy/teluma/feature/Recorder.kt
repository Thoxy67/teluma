package com.thoxy.teluma.feature

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Connections
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.util.Http
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.URL

/** Records live streams to files: plain copy for MPEG-TS, segment by segment for HLS. */
object Recorder {
    private val running = HashMap<Long, Thread>()
    val listeners = ArrayList<() -> Unit>()

    /** like the reference (Download/<app>/Recordings): Download/Teluma/Recordings, used until another one is chosen */
    @Suppress("DEPRECATION")
    fun defaultDir(ctx: Context): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Teluma/Recordings")

    /** folder of the app, when neither the chosen folder nor the default one can be written to */
    private fun appDir(ctx: Context): File = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: ctx.filesDir, "recordings")

    private fun writable(f: File) = try { (f.isDirectory || f.mkdirs()) && f.canWrite() } catch (_: Throwable) { false }

    /** Settings > Recording > Recordings folder, else the default one, else the folder of the app. */
    fun dir(ctx: Context): File {
        val chosen = App.prefs.recDir
        if (chosen.isNotEmpty() && !NetStorage.isNet(chosen)) File(chosen).let { if (writable(it)) return it }
        defaultDir(ctx).let { if (writable(it)) return it }
        return appDir(ctx).apply { mkdirs() }
    }

    /** the recordings folder as chosen: a network storage's folder (net://…, not checked here) or [dir] */
    fun place(ctx: Context): String = App.prefs.recDir.takeIf { NetStorage.isNet(it) && NetStorage.serverOf(it) != null } ?: dir(ctx).path

    /** what the folder row shows */
    fun label(ctx: Context): String = NetStorage.label(place(ctx))

    /**
     * The address the player gets for a done recording, or null when its file is missing: a file of the device as it
     * is; one on a network storage through [RecordingProvider] (a seekable file descriptor reading the share).
     */
    fun playUrl(ctx: Context, r: Db.Recording): String? {
        val f = r.file ?: return null
        if (NetStorage.isNet(f)) return if (r.size > 0 && NetStorage.serverOf(f) != null) RecordingProvider.uri(ctx, r.id).toString() else null
        return File(f).takeIf { it.isFile && it.length() > 0 }?.toURI()?.toString()
    }

    fun isRunning(id: Long) = synchronized(running) { id in running }
    val activeCount get() = synchronized(running) { running.size }

    /** Starts now and stops at the end of [p] (+ margin), or after one hour without EPG; [done] runs on the UI thread once started. */
    fun recordNow(ctx: Context, c: Channel, p: Program?, done: () -> Unit) {
        // the channel's own playlist, not the primary one: the recording takes its place among that account's streams
        val own = (Repo.playlistOf(c) ?: return).id
        // the account's streams are all taken by other recordings, multiview screens or the linked devices
        Repo.playlistOf(c)?.let { cp -> if (!Link.room(cp)) { message(Connections.refusal(Link.limitOf(Link.acct(cp), cp))); return } }
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val stop = (p?.stop ?: (now + 3_600_000L)) + App.prefs.recordAfter * 60_000L
        App.io.execute {
            val id = App.db.addRecording(own, c.key, c.name, p?.title ?: c.name, now, stop, Repo.liveUrl(c))
            App.main.post { start(app, id); done() }
        }
    }

    /** Records [p] when it airs (one minute early); [done] runs on the UI thread once the alarm is set. */
    fun schedule(ctx: Context, c: Channel, p: Program, done: () -> Unit) {
        val own = (Repo.playlistOf(c) ?: return).id
        val app = ctx.applicationContext
        val before = App.prefs.recordBefore * 60_000L
        App.io.execute {
            val id = App.db.addRecording(own, c.key, c.name, p.title, p.start - before, p.stop + App.prefs.recordAfter * 60_000L, Repo.liveUrl(c))
            AlarmReceiver.set(app, AlarmReceiver.ACTION_RECORD, id, p.start - before)
            App.main.post(done)
            notifyChanged()
        }
    }

    /** Stops it if it runs, cancels its alarm, deletes the row and the file; [done] runs on the UI thread. */
    fun delete(ctx: Context, r: Db.Recording, done: () -> Unit) {
        stop(r.id)
        AlarmReceiver.cancel(ctx.applicationContext, AlarmReceiver.ACTION_RECORD, r.id)
        App.io.execute { r.file?.let { if (NetStorage.isNet(it)) NetStorage.delete(it) else File(it).delete() }; App.db.deleteRecording(r.id); App.main.post(done); notifyChanged() }
    }

    fun all(done: (List<Db.Recording>) -> Unit) {
        App.io.execute { val l = App.db.recordings(); App.main.post { done(l) } }
    }

    fun scheduleAll(ctx: Context) {
        App.io.execute {
            val now = System.currentTimeMillis()
            for (r in App.db.recordings()) {
                if (r.state == Db.Recording.SCHEDULED && r.stop > now) {
                    if (r.start <= now) App.main.post { start(ctx, r.id) } else AlarmReceiver.set(ctx, AlarmReceiver.ACTION_RECORD, r.id, r.start)
                } else if (r.state == Db.Recording.RUNNING && !isRunning(r.id)) {
                    // the process was stopped while it recorded: it goes on in the same file until its end (the reference keeps recording)
                    App.db.updateRecording(r.id, if (r.stop > now) Db.Recording.SCHEDULED else Db.Recording.DONE)
                    if (r.stop > now) App.main.post { start(ctx, r.id) }
                }
            }
        }
    }

    fun fire(ctx: Context, id: Long) = start(ctx, id)

    fun start(ctx: Context, id: Long) {
        if (isRunning(id)) return
        val t = Thread({ run(ctx.applicationContext, id) }, "rec-$id")
        synchronized(running) { running[id] = t }
        try {
            ctx.startForegroundService(Intent(ctx, RecordService::class.java))
        } catch (_: Throwable) { /* background start refused: the app process keeps recording while alive */ }
        t.start()
        notifyChanged()
    }

    /** The recording of [channelKey] that runs now, if any (the Record key stops it). */
    fun runningFor(channelKey: String, done: (Db.Recording?) -> Unit) {
        val ids = synchronized(running) { running.keys.toList() }
        if (ids.isEmpty()) { done(null); return }
        App.io.execute { val r = App.db.recordings().firstOrNull { it.id in ids && it.ch == channelKey }; App.main.post { done(r) } }
    }

    fun stop(id: Long) { synchronized(running) { running.remove(id) }?.interrupt(); notifyChanged() }

    private fun notifyChanged() = App.main.post { listeners.toList().forEach { it() } }

    private fun run(ctx: Context, id: Long) {
        val r = App.db.recordings().firstOrNull { it.id == id }
        if (r == null) { synchronized(running) { running.remove(id) }; return }
        // Teluma addition: the recording takes its place among its account's streams before it opens (this device's
        // and the linked devices': feature/link/Link.acquire). Other recordings, multiview screens or devices that take
        // them all leave this one undone, with a message; the channel playing in this app gives its own place
        val hold = "rec:$id"
        val pl = App.db.playlists().firstOrNull { it.id == r.pl }
        // its playlist was deleted since: its stream would open with no place among the account's
        if (pl == null) { failed(ctx, id); return }
        // stopped or deleted while it waited for its place: nothing to say
        val g = try { Link.acquireBlocking(hold, pl, r.ch, r.title, lost = { stop(id) }, yielded = { message(ctx.getString(R.string.conn_rec_warn)) }) }
            catch (_: InterruptedException) { failed(ctx, id); return }
        if (g != Link.Grant.OK) {
            failed(ctx, id)
            message(if (g == Link.Grant.FULL) Connections.refusal(Link.limitOf(Link.acct(pl), pl)) else ctx.getString(R.string.link_unreachable))
            return
        }
        try { record(ctx, id, r, pl) } finally { App.main.post { Link.release(hold) } }
    }

    /** The recording [id] did not open its stream. */
    private fun failed(ctx: Context, id: Long) {
        App.db.updateRecording(id, Db.Recording.FAILED)
        synchronized(running) { running.remove(id) }
        notifyChanged()
        if (activeCount == 0) ctx.stopService(Intent(ctx, RecordService::class.java))
    }

    /** Short notice on screen (from any thread; nothing when the app has no window) */
    private fun message(text: String) = App.main.post { android.widget.Toast.makeText(App.app, text, android.widget.Toast.LENGTH_LONG).show() }

    /** counts what is written, for the size shown while it records */
    private class Counting(out: OutputStream, var size: Long) : FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); size += len }
        override fun write(b: Int) { out.write(b); size++ }
    }

    private fun record(ctx: Context, id: Long, r: Db.Recording, rpl: Playlist) {
        val safe = (r.chName + " " + r.title).replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(80)
        val name = "%tY%<tm%<td-%<tH%<tM %s.ts".format(r.start.coerceAtLeast(System.currentTimeMillis() - 60_000), safe)
        // a recording started again after the process stopped goes on in its file; else a new file in the folder,
        // on the network storage when one is chosen (the device's folder when it cannot be reached)
        var place = r.file?.takeIf { if (NetStorage.isNet(it)) NetStorage.serverOf(it) != null else File(it).exists() }
        var out: Counting? = null
        if (place == null) {
            val dir = place(ctx)
            if (NetStorage.isNet(dir)) try {
                place = NetStorage.join(dir, name)
                out = Counting(NetStorage.write(place, append = false), 0)
            } catch (_: Throwable) { place = null; message(ctx.getString(R.string.net_failed, ctx.getString(R.string.net_unreachable, NetStorage.label(dir)))) }
            if (place == null) place = File(dir(ctx), name).path
        }
        val p: String = place!!
        App.db.updateRecording(id, Db.Recording.RUNNING, p, 0)
        notifyChanged()
        try {
            if (out == null) out = if (NetStorage.isNet(p)) Counting(NetStorage.write(p, append = true), r.size.coerceAtLeast(0))
                else Counting(FileOutputStream(p, true), File(p).length())
        } catch (_: Throwable) {}
        val o = out
        if (o != null) try {
            o.use {
                val until = r.stop
                // the channel as its playlist has it now, read from the database: the alarm may have started the app with no
                // list loaded. Gone from the list: the address kept when the recording was planned
                val c = App.db.channel(r.pl, r.ch)
                val live = c?.let { Repo.liveUrl(it) } ?: r.url
                // a Stalker channel gets its address now, not when the recording was planned
                val url = Repo.resolveNow(live, rpl)
                // what the player sends: the channel's headers (Referer, Cookie...), and its playlist's user agent when it has none
                val h = com.thoxy.teluma.player.Playback.optsFor(c?.opts ?: com.thoxy.teluma.data.StreamOpts(), Http.uaFor(rpl))?.headers?.takeIf { it.isNotEmpty() }
                // the portal's keep-alive while the recording runs, whatever the player does
                Repo.playing("rec:$id", live, rpl)
                if (url.substringBefore('?').endsWith(".m3u8", true) || plain(url, o, until, id, h)) hls(url, o, until, id, h)
            }
        } catch (_: Throwable) {} finally { Repo.playing("rec:$id", null, null) }
        val size = if (NetStorage.isNet(p)) o?.size ?: 0 else File(p).length()
        val ok = size > 0
        // stopped before its end: the recording ends when it was stopped (reference: "01:49 — 01:54, 6 min")
        val end = System.currentTimeMillis().takeIf { it < r.stop } ?: -1L
        App.db.updateRecording(id, if (ok) Db.Recording.DONE else Db.Recording.FAILED, p, size, end)
        synchronized(running) { running.remove(id) }
        notifyChanged()
        if (activeCount == 0) ctx.stopService(Intent(ctx, RecordService::class.java))
    }

    private fun alive(id: Long, until: Long) = isRunning(id) && System.currentTimeMillis() < until && !Thread.currentThread().isInterrupted

    /**
     * How long to wait before connecting again after the [attempt]-th failure in a row ([code]: the HTTP status, null for
     * a network error); null: give up. A refusal of the account (401, 403, 404, 410) is not asked again and again (panels
     * count the attempts and ban the line); "too many connections" and network errors back off up to a minute.
     */
    fun nextDelay(code: Int?, attempt: Int): Long? = when (code) {
        401, 403, 404, 410 -> if (attempt >= 3) null else 5_000L * attempt
        else -> minOf(60_000L, 2_000L shl (attempt - 1).coerceIn(0, 5))
    }

    /** a connection that brought this much was a real stream: the next failure starts the count again */
    const val GOOD_BYTES = 4L shl 20

    /**
     * How long to wait after the server ended the stream by itself, having sent [got] bytes ([attempt]: the short
     * connections in a row, this one included). A real stream cut is opened again soon; an empty answer or the short
     * clip of a panel at its limit is asked for less and less often.
     */
    fun endDelay(got: Long, attempt: Int): Long = if (got >= GOOD_BYTES) 500L else nextDelay(null, attempt) ?: 60_000L

    private fun hostOf(url: String) = try { URL(url).host } catch (_: Throwable) { "" }

    /** Copies the stream until the end of the recording. True, with nothing written, when [url] is an HLS playlist without its name. */
    private fun plain(url: String, out: Counting, until: Long, id: Long, headers: Map<String, String>?): Boolean {
        val buf = ByteArray(188 * 512)
        var written = 0L
        var attempt = 0
        val host = hostOf(url)
        while (alive(id, until)) {
            var got = 0L
            try {
                // never beside a connection this device is closing to that server (the player that gave its place to
                // this recording, or this recording's own last one)
                com.thoxy.teluma.player.ConnGate.settle(host, com.thoxy.teluma.player.ConnGate.SCARCE_WAIT_MS)
                val c = Http.open(url, 30_000, headers, compressed = false)
                try {
                    Http.body(c).use { i ->
                        while (alive(id, until)) {
                            val n = i.read(buf); if (n < 0) break
                            if (got == 0L && n >= 7 && String(buf, 0, 7, Charsets.ISO_8859_1) == "#EXTM3U") return true
                            out.write(buf, 0, n); written += n; got += n
                            if (got >= GOOD_BYTES) attempt = 0
                            if (written > 8 shl 20) { App.db.updateRecording(id, Db.Recording.RUNNING, size = out.size); written = 0 }
                        }
                    }
                } finally {
                    com.thoxy.teluma.player.ConnGate.leaving(host); Http.close(c); com.thoxy.teluma.player.ConnGate.left(host)
                }
                if (alive(id, until)) Thread.sleep(endDelay(got, ++attempt))
            } catch (e: Throwable) {
                if (!alive(id, until)) break
                val d = nextDelay((e as? Http.Status)?.code, ++attempt) ?: break
                Thread.sleep(d)
            }
        }
        return false
    }

    private fun hls(url: String, out: Counting, until: Long, id: Long, headers: Map<String, String>?) {
        var media = url
        val seen = LinkedHashSet<String>()
        var attempt = 0
        com.thoxy.teluma.player.ConnGate.settle(hostOf(url), com.thoxy.teluma.player.ConnGate.SCARCE_WAIT_MS)
        while (alive(id, until)) {
            val text = try { Http.stream(media, headers).use { it.readBytes().toString(Charsets.UTF_8) } } catch (e: Throwable) {
                Thread.sleep(nextDelay((e as? Http.Status)?.code, ++attempt) ?: return); continue
            }
            attempt = 0
            val lines = text.lines().map { it.trim() }
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                // master playlist: take the variant with the highest bandwidth
                var best = 0L; var bestUri: String? = null
                for ((i, l) in lines.withIndex()) if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val uri = lines.getOrNull(i + 1)?.takeIf { !it.startsWith("#") }
                    if (uri != null && bw >= best) { best = bw; bestUri = uri }
                }
                media = URL(URL(media), bestUri ?: return).toString(); continue
            }
            var target = 6
            for (l in lines) {
                if (l.startsWith("#EXT-X-TARGETDURATION:")) target = l.substringAfter(':').toIntOrNull() ?: 6
                if (l.isEmpty() || l.startsWith("#")) continue
                val seg = URL(URL(media), l).toString()
                if (!seen.add(seg)) continue
                if (!alive(id, until)) return
                try { Http.stream(seg, headers, media = true).use { it.copyTo(out) } } catch (_: Throwable) {}
                while (seen.size > 500) seen.remove(seen.first())
            }
            App.db.updateRecording(id, Db.Recording.RUNNING, size = out.size)
            if (lines.any { it.startsWith("#EXT-X-ENDLIST") }) return
            Thread.sleep(target * 500L)
        }
    }
}

/** Keeps the process alive while recordings run (foreground, data sync). */
class RecordService : Service() {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(base))
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel("rec", getString(R.string.recordings), NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "rec").setSmallIcon(R.drawable.ic_tv).setContentTitle(getString(R.string.recording_running)).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(7, n)
        if (Recorder.activeCount == 0) stopSelf()
        return START_NOT_STICKY
    }
}
