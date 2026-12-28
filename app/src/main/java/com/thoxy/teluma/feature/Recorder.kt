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
import java.io.OutputStream
import java.util.Locale

/**
 * Records live streams to files: when, on which account's place, and what becomes of the row. The stream itself is
 * [RecordStream], the file or files [RecordFile].
 */
object Recorder {
    /** One recording at work, on its own thread, from [start] to the last byte written. */
    private class Job(val id: Long) {
        lateinit var thread: Thread
        /** stopped by the user, or deleted */
        @Volatile var stopped = false; private set
        /** its place among the account's streams was taken back */
        @Volatile var lost = false
        private var stream: RecordStream? = null
        private val lock = Object()
        private var waiting = false

        fun stop() {
            val s = synchronized(lock) {
                stopped = true
                lock.notifyAll()
                // only while it waits for its place: an interrupt in the middle of a write would lose the end of the file
                if (waiting) thread.interrupt()
                stream
            }
            s?.cut()
        }

        fun lose() { synchronized(lock) { lost = true; stream }?.cut() }

        fun run(s: RecordStream): RecordStream.Result {
            synchronized(lock) { stream = s; if (stopped || lost) s.cut() }
            try { return s.run() } finally { synchronized(lock) { stream = null } }
        }

        fun pause(ms: Long) {
            val end = System.nanoTime() + ms * 1_000_000
            synchronized(lock) {
                var left = ms
                while (left > 0 && !stopped) { lock.wait(left); left = (end - System.nanoTime()) / 1_000_000 }
            }
        }

        /** [block], a wait that only an interrupt ends; null when it was stopped */
        fun <T : Any> interruptible(block: () -> T): T? {
            synchronized(lock) { if (stopped) return null; waiting = true }
            return try { block() } catch (_: InterruptedException) { null } finally { synchronized(lock) { waiting = false; Thread.interrupted() } }
        }
    }

    private val running = HashMap<Long, Job>()
    val listeners = ArrayList<() -> Unit>()

    /** like the reference (Download/<app>/Recordings): Download/Teluma/Recordings, used until another one is chosen */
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
     * is; one on a network storage, or in several files, through [RecordingProvider] (a seekable file descriptor reading the share).
     */
    fun playUrl(ctx: Context, r: Db.Recording): String? {
        val l = r.files
        if (l.isEmpty()) return null
        if (l.size == 1 && !NetStorage.isNet(l[0])) return File(l[0]).takeIf { it.isFile && it.length() > 0 }?.toURI()?.toString()
        // several files, or one of a network storage: read as one by the provider
        return if (r.size > 0 && l.all { if (NetStorage.isNet(it)) NetStorage.serverOf(it) != null else File(it).isFile }) RecordingProvider.uri(ctx, r.id).toString() else null
    }

    fun isRunning(id: Long) = synchronized(running) { running[id]?.stopped == false }
    /** its thread still works, if only to close its file after a stop */
    private fun atWork(id: Long) = synchronized(running) { id in running }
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
            warnOverlap(own, now, stop, id)
        }
    }

    /** Teluma from here on, as the reference 6.0: records [p], already broadcast, from the archive of [c]; [done] runs on the UI thread once started. */
    fun recordPast(ctx: Context, c: Channel, p: Program, done: () -> Unit) {
        val own = (Repo.playlistOf(c) ?: return).id
        val app = ctx.applicationContext
        App.io.execute {
            // asked for twice: the one being taken, or whole already, is enough
            if (App.db.recordings().any { it.archive && it.pl == own && it.ch == c.key && it.start == p.start && it.state in setOf(Db.Recording.SCHEDULED, Db.Recording.RUNNING, Db.Recording.DONE) }) {
                App.main.post(done); return@execute
            }
            val id = App.db.addRecording(own, c.key, c.name, p.title, p.start, p.stop, Repo.liveUrl(c), archive = true)
            App.main.post { start(app, id); done() }
        }
    }

    /** how much of an archive has come, by recording, while it is taken (0..1) */
    private val received = java.util.concurrent.ConcurrentHashMap<Long, Float>()
    fun progress(r: Db.Recording, now: Long): Float = if (r.archive) received[r.id] ?: 0f else (now - r.start).toFloat() / (r.stop - r.start).coerceAtLeast(1)

    /** Settings > Recording > delete recordings after (days, 0: never) */
    var keepDays: Int get() = App.prefs.i("rec_keep_days", 0); set(v) = App.prefs.setI("rec_keep_days", v)

    /** how old [r] is counted from: its end, or when it was taken from the archive, days after its broadcast; null: not known */
    private fun since(r: Db.Recording): Long? = if (r.archive && r.made <= 0) null else maxOf(r.stop, r.made)

    /** the recordings of [l] whose time is over; never the one being watched, nor one still planned or running */
    internal fun expired(l: List<Db.Recording>, days: Int, now: Long): List<Db.Recording> =
        if (days <= 0) emptyList() else l.filter { (it.playable || it.state == Db.Recording.FAILED) && since(it)?.let { t -> now - t > days * 86_400_000L } == true }

    /** Deletes several, one after the other; [done] runs on the UI thread after the last. */
    fun deleteAll(ctx: Context, l: List<Db.Recording>, done: () -> Unit) { val r = l.firstOrNull() ?: return done(); delete(ctx, r) { deleteAll(ctx, l.drop(1), done) } }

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
            warnOverlap(own, p.start, p.stop, id)
        }
    }

    /** how many of [others] (start, stop) run at once, at most, within [start]..[stop], this one included */
    fun atOnce(others: List<Pair<Long, Long>>, start: Long, stop: Long): Int {
        val l = others.filter { (a, b) -> a < stop && b > start }
        // the count only goes up where one starts
        return 1 + ((l.map { maxOf(it.first, start) } + start).maxOfOrNull { t -> l.count { (a, b) -> a <= t && t < b } } ?: 0)
    }

    private var warnedAt = 0L

    /** The recording [id] is set beside others of its account at the same time, more than the account allows: said now, not found out then. */
    private fun warnOverlap(pl: Long, start: Long, stop: Long, id: Long) {
        // the minutes added before and after a programme do not count: programmes that follow each other are fine
        val before = App.prefs.recordBefore * 60_000L; val after = App.prefs.recordAfter * 60_000L
        val pls = App.db.playlists()
        val p = pls.firstOrNull { it.id == pl } ?: return
        App.main.post {
            val acct = Link.acct(p)
            val limit = Link.limitOf(acct, p)
            if (limit <= 0) return@post
            val same = pls.filter { Link.acct(it) == acct }.map { it.id }.toSet()
            App.io.execute {
                val others = App.db.recordings().filter { it.id != id && it.pl in same && (it.state == Db.Recording.SCHEDULED || it.state == Db.Recording.RUNNING) }
                    .map { it.start + before to it.stop - after }
                val now = System.currentTimeMillis()
                // a repeated recording sets many: said once
                if (atOnce(others, start, stop) > limit && now - warnedAt > 5_000) { warnedAt = now; message(App.app.getString(R.string.rec_overlap)) }
            }
        }
    }

    /** Stops it if it runs, cancels its alarm, deletes the row and the file; [done] runs on the UI thread. */
    fun delete(ctx: Context, r: Db.Recording, done: () -> Unit) {
        val job = synchronized(running) { running[r.id] }
        stop(r.id)
        AlarmReceiver.cancel(ctx.applicationContext, AlarmReceiver.ACTION_RECORD, r.id)
        // its thread closes its file first (a network storage may take a while): never on the pool the lists are read with
        Thread({
            try {
                job?.thread?.join(60_000)
                (App.db.recordings().firstOrNull { it.id == r.id } ?: r).files.forEach { if (NetStorage.isNet(it)) NetStorage.delete(it) else File(it).delete() }
                SeriesRules.skipped(r)
                App.db.deleteRecording(r.id)
            } catch (e: Exception) { android.util.Log.w("Teluma", "recording ${r.id} not deleted: $e") }
            App.main.post(done); notifyChanged()
        }, "rec-delete").start()
    }

    fun all(done: (List<Db.Recording>) -> Unit) {
        App.io.execute { val l = App.db.recordings(); App.main.post { done(l) } }
    }

    fun scheduleAll(ctx: Context) {
        App.io.execute {
            val now = System.currentTimeMillis()
            val l = App.db.recordings()
            if (com.thoxy.teluma.data.SyncGuard.clockPlausible(now)) expired(l, keepDays, now).takeIf { it.isNotEmpty() }?.let { old ->
                App.main.post { val seen = com.thoxy.teluma.ui.MainActivity.current?.playing?.resumeKey; deleteAll(ctx, old.filter { "r:${it.id}" != seen }) {} }
            }
            for (r in l) if (!atWork(r.id)) when {
                r.state != Db.Recording.SCHEDULED && r.state != Db.Recording.RUNNING -> {}
                // taken from the archive: again when nothing of it came yet, else what there is stays
                r.archive -> if (r.size <= 0 && now - r.stop < 86_400_000L * 7) App.main.post { start(ctx, r.id) }
                    else { App.db.updateRecording(r.id, if (r.size > 0) Db.Recording.PARTIAL else Db.Recording.FAILED, why = App.app.getString(R.string.rec_why_closed)); notifyChanged() }
                // its time passed while the device was off, or the process was stopped while it recorded and until its end
                r.stop <= now -> {
                    val some = r.files.isNotEmpty() && r.size > 0
                    App.db.updateRecording(r.id, if (some) Db.Recording.PARTIAL else Db.Recording.FAILED, why = App.app.getString(R.string.rec_why_closed))
                    if (now - r.stop < 86_400_000L) tell(ctx, r, App.app.getString(if (some) R.string.rec_partial else R.string.rec_failed))
                    notifyChanged()
                }
                // stopped with the process: it goes on in the same file until its end (the reference keeps recording)
                r.state == Db.Recording.RUNNING || r.start <= now -> App.main.post { start(ctx, r.id) }
                else -> AlarmReceiver.set(ctx, AlarmReceiver.ACTION_RECORD, r.id, r.start)
            }
        }
    }

    fun fire(ctx: Context, id: Long) = start(ctx, id)

    fun start(ctx: Context, id: Long) {
        val app = ctx.applicationContext
        val job = Job(id)
        synchronized(running) { if (id in running) return; running[id] = job }
        // held from here, while the alarm still keeps the device awake
        val letSleep = awake(app)
        job.thread = Thread({
            // whatever goes wrong here ends this recording, never the app
            try { work(app, job) } catch (t: Throwable) {
                android.util.Log.w("Teluma", "recording $id", t)
                try { App.db.recordings().firstOrNull { it.id == id }?.let { App.db.updateRecording(id, if (it.size > 0) Db.Recording.PARTIAL else Db.Recording.FAILED, why = t.message ?: t.javaClass.simpleName) } } catch (_: Throwable) {}
            } finally {
                letSleep()
                synchronized(running) { running.remove(id) }
                notifyChanged()
                RecordService.finish()
            }
        }, "rec-$id")
        try {
            app.startForegroundService(Intent(app, RecordService::class.java))
        } catch (_: Throwable) { /* background start refused: the app process keeps recording while alive */ }
        job.thread.start()
        notifyChanged()
    }

    /** Keeps the processor and the Wi-Fi awake (a box that goes to sleep would stop receiving); what it returns lets them go. */
    @android.annotation.SuppressLint("WakelockTimeout") // let go when the recording ends, however it ends
    internal fun awake(ctx: Context): () -> Unit {
        val cpu = try {
            ctx.getSystemService(android.os.PowerManager::class.java)?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "teluma:record")
                ?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) { null }
        val wifi = try {
            // the low latency mode of newer versions only holds while the app is on screen
            ctx.getSystemService(android.net.wifi.WifiManager::class.java)?.createWifiLock(com.thoxy.teluma.util.Compat.WIFI_HIGH_PERF, "teluma:record")
                ?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) { null }
        return {
            try { wifi?.release() } catch (_: Exception) {}
            try { cpu?.release() } catch (_: Exception) {}
        }
    }

    /** The recording of [channelKey] that runs now, if any (the Record key stops it). */
    fun runningFor(channelKey: String, done: (Db.Recording?) -> Unit) {
        val ids = synchronized(running) { running.values.filter { !it.stopped }.map { it.id } }
        if (ids.isEmpty()) { done(null); return }
        App.io.execute { val r = App.db.recordings().firstOrNull { it.id in ids && it.ch == channelKey }; App.main.post { done(r) } }
    }

    fun stop(id: Long) { synchronized(running) { running[id] }?.stop(); notifyChanged() }

    internal fun notifyChanged() = App.main.post { listeners.toList().forEach { it() } }

    /** Everything a recording does, on its thread. */
    private fun work(ctx: Context, job: Job) {
        val id = job.id
        val r = App.db.recordings().firstOrNull { it.id == id } ?: return
        // an alarm that may not be exact comes early
        while (!job.stopped && System.currentTimeMillis() < r.start) job.pause(r.start - System.currentTimeMillis())
        // its playlist was deleted since: its stream would open with no place among the account's
        val pl = App.db.playlists().firstOrNull { it.id == r.pl }
        if (pl == null) { App.db.updateRecording(id, Db.Recording.FAILED, why = ctx.getString(R.string.rec_why_playlist)); tell(ctx, r, ctx.getString(R.string.rec_failed)); return }
        if (r.archive) { archive(ctx, job, r, pl); return }
        val file = RecordFile(r.files, Folder(ctx, r))
        val hold = "rec:$id"
        // the last answer when a place was asked for in vain
        var refused: String? = null
        var end = RecordStream.End.TIME
        var missed = 0L
        var mute = false
        var error: Exception? = null
        var told = false
        // when what is recorded should go on from: the programme's start, or where the process was stopped
        var from = if (r.files.isEmpty()) r.start + App.prefs.recordBefore * 60_000L
            else r.files.last().takeIf { !NetStorage.isNet(it) }?.let { File(it).lastModified() }?.takeIf { it > 0 } ?: System.currentTimeMillis()
        try {
            while (!job.stopped && System.currentTimeMillis() < r.stop) {
                // Teluma addition: the recording takes its place among its account's streams before it opens (this device's
                // and the linked devices': feature/link/Link.acquire). While other recordings, multiview screens or devices
                // take them all, or the devices cannot be reached, it asks again until its programme ends; the channel
                // playing in this app gives its own place
                job.lost = false
                val g = job.interruptible {
                    Link.acquireBlocking(hold, pl, r.ch, r.title, lost = { job.lose() }, yielded = { message(ctx.getString(R.string.conn_rec_warn)) })
                } ?: break
                refused = null
                if (g != Link.Grant.OK) {
                    val m = if (g == Link.Grant.FULL) Connections.refusal(Link.limitOf(Link.acct(pl), pl)) else ctx.getString(R.string.link_unreachable)
                    refused = m
                    if (!told) message(m)
                    told = true
                    job.pause(PLACE_RETRY_MS)
                    continue
                }
                // it can be watched from here, from what it writes
                val watch = RecordWatch.begin(r.pl, r.ch, file)
                val res = try {
                    (System.currentTimeMillis() - from).let { if (it > LATE_MS) missed += it }
                    App.db.updateRecording(id, Db.Recording.RUNNING)
                    notifyChanged()
                    job.run(stream(r, pl, file))
                } finally {
                    Repo.playing(hold, null, null)
                    // (its place first: the player that watched it asks for one as soon as it is over)
                    App.main.post { Link.release(hold); RecordWatch.end(watch) }
                }
                from = System.currentTimeMillis()
                missed += res.missedMs; mute = mute || res.mute; end = res.end; error = res.error
                // its place was taken back: asked for again; anything else is the end of it
                if (!job.lost) break
            }
        } finally {
            try { file.close() } catch (e: WriteFailed) { if (end != RecordStream.End.WRITE) { end = RecordStream.End.WRITE; error = e } }
        }
        val now = System.currentTimeMillis()
        if (!job.stopped && end != RecordStream.End.OVER) (minOf(now, r.stop) - from).let { if (it > LATE_MS) missed += it }
        if (!job.stopped && end != RecordStream.End.OVER && now < r.stop) missed += r.stop - now
        val state = outcome(file.size, missed, mute, end)
        Journal.add("recording", "$id ended: $end, state $state, ${file.size shr 20} MB in ${file.places.size} files, missed ${missed / 1000} s, ${error ?: "no error"}")
        val why = if (state == Db.Recording.DONE || job.stopped) null else reason(ctx, end, error, file.size) ?: refused
            ?: if (missed > MISSED_OK_MS) ctx.getString(R.string.rec_why_missed, ((missed + 59_999) / 60_000).toInt()) else null
        // stopped before its end: the recording ends when it was stopped (reference: "01:49 — 01:54, 6 min")
        App.db.updateRecording(id, state, size = file.size, stop = now.takeIf { it < r.stop } ?: -1L, why = why)
        if (state != Db.Recording.DONE && !job.stopped) {
            tell(ctx, r, listOfNotNull(ctx.getString(if (state == Db.Recording.PARTIAL) R.string.rec_partial else R.string.rec_failed), why).joinToString(": "))
        }
    }

    private fun reason(ctx: Context, end: RecordStream.End, error: Exception?, size: Long): String? = when {
        (error as? WriteFailed)?.full == true -> ctx.getString(R.string.rec_no_space)
        end == RecordStream.End.WRITE || end == RecordStream.End.REFUSED || end == RecordStream.End.UNSUPPORTED || size == 0L ->
            (error as? Http.Status)?.let { ctx.getString(R.string.p_code, it.code) } ?: error?.message
        else -> null
    }

    /** A programme of the archive, from its start to its end, as fast as the provider sends it. */
    private fun archive(ctx: Context, job: Job, r: Db.Recording, pl: Playlist) {
        val id = r.id
        val file = RecordFile(emptyList(), Folder(ctx, r))
        val hold = "rec:$id"
        val whole = r.stop - r.start
        val c = App.db.channel(r.pl, r.ch)
        val h = com.thoxy.teluma.player.Playback.optsFor(c?.opts ?: com.thoxy.teluma.data.StreamOpts(), Http.uaFor(pl))?.headers?.takeIf { it.isNotEmpty() }
        // the minute the archive is asked from: it works by the minute, a cut one goes on from the one that was cut
        fun addresses(from: Long) = c?.let { Repo.archiveUrls(pl, it, Program(r.start + from / 60_000 * 60_000, r.stop, r.title)) }.orEmpty()
        val ways = addresses(0).size
        // some panels send it no faster than it was broadcast
        val until = System.currentTimeMillis() + whole * 3 / 2 + 600_000L
        var res: RecordStream.Result? = null
        var got = 0L
        var refused: String? = if (ways == 0) ctx.getString(R.string.g_no_catchup) else null
        try {
            var way = 0
            while (way < ways && !job.stopped && System.currentTimeMillis() < until) {
                job.lost = false
                val g = job.interruptible { Link.acquireBlocking(hold, pl, r.ch, r.title, lost = { job.lose() }, yielded = { message(ctx.getString(R.string.conn_rec_warn)) }) } ?: break
                if (g != Link.Grant.OK) {
                    val m = if (g == Link.Grant.FULL) Connections.refusal(Link.limitOf(Link.acct(pl), pl)) else ctx.getString(R.string.link_unreachable)
                    if (refused == null) message(m)
                    refused = m
                    job.pause(PLACE_RETRY_MS)
                    continue
                }
                refused = null
                App.db.updateRecording(id, Db.Recording.RUNNING); notifyChanged()
                val base = got
                var s: RecordStream? = null
                val one = RecordStream({ addresses(base + (s?.receivedMs ?: 0)).let { l -> Repo.resolveNow(l[minOf(way, l.size - 1)], pl) } }, h, file, until, startMs = base,
                    kind = { file.ext = it },
                    progress = {
                        received[id] = ((base + (s?.receivedMs ?: 0)).toFloat() / whole).coerceIn(0f, 1f)
                        App.db.updateRecording(id, Db.Recording.RUNNING, size = file.size); notifyChanged()
                    }, broken = { file.tail.broken() }, wholeMs = (whole - base).coerceAtLeast(1))
                s = one
                try { res = job.run(one) } finally { App.main.post { Link.release(hold) } }
                got += one.receivedMs
                if (job.lost) continue
                // refused with nothing received: the archive may answer to another form of its address
                if (file.size == 0L && res.end == RecordStream.End.REFUSED) { way++; continue }
                break
            }
        } finally { received.remove(id); file.close() }
        val end = res?.end ?: RecordStream.End.REFUSED
        // an archive starts and stops at its own segments: a minute or two is not a hole
        val missed = if (got > 0) (whole - got).let { if (it <= ARCHIVE_OK_MS) 0 else it } else res?.missedMs ?: 0
        val state = outcome(file.size, missed, res?.mute == true, end)
        val why = if (state == Db.Recording.DONE || job.stopped) null else refused ?: reason(ctx, end, res?.error, file.size)
            ?: if (missed > 0) ctx.getString(R.string.rec_why_missed, ((missed + 59_999) / 60_000).toInt()) else null
        Journal.add("recording", "$id (archive) ended: $end, state $state, ${file.size shr 20} MB, ${got / 1000} s of ${whole / 1000}, ${res?.error ?: "no error"}")
        App.db.updateRecording(id, state, size = file.size, stop = if (got in 1 until whole && state != Db.Recording.DONE) r.start + got else -1L, why = why)
        if (state != Db.Recording.DONE && !job.stopped) tell(ctx, r, listOfNotNull(ctx.getString(if (state == Db.Recording.PARTIAL) R.string.rec_partial else R.string.rec_failed), why).joinToString(": "))
        else if (!job.stopped) message(r.title + ": " + ctx.getString(R.string.rec_done))
    }

    /** What a recording that ended has become: whole, incomplete (something of the programme is missing) or failed. */
    internal fun outcome(size: Long, missedMs: Long, mute: Boolean, end: RecordStream.End): Int = when {
        size <= 0 -> Db.Recording.FAILED
        missedMs > MISSED_OK_MS || mute || end == RecordStream.End.REFUSED || end == RecordStream.End.WRITE || end == RecordStream.End.UNSUPPORTED -> Db.Recording.PARTIAL
        else -> Db.Recording.DONE
    }

    private const val PLACE_RETRY_MS = 10_000L
    private const val LATE_MS = 5_000L
    private const val ARCHIVE_OK_MS = 120_000L
    /** a stream cut now and then loses a few seconds: a recording that misses no more is whole */
    const val MISSED_OK_MS = 30_000L

    private fun stream(r: Db.Recording, pl: Playlist, file: RecordFile): RecordStream {
        // the channel as its playlist has it now, read from the database: the alarm may have started the app with no
        // list loaded. Gone from the list: the address kept when the recording was planned
        val c = App.db.channel(r.pl, r.ch)
        val live = c?.let { Repo.liveUrl(it) } ?: r.url
        // what the player sends: the channel's headers (Referer, Cookie...), and its playlist's user agent when it has none
        val h = com.thoxy.teluma.player.Playback.optsFor(c?.opts ?: com.thoxy.teluma.data.StreamOpts(), Http.uaFor(pl))?.headers?.takeIf { it.isNotEmpty() }
        // the portal's keep-alive while the recording runs, whatever the player does
        Repo.playing("rec:${r.id}", live, pl)
        // a Stalker channel gets its address at each connection, not when the recording was planned
        return RecordStream({ Repo.resolveNow(live, pl, owner = "rec:${r.id}") }, h, file, r.stop, startMs = if (file.size > 0) System.currentTimeMillis() - r.start else 0,
            kind = { file.ext = it },
            progress = { App.db.updateRecording(r.id, Db.Recording.RUNNING, size = file.size) }, broken = { file.tail.broken() })
    }

    /** Where the files of [r] go: the folder chosen (a network storage too), the device's when that one cannot be reached. */
    private class Folder(private val ctx: Context, private val r: Db.Recording) : RecordFile.Store {
        private val name = "%tY%<tm%<td-%<tH%<tM %s".format(Locale.ROOT, r.start.coerceAtLeast(System.currentTimeMillis() - 60_000),
            (r.chName + " " + r.title).replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(80))

        override fun place(n: Int, ext: String, device: Boolean): String {
            val file = name + (if (n == 0) "" else " - ${n + 1}")
            val d = if (device) dir(ctx).path else Recorder.place(ctx)
            if (isNet(d)) return NetStorage.join(d, "$file.$ext")
            // never over another recording
            return generateSequence(0) { it + 1 }.map { File(d, file + (if (it == 0) "" else " ($it)") + ".$ext") }.first { !it.exists() }.path
        }

        override fun isNet(place: String) = NetStorage.isNet(place)
        /** what the storage itself said (Drive: full, or to be connected again) */
        private var refusal: String? = null
        override fun open(place: String, append: Boolean): OutputStream = if (isNet(place)) try { NetStorage.writeLong(place, append) } catch (e: java.io.IOException) { refusal = GoogleDrive.refusal(e); throw e } else FileOutputStream(place, append)
        override fun size(place: String): Long = if (isNet(place)) NetStorage.size(place) else File(place).length()
        @android.annotation.SuppressLint("UsableSpace") // what is there now, not what the system could clear
        override fun free(place: String): Long = File(place).parentFile?.usableSpace ?: 0
        override fun limit(place: String) = NetStorage.limit(place)
        override fun lost(place: String) { message(refusal ?: ctx.getString(R.string.net_failed, ctx.getString(R.string.net_unreachable, NetStorage.label(Recorder.place(ctx))))) }
        override fun changed(places: List<String>) { App.db.updateRecording(r.id, Db.Recording.RUNNING, places.joinToString("\n")); notifyChanged() }
    }

    /** Says what became of [r]: a notification that stays, and a short notice when the app is on screen. */
    private fun tell(ctx: Context, r: Db.Recording, text: String) {
        App.main.post { AlarmReceiver.notify(ctx, 1_000_000 + r.id.toInt(), r.title, r.chName + " · " + text, ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)) }
        message(r.title + ": " + text)
    }

    /** Short notice on screen (from any thread; nothing when the app has no window) */
    private fun message(text: String) = App.main.post { android.widget.Toast.makeText(App.app, text, android.widget.Toast.LENGTH_LONG).show() }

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
}

/** Keeps the process alive while recordings and downloads run (foreground). */
class RecordService : Service() {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.thoxy.teluma.util.Lang.wrap(base))
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); instance = this }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private var inForeground = false
    private var last = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        last = startId
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel("rec", getString(R.string.recordings), NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "rec").setSmallIcon(R.drawable.ic_tv).setContentTitle(getString(if (Recorder.activeCount > 0) R.string.recording_running else if (Downloads.activeCount > 0) R.string.dl_running else R.string.gd_sending)).setOngoing(true).build()
            when {
                // a recording may be longer than the 6 hours a day Android 15 gives to "data sync", which may not start at boot either
                Build.VERSION.SDK_INT >= 34 -> startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                Build.VERSION.SDK_INT >= 29 -> startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(7, n)
            }
            inForeground = true
        } catch (e: Exception) {
            // refused from the background: the recording goes on as long as the process lives
            android.util.Log.w("Teluma", "recording without its foreground service: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        if (idle) leave()
        return START_NOT_STICKY
    }

    private fun leave() {
        inForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        // not when a recording asked for it again meanwhile: its start has yet to come through
        stopSelf(last)
    }

    /** The system's time for the service is over: it leaves at once (staying would close the app), the recordings go on without it. */
    override fun onTimeout(startId: Int) = leave()
    override fun onTimeout(startId: Int, fgsType: Int) = leave()

    companion object {
        private var instance: RecordService? = null
        private val idle get() = Recorder.activeCount == 0 && Downloads.activeCount == 0 && !GoogleDrive.busy

        /** No recording nor download left: the service goes, unless it is still starting (stopped before it is in the foreground, Android closes the app): it then leaves by itself. */
        fun finish() { App.main.post { if (idle) instance?.takeIf { it.inForeground }?.leave() } }
    }
}
