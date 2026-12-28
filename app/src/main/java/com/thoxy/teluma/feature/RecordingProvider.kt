package com.thoxy.teluma.feature

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.App
import com.thoxy.teluma.util.remote.RemoteFs
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Lends the file of a done recording to another player app ("Open in external player"): content://<app>.recordings/<id>,
 * read only, and only for a recording the database knows. A recording on a network storage (net://…) is lent the same
 * way, one in several files (Db.Recording.files) as if it were one, and this is also how the app's own players read it: a seekable file descriptor whose reads go to the share
 * (StorageManager.openProxyFileDescriptor, Android 8), so ExoPlayer and mpv seek in it as in a local file.
 */
class RecordingProvider : ContentProvider() {
    override fun onCreate() = true

    private class Lent(val files: List<String>, val size: Long)

    /** a recording, or a downloaded film or episode ([download]) */
    private fun recordingOf(uri: Uri): Lent {
        val id = uri.lastPathSegment?.toLongOrNull() ?: throw FileNotFoundException(uri.toString())
        val l = if (uri.pathSegments.firstOrNull() == DOWNLOAD) App.db.downloads().firstOrNull { it.id == id && it.state == Db.Download.DONE }?.let { Lent(it.files, it.got) }
            else App.db.recordings().firstOrNull { it.id == id }?.let { Lent(it.files, it.size) }
        return l?.takeIf { it.files.isNotEmpty() } ?: throw FileNotFoundException(uri.toString())
    }

    private fun fileOf(uri: Uri): File {
        val path = recordingOf(uri).files.first()
        return File(path).takeIf { it.isFile } ?: throw FileNotFoundException(path)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        if (isReport(uri)) return ParcelFileDescriptor.open(Journal.report(context!!), ParcelFileDescriptor.MODE_READ_ONLY)
        val r = recordingOf(uri)
        if (r.files.size > 1 || NetStorage.isNet(r.files.first())) return openParts(r.files)
        return ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** a file, here or on a network storage (its own connection, closed with it) */
    private class Part(place: String) {
        private val net: RemoteFs?
        private val path: String
        private val file: RandomAccessFile?
        val size: Long

        init {
            if (NetStorage.isNet(place)) {
                val fs = NetStorage.open(NetStorage.serverOf(place) ?: throw FileNotFoundException(place))
                net = fs; file = null
                path = NetStorage.pathOf(place)
                size = try { fs.stat(path)?.size } catch (e: IOException) { fs.close(); throw FileNotFoundException(e.message) } ?: run { fs.close(); throw FileNotFoundException(place) }
            } else {
                val f = RandomAccessFile(place, "r")
                net = null; file = f; path = place
                size = f.length()
            }
        }

        fun read(at: Long, b: ByteArray, off: Int, len: Int): Int = net?.read(path, at, b, off, len) ?: file!!.run { seek(at); read(b, off, len) }
        fun close() { try { net?.close(); file?.close() } catch (_: Throwable) {} }
    }

    /** [places] one after the other as a seekable descriptor */
    private fun openParts(places: List<String>): ParcelFileDescriptor {
        val parts = ArrayList<Part>()
        try { places.forEach { parts += Part(it) } } catch (e: Exception) { parts.forEach { it.close() }; throw e as? FileNotFoundException ?: FileNotFoundException(e.message) }
        val size = parts.sumOf { it.size }
        val sm = context!!.getSystemService(StorageManager::class.java)
        return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = size
            override fun onRead(offset: Long, n: Int, data: ByteArray): Int {
                var got = 0
                try {
                    var start = 0L
                    for (p in parts) {
                        while (got < n && offset + got < start + p.size) {
                            val at = offset + got - start
                            val k = p.read(at, data, got, minOf((n - got).toLong(), p.size - at).toInt())
                            if (k <= 0) return got
                            got += k
                        }
                        start += p.size
                    }
                } catch (e: IOException) { if (got == 0) throw ErrnoException("read", OsConstants.EIO) }
                return got
            }
            override fun onRelease() = parts.forEach { it.close() }
        }, handler)
    }

    override fun getType(uri: Uri) = if (isReport(uri)) "text/plain" else when (recordingOf(uri).files.first().substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "ts", "m2ts" -> "video/mp2t"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "avi" -> "video/x-msvideo"; else -> "video/*"
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        if (isReport(uri)) return Journal.report(context!!).let { f ->
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(f.name, f.length())) }
        }
        val r = recordingOf(uri)
        val first = r.files.first()
        val (name, size) = if (r.files.size > 1 || NetStorage.isNet(first)) NetStorage.nameOf(first) to r.size else fileOf(uri).let { it.name to it.length() }
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(name, size)) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        /** the thread the network reads of [openParts] run on */
        private val handler by lazy { android.os.Handler(android.os.HandlerThread("rec-net").apply { start() }.looper) }

        private const val DOWNLOAD = "dl"
        fun download(ctx: Context, id: Long): Uri = Uri.parse("content://${ctx.packageName}.recordings/$DOWNLOAD/$id")

        fun uri(ctx: Context, id: Long): Uri = Uri.parse("content://${ctx.packageName}.recordings/$id")

        /** the report the user shares ([Journal]), lent the same way */
        fun report(ctx: Context): Uri = Uri.parse("content://${ctx.packageName}.recordings/report")
        private fun isReport(uri: Uri) = uri.lastPathSegment == "report"
    }
}
