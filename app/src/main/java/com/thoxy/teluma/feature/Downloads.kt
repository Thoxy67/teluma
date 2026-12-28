package com.thoxy.teluma.feature

import android.content.Context
import android.content.Intent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Episode
import com.thoxy.teluma.data.Jellyfin
import com.thoxy.teluma.data.JellyfinSync
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.util.Http
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Films and episodes kept to watch offline (Teluma addition): which ones, on which account's place, what becomes of
 * them. The copy itself is [DownloadStream], its file or files [DownloadFile]. One at a time per account, on a thread of
 * its own, under the service of the recordings ([RecordService]). A download comes after everything else: it asks for a
 * place among the account's streams like any other, never takes the player's, and gives its own to whatever asks for one
 * ([Link.DOWNLOAD]); it goes on where it was once a place is free.
 */
object Downloads {
    private const val SUB = "Offline"
    private const val PLACE_MS = 15_000L
    private const val AWAY_MS = 30_000L
    private const val AWAY_TRIES = 40

    /** Settings > Recording > download only while nothing plays */
    var idleOnly: Boolean get() = App.prefs.b("dl_idle", false); set(v) = App.prefs.setB("dl_idle", v)

    /** told on the UI thread at each change, and every second or so while one comes */
    val listeners = ArrayList<() -> Unit>()

    // ---- what there is, for the screens

    /** every download by playlist and key, as the database has them */
    @Volatile private var known: Map<String, Db.Download> = emptyMap()
    @Volatile private var rows: List<Db.Download> = emptyList()
    /** what one at work has and waits for (a string, 0: nothing) */
    class Now(@Volatile var got: Long, @Volatile var total: Long, @Volatile var waits: Int)
    private val now = ConcurrentHashMap<Long, Now>()

    private fun id(pl: Long, k: String) = "$pl/$k"
    fun of(pl: Long, k: String): Db.Download? = known[id(pl, k)]
    /** in the order they were asked for */
    fun all(): List<Db.Download> = rows
    fun nowOf(d: Db.Download): Now? = now[d.id]

    fun fraction(got: Long, total: Long): Float = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else -1f

    /** Reads the table again: it changed here, or an update of a playlist moved its keys. Not for the UI thread. */
    fun load() {
        val l = App.db.downloads()
        rows = l; known = l.associateBy { id(it.pl, it.k) }
        // its playlist was deleted under it
        l.forEach { if (it.pl < 0) jobOf(it.id)?.stop() }
        changed()
    }

    private fun changed() = App.main.post { listeners.toList().forEach { it() } }

    // ---- playing

    /** the address of a downloaded title for the players, null when its file is missing or it is not whole */
    fun playUrl(ctx: Context, d: Db.Download): String? {
        val l = d.files
        if (d.state != Db.Download.DONE || l.isEmpty()) return null
        if (l.size == 1 && !NetStorage.isNet(l[0])) return File(l[0]).takeIf { it.isFile && it.length() > 0 }?.toURI()?.toString()
        return if (l.all { if (NetStorage.isNet(it)) NetStorage.serverOf(it) != null else File(it).isFile }) RecordingProvider.download(ctx, d.id).toString() else null
    }

    /** the file [p] plays from instead of its provider's address (which stays what identifies it), null: not downloaded */
    fun local(p: Playing): String? {
        if (known.isEmpty() || p.kind != Playing.VOD || p.via != null) return null
        return of(p.pl ?: Repo.playlist?.id ?: return null, p.resumeKey ?: return null)?.let { playUrl(App.app, it) }
    }

    /** the same file for another app's player */
    fun lent(p: Playing): android.net.Uri? = if (local(p) == null) null else of(p.pl ?: Repo.playlist?.id ?: -1, p.resumeKey ?: "")?.let { RecordingProvider.download(App.app, it.id) }

    /** the download made from [url] of playlist [pl], once it can be played */
    fun whole(pl: Long?, url: String): Db.Download? = known.values.firstOrNull { it.pl == pl && it.url == url && playUrl(App.app, it) != null }

    /** The downloaded episodes of the series [v], for its page when the provider cannot be asked. */
    fun episodes(v: Vod): Map<Int, List<Episode>> {
        val pl = Repo.plOf(v)
        return known.values.filter { it.pl == pl && it.kind == Vod.EPISODE && it.skey == v.key && it.state == Db.Download.DONE && it.k.startsWith("e:") }
            .map { Episode(it.k.substring(2), it.season, it.episode, it.title, it.k.substring(2), null, it.img, it.durationSec) }.sortedBy { it.num }.groupBy { it.season }.toSortedMap()
    }

    // ---- asking

    private fun row(v: Vod, k: String, kind: Int, title: String, e: Episode?, year: String?, dur: Int, url: String, at: Long) = Db.Download(0, Repo.plOf(v), k, kind, title,
        if (e != null) (if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name) else null, if (e != null) v.key else null, e?.season ?: 0, e?.num ?: 0, e?.img ?: v.img, year, dur, url, null,
        Db.Download.WAITING, 0, 0, null, null, at)

    fun film(ctx: Context, v: Vod, year: String?, durationSec: Int) {
        val url = v.url ?: return
        add(ctx, listOf(row(v, v.key, Vod.MOVIE, v.name, null, year, durationSec, url, System.currentTimeMillis())))
    }

    /** [l]: one episode, or a season; those there already are left as they are */
    fun episodes(ctx: Context, v: Vod, l: List<Episode>, year: String?) {
        val at = System.currentTimeMillis()
        add(ctx, l.mapIndexed { i, e -> row(v, e.key, Vod.EPISODE, e.title, e, year, e.durationSec, e.url, at + i) })
    }

    /** an address that names a playlist: never a file */
    internal fun hopeless(url: String) = url.substringBefore('|').substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".mpd") }

    private fun add(ctx: Context, l: List<Db.Download>) {
        val app = ctx.applicationContext
        val good = l.filterNot { hopeless(it.url) }
        if (good.isEmpty()) { message(app.getString(R.string.dl_no_file)); return }
        App.io.execute {
            var n = 0
            // (one paused a moment ago: its thread writes that down first)
            for (d in good) of(d.pl, d.k)?.let { h -> jobOf(h.id) }?.takeIf { it.stopped }?.over?.await(10, java.util.concurrent.TimeUnit.SECONDS)
            synchronized(this) {
                val had = App.db.downloads().associateBy { id(it.pl, it.k) }
                for (d in good) {
                    val h = had[id(d.pl, d.k)]
                    if (h == null) { App.db.addDownload(d); n++ }
                    else if (h.state == Db.Download.FAILED || h.state == Db.Download.PAUSED) { App.db.updateDownload(h.id, Db.Download.WAITING); n++ }
                }
            }
            if (n > 0) message(app.getString(R.string.dl_added, n))
            load(); kick(app)
        }
    }

    fun pause(d: Db.Download) = App.io.execute { App.db.updateDownload(d.id, Db.Download.PAUSED); jobOf(d.id)?.stop(); load() }
    fun resume(ctx: Context, d: Db.Download) = App.io.execute {
        // (paused a moment ago: its thread writes that down first)
        jobOf(d.id)?.takeIf { it.stopped }?.over?.await(10, java.util.concurrent.TimeUnit.SECONDS)
        App.db.updateDownload(d.id, Db.Download.WAITING); load(); kick(ctx.applicationContext)
    }

    /** Stops it, deletes its files and its row; [done] runs on the UI thread. */
    fun delete(ctx: Context, d: Db.Download, done: () -> Unit = {}) {
        // its thread closes its file first (a network storage may take a while)
        Thread({
            try {
                // (first, so that its account's thread does not take it up again)
                App.db.updateDownload(d.id, Db.Download.PAUSED)
                jobOf(d.id)?.let { it.stop(); it.over.await(60, java.util.concurrent.TimeUnit.SECONDS) }
                (App.db.downloads().firstOrNull { it.id == d.id } ?: d).files.forEach { if (NetStorage.isNet(it)) NetStorage.delete(it) else File(it).delete() }
                App.db.deleteDownload(d.id)
            } catch (e: Exception) { android.util.Log.w("Teluma", "download ${d.id} not deleted: $e") }
            load(); App.main.post(done)
        }, "dl-delete").start()
    }

    // ---- at work

    private class Job(val id: Long) {
        @Volatile var stopped = false; private set
        /** its place was taken back, or something plays: it goes on later */
        @Volatile var lost = false
        val over = java.util.concurrent.CountDownLatch(1)
        private var stream: DownloadStream? = null
        private val lock = Object()
        private var waiting: Thread? = null

        fun stop() { val s = synchronized(lock) { stopped = true; lock.notifyAll(); waiting?.interrupt(); stream }; s?.cut() }
        fun lose() { synchronized(lock) { lost = true; stream }?.cut() }

        fun run(s: DownloadStream): DownloadStream.Step {
            synchronized(lock) { stream = s; if (stopped || lost) s.cut() }
            try { return s.once() } finally { synchronized(lock) { stream = null } }
        }

        fun pause(ms: Long) {
            val end = System.nanoTime() + ms * 1_000_000
            synchronized(lock) { var left = ms; while (left > 0 && !stopped) { lock.wait(left); left = (end - System.nanoTime()) / 1_000_000 } }
        }

        /** a wait that only an interrupt ends; null when it was stopped */
        fun <T : Any> interruptible(block: () -> T): T? {
            synchronized(lock) { if (stopped) return null; waiting = Thread.currentThread() }
            return try { block() } catch (_: InterruptedException) { null } finally { synchronized(lock) { waiting = null; Thread.interrupted() } }
        }
    }

    /** the thread of an account; [again]: something was asked for while it was ending */
    private class Worker { var again = false; @Volatile var job: Job? = null }
    private val workers = HashMap<String, Worker>()

    val activeCount get() = synchronized(workers) { workers.size }
    private fun jobOf(id: Long): Job? = synchronized(workers) { workers.values.firstNotNullOfOrNull { w -> w.job?.takeIf { it.id == id } } }

    /** The process starts, or the device did: what was cut goes on. */
    fun start(ctx: Context) { val app = ctx.applicationContext; App.io.execute { load(); kick(app); GoogleDrive.resume() } }

    private val open = setOf(Db.Download.WAITING, Db.Download.RUNNING)

    /** A thread for every account that has something to download. Not for the UI thread. */
    private fun kick(app: Context) {
        val l = App.db.downloads().filter { it.state in open }
        if (l.isEmpty()) return
        val pls = App.db.playlists().associateBy { it.id }
        val (alive, gone) = l.partition { it.pl in pls }
        if (gone.isNotEmpty()) { gone.forEach { App.db.updateDownload(it.id, Db.Download.FAILED, why = app.getString(R.string.rec_why_playlist)) }; load() }
        for (acct in alive.map { Link.acct(pls.getValue(it.pl)) }.distinct()) {
            val w = Worker()
            val busy = synchronized(workers) { workers[acct]?.also { it.again = true } ?: run { workers[acct] = w; null } }
            if (busy != null) continue
            val t = Thread({ try { serve(app, acct, w) } finally { RecordService.finish() } }, "dl-${acct.take(6)}")
            try { app.startForegroundService(Intent(app, RecordService::class.java)) } catch (_: Throwable) { /* refused from the background: it goes on while the process lives */ }
            t.start()
        }
    }

    private fun serve(app: Context, acct: String, w: Worker) {
        while (true) {
            var id = -1L
            try {
                val pls = App.db.playlists().associateBy { it.id }
                val d = App.db.downloads().firstOrNull { d -> d.state in open && pls[d.pl]?.let { Link.acct(it) } == acct }
                if (d != null) {
                    id = d.id
                    val job = Job(id)
                    w.job = job
                    try { work(app, job, d, pls.getValue(d.pl)) } finally { now.remove(id); w.job = null; job.over.countDown(); load() }
                    continue
                }
            } catch (t: Throwable) {
                // whatever goes wrong here ends this download, never the app
                android.util.Log.w("Teluma", "download $id", t)
                if (id < 0) { synchronized(workers) { workers.remove(acct) }; return }
                try { App.db.updateDownload(id, Db.Download.FAILED, why = t.message ?: t.javaClass.simpleName); load() } catch (_: Throwable) { synchronized(workers) { workers.remove(acct) }; return }
                continue
            }
            synchronized(workers) { if (w.again) w.again = false else { workers.remove(acct); return } }
        }
    }

    /** the viewer watches something on this device */
    private fun viewing(): Boolean = com.thoxy.teluma.ui.MainActivity.current?.let { it.somethingPlays } == true

    private fun work(app: Context, job: Job, d: Db.Download, pl: Playlist) {
        val file = DownloadFile(d.files, Folder(app, d))
        val hold = Link.DOWNLOAD + d.id
        val at = Now(d.got, d.total, 0)
        now[d.id] = at
        fun waits(why: Int) { if (at.waits != why) { at.waits = why; changed() } }
        var saved = d.got
        val s = object {
            /** one for each start of it: it counts its own attempts */
            fun stream(): DownloadStream = DownloadStream({ if (Jellyfin.isUrl(d.url)) JellyfinSync.original(d.url) else Repo.resolveNow(d.url, pl) }, mapOf("User-Agent" to Http.uaFor(pl)), file, at.total, tag,
                source = { total, t -> at.total = total; tag = t; App.db.setDownloadSource(d.id, total, t) },
                progress = {
                    at.got = file.written
                    if (at.got - saved > 64L shl 20 || at.got < saved) { saved = at.got; App.db.updateDownload(d.id, if (job.stopped) Db.Download.PAUSED else Db.Download.RUNNING, at.got) }
                    if (idleOnly && viewing()) job.lose()
                    changed()
                }, least = Resume.least(d.durationSec))
            var tag = d.tag
        }
        var stream: DownloadStream? = null
        var away = 0
        var said = false
        while (!job.stopped) {
            if (idleOnly && viewing()) { waits(R.string.dl_wait_play); job.pause(5_000); continue }
            job.lost = false
            val g = if (pl.isJellyfin) Link.Grant.OK else job.interruptible { Link.acquireBlocking(hold, pl, null, d.title, vod = true, lost = { job.lose() }) } ?: break
            if (g != Link.Grant.OK) { waits(if (g == Link.Grant.FULL) R.string.dl_wait_place else R.string.link_unreachable); job.pause(PLACE_MS); continue }
            waits(0)
            if (!said) { said = true; App.db.updateDownload(d.id, if (job.stopped) Db.Download.PAUSED else Db.Download.RUNNING); load() }
            Repo.playing(hold, d.url, pl)
            val letSleep = Recorder.awake(app)
            // cut before (its place was wanted): the next one goes on from what is there
            val one = stream ?: s.stream().also { stream = it }
            val step = try { job.run(one) } finally { letSleep(); Repo.playing(hold, null, null); App.main.post { Link.release(hold) } }
            at.got = file.written
            when (step.end) {
                DownloadStream.End.CUT -> stream = null
                DownloadStream.End.AGAIN -> { waits(R.string.dl_wait_server); job.pause(step.waitMs) }
                DownloadStream.End.AWAY -> {
                    if (++away >= AWAY_TRIES) { fail(app, d, file, app.getString(R.string.dl_wait_storage)); return }
                    waits(R.string.dl_wait_storage); job.pause(AWAY_MS)
                }
                DownloadStream.End.DONE -> {
                    App.db.updateDownload(d.id, Db.Download.DONE, file.written)
                    App.db.setDownloadSource(d.id, file.written, null)
                    Journal.add("download", "${d.id} done: ${file.written shr 20} MB in ${file.places.size} files")
                    message(app.getString(R.string.dl_done, d.title))
                    return
                }
                DownloadStream.End.NO_FILE -> { fail(app, d, file, app.getString(R.string.dl_no_file)); return }
                DownloadStream.End.WRITE -> {
                    fail(app, d, file, if ((step.error as? WriteFailed)?.full == true) app.getString(R.string.dl_no_space) else step.error?.message ?: app.getString(R.string.rec_failed)); return
                }
                DownloadStream.End.REFUSED -> { fail(app, d, file, (step.error as? Http.Status)?.let { app.getString(R.string.p_code, it.code) } ?: step.error?.message ?: app.getString(R.string.rec_failed)); return }
            }
            if (step.end != DownloadStream.End.AWAY) away = 0
        }
        file.close()
        val got = file.written.takeIf { it > 0 } ?: d.got
        if (App.db.downloads().any { it.id == d.id && it.pl < 0 }) App.db.updateDownload(d.id, Db.Download.FAILED, got, app.getString(R.string.rec_why_playlist))
        else App.db.updateDownload(d.id, Db.Download.PAUSED, got)
    }

    private fun fail(app: Context, d: Db.Download, file: DownloadFile, why: String) {
        file.close()
        App.db.updateDownload(d.id, Db.Download.FAILED, file.written, why)
        Journal.add("download", "${d.id} failed: $why")
        message(d.title + ": " + why)
    }

    private fun message(text: String) = App.main.post { android.widget.Toast.makeText(App.app, text, android.widget.Toast.LENGTH_LONG).show() }

    /** "The Show S01E02 The Title", "The Film (2021)": without what a file name cannot hold */
    internal fun fileName(title: String, series: String?, season: Int, episode: Int, year: String?, id: Long): String {
        val t = if (series != null) "$series S%02dE%02d $title".format(java.util.Locale.ROOT, season, episode)
            else year?.take(4)?.takeIf { y -> y.length == 4 && y !in title }?.let { "$title ($it)" } ?: title
        // (its number: two accounts may give the same film)
        return t.replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_").trim().trim('.').take(100).trim() + " [$id]"
    }

    /** Where its files go: a folder of its own in the recordings' (a network storage too). */
    private class Folder(private val ctx: Context, private val d: Db.Download) : RecordFile.Store {
        private val name = fileName(d.title, d.series, d.season, d.episode, d.year, d.id)
        override fun place(n: Int, ext: String, device: Boolean): String =
            NetStorage.join(NetStorage.join(Recorder.place(ctx), SUB), name + (if (n == 0) "" else " - ${n + 1}") + ".$ext")
        override fun isNet(place: String) = NetStorage.isNet(place)
        override fun open(place: String, append: Boolean): OutputStream {
            if (isNet(place)) { if (!append) NetStorage.mkdirs(place.substringBeforeLast('/')); return NetStorage.writeLong(place, append) }
            File(place).parentFile?.mkdirs()
            return FileOutputStream(place, append)
        }
        override fun size(place: String): Long = if (!isNet(place)) File(place).length() else try { NetStorage.sizeNow(place) } catch (_: IOException) { -1 }
        @android.annotation.SuppressLint("UsableSpace") // what is there now, not what the system could clear
        override fun free(place: String): Long = if (isNet(place)) NetStorage.free(place) else generateSequence(File(place).parentFile) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0
        override fun limit(place: String) = NetStorage.limit(place)
        override fun changed(places: List<String>) { App.db.setDownloadFile(d.id, places) }
        override fun delete(place: String) { if (isNet(place)) NetStorage.delete(place) else File(place).delete() }
    }
}
