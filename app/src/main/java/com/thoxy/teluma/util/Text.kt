package com.thoxy.teluma.util

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

object Text {
    /** A text file of unknown encoding: its byte order mark, UTF-8 when it is valid, else Windows' western one. */
    fun decode(b: ByteArray): String {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        if (at(0) == 0xFF && at(1) == 0xFE) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (at(0) == 0xFE && at(1) == 0xFF) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val from = if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, from, b.size - from)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { String(b, charset("windows-1252")) }
    }

    /** the file name behind a content:// address */
    fun displayName(ctx: Context, u: Uri): String = try {
        ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null } ?: u.lastPathSegment.orEmpty().substringAfterLast('/')
}
