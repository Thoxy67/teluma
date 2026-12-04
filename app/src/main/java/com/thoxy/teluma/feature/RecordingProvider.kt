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
import java.io.File
import java.io.FileNotFoundException

/**
 * Lends the file of a done recording to another player app ("Open in external player"): content://<app>.recordings/<id>,
 * read only, and only for a recording the database knows. A recording on a network storage (net://…) is lent the same
 * way, and this is also how the app's own players read it: a seekable file descriptor whose reads go to the share
 * (StorageManager.openProxyFileDescriptor, Android 8), so ExoPlayer and mpv seek in it as in a local file.
 */
class RecordingProvider : ContentProvider() {
    override fun onCreate() = true

    private fun recordingOf(uri: Uri): Db.Recording {
        val id = uri.lastPathSegment?.toLongOrNull() ?: throw FileNotFoundException(uri.toString())
        return App.db.recordings().firstOrNull { it.id == id }?.takeIf { it.file != null } ?: throw FileNotFoundException(uri.toString())
    }

    private fun fileOf(uri: Uri): File {
        val path = recordingOf(uri).file!!
        return File(path).takeIf { it.isFile } ?: throw FileNotFoundException(path)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        val r = recordingOf(uri)
        if (NetStorage.isNet(r.file!!)) return openNet(r.file)
        return ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** a file of a network storage as a seekable descriptor; its own connection, closed with it */
    private fun openNet(place: String): ParcelFileDescriptor {
        val s = NetStorage.serverOf(place) ?: throw FileNotFoundException(place)
        val fs = NetStorage.open(s)
        val path = NetStorage.pathOf(place)
        val size = try { fs.stat(path)?.size } catch (e: java.io.IOException) { fs.close(); throw FileNotFoundException(e.message) } ?: run { fs.close(); throw FileNotFoundException(place) }
        val sm = context!!.getSystemService(StorageManager::class.java)
        return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = size
            override fun onRead(offset: Long, n: Int, data: ByteArray): Int {
                var got = 0
                try {
                    while (got < n) {
                        val k = fs.read(path, offset + got, data, got, n - got)
                        if (k <= 0) break
                        got += k
                    }
                } catch (e: java.io.IOException) { if (got == 0) throw ErrnoException("read", OsConstants.EIO) }
                return got
            }
            override fun onRelease() { try { fs.close() } catch (_: Throwable) {} }
        }, handler)
    }

    override fun getType(uri: Uri) = "video/mp2t"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val r = recordingOf(uri)
        val (name, size) = if (NetStorage.isNet(r.file!!)) NetStorage.nameOf(r.file) to r.size else fileOf(uri).let { it.name to it.length() }
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(name, size)) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        /** the thread the network reads of [openNet] run on */
        private val handler by lazy { android.os.Handler(android.os.HandlerThread("rec-net").apply { start() }.looper) }

        fun uri(ctx: Context, id: Long): Uri = Uri.parse("content://${ctx.packageName}.recordings/$id")
    }
}
