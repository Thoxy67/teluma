package com.thoxy.teluma.feature

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.ui.MainActivity
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * "Save to Downloads" (Teluma addition): a done recording copied where every app and a computer find it, whole (its
 * parts one after the other, also from a network storage: [RecordingProvider] reads them). The recording itself stays.
 */
object RecordingExport {
    /** the recordings being copied (main thread) */
    private val running = HashSet<Long>()
    private const val FOLDER = "Teluma"

    fun save(act: MainActivity, r: Db.Recording) {
        // before Android 10 the folder is written directly, which has to be allowed
        if (Build.VERSION.SDK_INT < 29) act.withPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) { ok -> if (ok) copy(r) else say(R.string.r_save_failed) }
        else copy(r)
    }

    private fun say(id: Int, vararg a: Any) { MainActivity.current?.let { it.toast(it.getString(id, *a)) } }

    private fun copy(r: Db.Recording) {
        if (!running.add(r.id)) { say(R.string.r_saving); return }
        say(R.string.r_saving)
        // a thread of its own: several gigabytes would keep one of the shared ones for minutes
        Thread({
            val name = try { write(r) } catch (_: Throwable) { null }
            App.main.post { running -= r.id; if (name != null) say(R.string.r_saved, name) else say(R.string.r_save_failed) }
        }, "recording-export").start()
    }

    private fun write(r: Db.Recording): String {
        val ctx = App.app
        val src = RecordingProvider.uri(ctx, r.id)
        val type = ctx.contentResolver.getType(src) ?: "video/mp2t"
        val name = fileName(r.title, java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.ROOT).format(java.util.Date(r.start)), if (type == "video/mp4") "mp4" else "ts")
        fun from(o: OutputStream) = (ctx.contentResolver.openInputStream(src) ?: throw IOException(r.title)).use { it.copyTo(o, 1 shl 18) }
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
            dir.mkdirs()
            val f = File(dir, name)
            try { f.outputStream().use { from(it) } } catch (t: Throwable) { f.delete(); throw t }
            android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.path), arrayOf(type), null)
            return name
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            // hidden from the other apps until it is whole (Android removes one left so by a stopped app)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val to: Uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IOException(name)
        try {
            (ctx.contentResolver.openOutputStream(to) ?: throw IOException(name)).use { from(it) }
            ctx.contentResolver.update(to, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) { ctx.contentResolver.delete(to, null, null); throw t }
        return name
    }

    /** "The news 2026-12-24 20.00.ts": the title without what a file name cannot hold, not too long for any storage. */
    internal fun fileName(title: String, at: String, ext: String): String {
        val t = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ").replace(Regex("\\s+"), " ").trim().trim('.').take(80).trim()
        return listOf(t, at).filter { it.isNotEmpty() }.joinToString(" ") + "." + ext
    }
}
