package com.thoxy.teluma.util

import java.io.File

/**
 * Size accounting and least-recently-used trimming of a cache folder (the image cache). A file's last-modified time is
 * its last use: [touch] it when it is read. Plain java.io, so it is unit-tested on the JVM.
 */
class DiskLru(val dir: File) {
    /** files being written end with this; one left behind is the leftover of a crash */
    companion object { const val TMP = ".tmp" }

    private fun files(): Array<File> = dir.listFiles()?.filter { it.isFile }?.toTypedArray() ?: emptyArray()

    /** bytes used by the finished files (and the leftovers) */
    fun size(): Long = files().sumOf { it.length() }

    fun touch(f: File) { f.setLastModified(System.currentTimeMillis()) }

    /**
     * When more than [max] bytes are used, deletes the least recently used files until [target] bytes (at most [max]) are left.
     * Returns the number of bytes freed.
     */
    fun trim(max: Long, target: Long = max * 3 / 4): Long {
        // each file is stat'ed once: a comparator asking the disk per comparison makes ~100,000 stats for 5,000 files,
        // and a file changing during the sort could break the comparator's contract
        val all = files().map { Entry(it, it.length(), it.lastModified()) }
        var total = all.sumOf { it.length }
        if (total <= max) return 0
        val goal = minOf(target, max)
        var freed = 0L
        // oldest use first; same time: biggest first (frees the space with fewer deletions)
        for (e in all.sortedWith(compareBy<Entry> { it.used }.thenByDescending { it.length })) {
            if (total <= goal) break
            if (e.file.delete()) { total -= e.length; freed += e.length }
        }
        return freed
    }

    private class Entry(@JvmField val file: File, @JvmField val length: Long, @JvmField val used: Long)

    /** Leftovers of downloads that never finished ([TMP] files older than [olderThanMs]). */
    fun cleanTemp(olderThanMs: Long = 60_000L): Int {
        val limit = System.currentTimeMillis() - olderThanMs
        return files().count { it.name.endsWith(TMP) && it.lastModified() < limit && it.delete() }
    }

    /** Deletes everything; returns the bytes freed. */
    fun clear(): Long = files().sumOf { f -> val n = f.length(); if (f.delete()) n else 0L }
}
