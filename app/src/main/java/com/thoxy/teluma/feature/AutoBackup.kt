package com.thoxy.teluma.feature

import android.content.Context
import com.thoxy.teluma.App
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > General > Automatic backup: the file of [Backup] written every few days to a folder of the device or of a
 * network storage, the oldest ones deleted. Looked at after the app starts and by [SyncJob].
 */
object AutoBackup {
    private const val DAY = 86_400_000L
    private const val PREFIX = "Teluma_auto_"
    private val NAME = Regex(Regex.escape(PREFIX) + "\\d{8}_\\d{6}" + Regex.escape(Backup.EXT))
    val DAYS = listOf(0, 1, 2, 3, 4, 5, 6, 7)
    val KEEP = listOf(1, 3, 5, 10, 20)

    /** 0: off */
    var days: Int get() = App.prefs.i("bk_every", 0); set(v) = App.prefs.setI("bk_every", v)
    var keep: Int get() = App.prefs.i("bk_keep", 5).coerceAtLeast(1); set(v) = App.prefs.setI("bk_keep", v)
    /** a path or a net:// place */
    var dir: String? get() = App.prefs.sv("bk_dir"); set(v) = App.prefs.setSv("bk_dir", v)
    val last: Long get() = App.prefs.sv("bk_last")?.toLongOrNull() ?: 0
    /** why the last try failed, null when it did not */
    val error: String? get() = App.prefs.sv("bk_err")

    internal fun due(last: Long, days: Int, now: Long) = days > 0 && (now - last >= days * DAY || last > now)

    /** what is to be deleted among [names] so that the [keep] latest of our own files stay */
    internal fun old(names: List<String>, keep: Int) = names.filter { NAME.matches(it) }.sortedDescending().drop(keep)

    fun runIfDue(ctx: Context) {
        val now = System.currentTimeMillis()
        if (dir == null || !com.thoxy.teluma.data.SyncGuard.clockPlausible(now) || !due(last, days, now)) return
        // no playlist: nothing worth keeping, and the good files would leave one after the other
        if (App.db.playlists().isEmpty()) return
        run(ctx)
    }

    /** Writes one now; true when it is there. Not for the UI thread. */
    @Synchronized
    fun run(ctx: Context): Boolean {
        val d = dir ?: return false
        val name = PREFIX + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()) + Backup.EXT
        val place = NetStorage.join(d, name)
        val net = NetStorage.isNet(d)
        try {
            val bytes = Backup.write(ctx).toByteArray()
            (if (net) NetStorage.write(place) else File(d).let { it.mkdirs(); File(place).outputStream() }).use { it.write(bytes) }
            val size = if (net) NetStorage.size(place) else File(place).length()
            if (size != bytes.size.toLong()) throw java.io.IOException("$size / ${bytes.size}")
        } catch (e: Exception) {
            // half a file is no backup
            if (net) NetStorage.delete(place) else File(place).delete()
            App.prefs.setSv("bk_err", e.message ?: e.javaClass.simpleName)
            return false
        }
        App.prefs.setSv("bk_last", System.currentTimeMillis().toString())
        App.prefs.setSv("bk_err", null)
        try {
            if (net) NetStorage.serverOf(d)?.let { s -> NetStorage.open(s).use { fs ->
                val p = NetStorage.pathOf(d)
                for (n in old(fs.list(p).map { it.name }, keep)) fs.delete(if (p.isEmpty()) n else "$p/$n")
            } } else for (n in old(File(d).list().orEmpty().toList(), keep)) File(d, n).delete()
        } catch (e: Exception) { android.util.Log.w("Teluma", "old backups: $e") }
        return true
    }
}
