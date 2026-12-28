package com.thoxy.teluma.feature

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.ui.MainActivity
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * What happened lately, kept on the device (Teluma addition): the app's starts, updates that failed, playback errors,
 * recordings, what the linked devices decided, and the crash that ended it last time. Bounded ([JournalFile]), masked as
 * it is written ([LogMask]). It goes nowhere by itself: the user makes a report of it (Settings > About) and shares it.
 */
object Journal {
    private const val MAX_LINE = 1_000
    private const val LOGCAT_LINES = 800

    @Volatile private var file: JournalFile? = null
    @Volatile private var mask = LogMask("")
    /** one thread, in order; when too much comes at once, the rest is dropped rather than kept in memory */
    private val writer = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(256), { r -> Thread(r, "journal").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
        .apply { allowCoreThreadTimeOut(true) }

    fun start(ctx: Context) {
        val dir = File(ctx.noBackupFilesDir, "journal")
        // the salt first: nothing is written without it
        mask = LogMask(salt(dir))
        file = JournalFile(dir)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // written at once, on this thread: the process ends right after
            try { file?.add(masked("crash", "in ${t.name}: " + android.util.Log.getStackTraceString(e).take(8_000))) } catch (_: Throwable) {}
            before?.uncaughtException(t, e)
        }
        add("app", "start ${version(ctx)}, Android ${Build.VERSION.RELEASE}")
    }

    /** One line more (from any thread; nothing before [start], as in tests). */
    fun add(tag: String, text: String) {
        val f = file ?: return
        val at = System.currentTimeMillis()
        writer.execute { try { f.add(masked(tag, text.take(MAX_LINE), at)) } catch (_: Exception) {} }
    }

    private fun masked(tag: String, text: String, at: Long = System.currentTimeMillis()) =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(at)) + " " + tag + " " + mask.text(text)

    private fun salt(dir: File): String {
        val f = File(dir, "salt")
        try { f.readText().takeIf { it.length >= 16 }?.let { return it } } catch (_: IOException) {}
        val s = java.util.UUID.randomUUID().toString()
        try { dir.mkdirs(); f.writeText(s) } catch (_: IOException) {}
        return s
    }

    // ---- the report

    private fun version(ctx: Context): String = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    /** the words of this device's user that no rule could tell from others: names given, servers, logins */
    private fun hidden(): List<String> {
        val out = ArrayList<String>()
        for (p in App.db.playlists()) {
            out += p.name; out += p.user; out += p.pass
            out += p.pass.split(Regex("[^A-Za-z0-9]+")).filter { it.length >= 8 }
            com.thoxy.teluma.feature.link.Slots.credentials(p.url, p.user, p.pass)?.let { out += it.first; out += it.second }
            out += hostOf(p.url)
        }
        for (s in NetStorage.all()) { out += s.name; out += s.host; out += s.share; out += s.user; out += s.password; out += s.domain }
        for (r in App.db.recordings()) { out += r.title; out += r.chName }
        for (d in App.db.downloads()) { out += d.title; d.series?.let { out += it } }
        for (r in SeriesRules.all) out += r.title
        try {
            Link.code?.let { out += it; out += Link.display(it) }
            out += Link.deviceName
            for (p in Link.peers.values) out += p.name
            for (e in Link.rights.all()) { out += e.name; out += e.alias }
        } catch (_: Exception) {}
        return out
    }

    private fun hostOf(url: String) = url.substringAfter("://", "").substringBefore('/').substringAfterLast('@').substringBefore(':')

    private fun kindOf(p: Playlist) = when (p.type) { Playlist.TYPE_XTREAM -> "Xtream"; Playlist.TYPE_STALKER -> "Stalker"; Playlist.TYPE_JELLYFIN -> "Jellyfin"; else -> "M3U" }

    /** what this app itself wrote to the system's log since it started (it can read no other's) */
    private fun logcat(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "$LOGCAT_LINES").redirectErrorStream(true).start()
        try { p.inputStream.bufferedReader().use { it.readText() } } finally { p.destroy() }
    } catch (e: IOException) { "logcat: ${e.message}" }

    @android.annotation.SuppressLint("UsableSpace") // what is there now, not what the system could clear
    private fun write(ctx: Context): File {
        val m = ctx.resources.displayMetrics
        val head = buildString {
            appendLine("Teluma ${version(ctx)}")
            appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("${m.widthPixels} x ${m.heightPixels}, ${Locale.getDefault().toLanguageTag()}, heap ${Runtime.getRuntime().maxMemory() shr 20} MB, free ${ctx.filesDir.usableSpace shr 20} MB")
            appendLine("engine ${App.prefs.engine}, playlists: ${App.db.playlists().joinToString { kindOf(it) }.ifEmpty { "none" }}")
            appendLine("linked devices: ${if (Link.enabled) Link.peers.size.toString() else "off"}")
        }
        // what was just said is in it too
        try { writer.submit(Runnable { }).get(2, TimeUnit.SECONDS) } catch (_: Exception) {}
        val all = LogMask(salt(File(ctx.noBackupFilesDir, "journal")), hidden())
        val f = report(ctx)
        f.parentFile?.mkdirs()
        f.writeText(head + "\n--- journal\n" + all.text(file?.read().orEmpty()) + "\n--- log\n" + all.text(logcat()))
        return f
    }

    /** the last report made, the only file [RecordingProvider] lends beside the recordings */
    internal fun report(ctx: Context) = File(ctx.cacheDir, "report/teluma-report.txt")

    /** Makes the report (off the UI thread), then [use] with it on the UI thread. */
    private fun make(act: MainActivity, use: (File) -> Unit) {
        App.io.execute {
            val f = try { write(act.applicationContext) } catch (e: Exception) { android.util.Log.w("Teluma", "report: $e"); null }
            App.main.post { if (f != null) use(f) else act.toast(act.getString(R.string.a_report_failed)) }
        }
    }

    fun share(act: MainActivity) = make(act) {
        val uri = RecordingProvider.report(act)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "Teluma")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // (the permission to read goes with the clip through the system's chooser)
        send.clipData = ClipData.newRawUri(null, uri)
        try { act.startActivity(Intent.createChooser(send, null)) } catch (_: Exception) { act.toast(act.getString(R.string.a_report_failed)) }
    }

    /** a TV has nothing to share with: the file goes where a computer or another app finds it */
    fun save(act: MainActivity) {
        fun go() = make(act) { f ->
            App.io.execute {
                val name = "teluma-report " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(Date()) + ".txt"
                val ok = try { toDownloads(act.applicationContext, f, name); true } catch (_: Exception) { false }
                App.main.post { act.toast(if (ok) act.getString(R.string.r_saved, name) else act.getString(R.string.a_report_failed)) }
            }
        }
        if (Build.VERSION.SDK_INT >= 29) go()
        else act.withPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) { if (it) go() else act.toast(act.getString(R.string.a_report_failed)) }
    }

    private fun toDownloads(ctx: Context, f: File, name: String) {
        if (Build.VERSION.SDK_INT < 29) {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Teluma")
            dir.mkdirs()
            f.copyTo(File(dir, name), overwrite = true)
            return
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Teluma")
        }
        val to = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IOException(name)
        try { (ctx.contentResolver.openOutputStream(to) ?: throw IOException(name)).use { o -> f.inputStream().use { it.copyTo(o) } } }
        catch (e: Exception) { ctx.contentResolver.delete(to, null, null); throw e }
    }
}

/** Two files of at most [max] bytes in [dir]: the one being written, and the one before it. The oldest lines go. */
internal class JournalFile(private val dir: File, private val max: Long = 256L shl 10) {
    private val now get() = File(dir, "journal.txt")
    private val old get() = File(dir, "journal.1.txt")

    @Synchronized fun add(line: String) {
        dir.mkdirs()
        val b = (line + "\n").toByteArray()
        if (now.length() + b.size > max) { old.delete(); now.renameTo(old) }
        java.io.FileOutputStream(now, true).use { it.write(b) }
    }

    @Synchronized fun read(): String = listOf(old, now).filter { it.isFile }.joinToString("") { it.readText() }
}
