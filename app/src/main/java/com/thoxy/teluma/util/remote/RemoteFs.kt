package com.thoxy.teluma.util.remote

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A file or folder of a network share. [mtime] in ms since the epoch, 0 when unknown. */
data class RemoteEntry(val name: String, val dir: Boolean, val size: Long, val mtime: Long)

/** The storage is there, but cannot go on in a file it has (Google Drive): what comes next goes to another file. */
class NoAppend(path: String) : IOException("cannot append to $path")

/**
 * A network file system (an SMB share, an SFTP server): what the file picker, the backup and the recorder need.
 * Paths are relative to the root of the share / server, '/'-separated, without a leading slash; "" is the root.
 * Every call blocks (never on the UI thread) and throws IOException on a network or server error.
 * Implementations are thread-safe: the recorder writes while the player reads.
 */
interface RemoteFs : Closeable {
    /** the folders and files of [path] ("." and ".." left out), in no particular order */
    @Throws(IOException::class) fun list(path: String): List<RemoteEntry>
    /** null when [path] does not exist */
    @Throws(IOException::class) fun stat(path: String): RemoteEntry?
    /** reads [path] from [offset] on, sequentially; read-ahead allowed */
    @Throws(IOException::class) fun openRead(path: String, offset: Long = 0): InputStream
    /** at most [len] bytes of [path] at [offset] into [buf]; -1 at the end of the file (random access, for playback) */
    @Throws(IOException::class) fun read(path: String, offset: Long, buf: ByteArray, off: Int, len: Int): Int
    /** creates or truncates [path] ([append]: keeps it and writes at its end); the parent folder must exist */
    @Throws(IOException::class) fun openWrite(path: String, append: Boolean = false): OutputStream
    /** creates [path] and its missing parents; nothing when it exists */
    @Throws(IOException::class) fun mkdirs(path: String)
    /** deletes a file (or an empty folder) */
    @Throws(IOException::class) fun delete(path: String)
    @Throws(IOException::class) fun rename(from: String, to: String)
}
