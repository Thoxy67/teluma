package com.thoxy.teluma.util

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * What a guide or a playlist is served as: plain, gzip (.gz), xz (.xz), zstd (.zst) or a zip holding the file.
 * Told apart by the first bytes, never by the name: URLs often carry no extension, or a query string after it.
 */
object Unpack {
    private const val BUF = 64 * 1024

    /**
     * The readable content of [source]. It is only called a second time for a zip without any .xml entry,
     * whose first file is then taken (a stream cannot be rewound).
     */
    fun open(source: () -> InputStream): InputStream {
        val b = BufferedInputStream(source(), BUF)
        try {
            if (!isZip(b)) return plain(b)
            entry(b, xmlOnly = true)?.let { return it }
        } catch (t: Throwable) {
            try { b.close() } catch (_: Throwable) {}
            throw t
        }
        b.close()
        val again = BufferedInputStream(source(), BUF)
        try {
            return entry(again, xmlOnly = false) ?: throw IOException("zip: the archive is empty")
        } catch (t: Throwable) {
            try { again.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun head(b: BufferedInputStream): ByteArray {
        val h = ByteArray(6)
        b.mark(h.size)
        var n = 0
        while (n < h.size) { val r = b.read(h, n, h.size - n); if (r < 0) break; n += r }
        b.reset()
        return if (n == h.size) h else h.copyOf(n)
    }

    private fun ByteArray.startsWith(vararg m: Int) = size >= m.size && m.indices.all { this[it] == m[it].toByte() }

    private fun isZip(b: BufferedInputStream) = head(b).startsWith(0x50, 0x4B, 0x03, 0x04)

    /** gzip, xz and zstd are undone, anything else is given as it is; a layer inside a layer too (a .gz gzipped again), three at most. */
    private fun plain(b: BufferedInputStream, layers: Int = 3): InputStream {
        val h = head(b)
        val inner = when {
            h.startsWith(0x1F, 0x8B) -> BufferedInputStream(GZIPInputStream(b, BUF), BUF)
            h.startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> BufferedInputStream(XzInputStream(b), BUF)
            h.startsWith(0x28, 0xB5, 0x2F, 0xFD) -> BufferedInputStream(ZstdInputStream(b), BUF)
            else -> return b
        }
        return if (layers > 1) plain(inner, layers - 1) else inner
    }

    /** The first file of the zip (the first .xml one with [xmlOnly]), itself possibly gzip or xz. */
    private fun entry(b: BufferedInputStream, xmlOnly: Boolean): InputStream? {
        val z = ZipInputStream(b)
        while (true) {
            val e = z.nextEntry ?: return null
            if (e.isDirectory) continue
            if (!xmlOnly || e.name.endsWith(".xml", ignoreCase = true)) return plain(BufferedInputStream(z, BUF))
        }
    }
}
