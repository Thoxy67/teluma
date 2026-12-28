package com.thoxy.teluma.feature

import android.content.Context
import com.thoxy.teluma.App
import com.thoxy.teluma.util.remote.RemoteFs
import com.thoxy.teluma.util.smb.SmbClient
import com.thoxy.teluma.util.smb.SmbConfig
import com.thoxy.teluma.util.sftp.SftpConfig
import com.thoxy.teluma.util.sftp.SftpFs
import com.thoxy.teluma.util.sftp.SshKeys
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * The network storages of the file picker ("Setup SMB" / "Setup SFTP" / Google Drive): saved servers, listed as roots next to the
 * storage devices, for the backups and the recordings folder.
 *
 * A place on one of them is written net://<id>/<path in the share or under the SFTP folder>; a place on the device
 * is a plain path, so the settings that hold a folder or a file (recordings folder, recording files) take either.
 * The servers and their passwords stay in the app's private preferences ("teluma_net"), outside the backups, and
 * are never logged.
 */
object NetStorage {
    const val SMB = 0
    const val SFTP = 1
    /** the account is [GoogleDrive]'s; nothing of it is in a [Server] */
    const val DRIVE = 2
    private const val PREFIX = "net://"

    class Server(
        val id: String, val kind: Int, val name: String, val host: String, val port: Int,
        /** SMB: the share; SFTP: the folder (empty = the home folder) */
        val share: String, val user: String, val password: String, val domain: String = "",
        /** SFTP: sign in with the app's key */
        val useKey: Boolean = false,
        /** SFTP: the host key accepted ("SHA256:…"), empty until the first connection */
        val hostKey: String = "",
    ) {
        /** what the picker shows */
        val label get() = name.ifBlank { if (kind == SMB) "$host/$share" else "$user@$host" }

        fun json(): JSONObject = JSONObject().put("id", id).put("kind", kind).put("name", name).put("host", host).put("port", port)
            .put("share", share).put("user", user).put("password", password).put("domain", domain).put("useKey", useKey).put("hostKey", hostKey)

        fun copy(hostKey: String = this.hostKey) = Server(id, kind, name, host, port, share, user, password, domain, useKey, hostKey)

        override fun toString() = "Server($id, $kind, $host:$port)" // never the password

        companion object {
            fun of(o: JSONObject) = Server(o.getString("id"), o.optInt("kind"), o.optString("name"), o.optString("host"), o.optInt("port"),
                o.optString("share"), o.optString("user"), o.optString("password"), o.optString("domain"), o.optBoolean("useKey"), o.optString("hostKey"))
        }
    }

    private val prefs get() = App.app.getSharedPreferences("teluma_net", Context.MODE_PRIVATE)

    fun all(): List<Server> = try {
        val a = JSONArray(prefs.getString("servers", "[]"))
        (0 until a.length()).map { Server.of(a.getJSONObject(it)) }
    } catch (_: Throwable) { emptyList() }

    fun get(id: String) = all().firstOrNull { it.id == id }

    fun save(s: Server) {
        val l = all().filter { it.id != s.id } + s
        prefs.edit().putString("servers", JSONArray().apply { l.forEach { put(it.json()) } }.toString()).apply()
    }

    fun remove(id: String) {
        prefs.edit().putString("servers", JSONArray().apply { all().filter { it.id != id }.forEach { put(it.json()) } }.toString()).apply()
    }

    fun newId() = java.lang.Long.toString(System.currentTimeMillis(), 36)

    /** a new connection to [s] (the caller closes it); it connects on its first call */
    fun open(s: Server): RemoteFs = when (s.kind) {
        SMB -> SmbClient(SmbConfig(s.host, s.share, s.user, s.password, s.domain, s.port.takeIf { it > 0 } ?: 445))
        DRIVE -> GoogleDrive.open()
        else -> openSftp(s)
    }

    private fun openSftp(s: Server): RemoteFs = SftpFs(SftpConfig(s.host, s.port.takeIf { it > 0 } ?: 22, s.user, s.password,
        privateKey = if (s.useKey) key() else null, path = s.share, hostKey = s.hostKey.ifEmpty { null }))

    /** the app's own SSH key (Ed25519 seed), made on first use; its public half goes into the server's authorized_keys */
    @Synchronized fun key(): ByteArray {
        prefs.getString("ssh_key", null)?.let { h -> return ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
        val k = SshKeys.generate()
        prefs.edit().putString("ssh_key", k.joinToString("") { "%02x".format(it) }).apply()
        return k
    }

    /** "ssh-ed25519 AAAA… teluma", for authorized_keys */
    fun publicKey(): String = SshKeys.publicKeyOpenSsh(key(), "teluma")

    /** connects and signs in now (Test connection); throws what went wrong */
    fun test(s: Server) {
        open(s).use { fs -> if (s.kind == DRIVE) GoogleDrive.client.free() else if (fs is SmbClient) fs.connect() else if (fs is SftpFs) fs.connect() }
    }

    // ------------------------------------------------------------------ places: plain paths or net://id/path

    fun isNet(place: String) = place.startsWith(PREFIX)
    fun place(s: Server, path: String) = PREFIX + s.id + "/" + path.trim('/')
    fun serverOf(place: String): Server? = if (isNet(place)) get(place.removePrefix(PREFIX).substringBefore('/')) else null
    fun pathOf(place: String) = place.removePrefix(PREFIX).substringAfter('/', "")
    fun join(place: String, name: String) = if (isNet(place)) place.trimEnd('/') + "/" + name else File(place, name).path
    fun nameOf(place: String) = place.trimEnd('/').substringAfterLast('/')

    /** what a place is shown as: the server's name and the path, or the path */
    fun label(place: String): String {
        if (!isNet(place)) return place
        val s = serverOf(place) ?: return place
        val p = pathOf(place)
        return if (p.isEmpty()) s.label else s.label + "/" + p
    }

    /** a place that can be written to: a folder of the device, or a reachable folder of a saved server */
    fun writableDir(place: String): Boolean = if (!isNet(place)) {
        val f = File(place); try { (f.isDirectory || f.mkdirs()) && f.canWrite() } catch (_: Throwable) { false }
    } else try {
        val s = serverOf(place) ?: return false
        open(s).use { fs -> val p = pathOf(place); if (p.isNotEmpty()) fs.mkdirs(p); p.isEmpty() || fs.stat(p)?.dir == true }
    } catch (_: Throwable) { false }

    /** reads a whole file of a server (a backup) */
    fun readText(place: String): String {
        val s = serverOf(place) ?: throw java.io.FileNotFoundException(place)
        return open(s).use { fs -> fs.openRead(pathOf(place)).use { com.thoxy.teluma.util.Http.readCapped(it, 64 shl 20).toString(Charsets.UTF_8) } }
    }

    /** a stream writing [place]; closing it closes the connection */
    fun write(place: String, append: Boolean = false): OutputStream {
        val s = serverOf(place) ?: throw java.io.FileNotFoundException(place)
        val fs = open(s)
        val out = try { fs.openWrite(pathOf(place), append) } catch (e: Throwable) { fs.close(); throw e }
        return object : java.io.FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() { try { out.close() } finally { fs.close() } }
        }
    }

    /** [write] for a file that takes long and must not be lost (a recording, a download): one that goes to Drive is kept on the device until it is there */
    fun writeLong(place: String, append: Boolean): OutputStream {
        val s = serverOf(place) ?: throw java.io.FileNotFoundException(place)
        return if (s.kind == DRIVE) GoogleDrive.write(pathOf(place), append) else write(place, append)
    }

    /** the largest part of such a file */
    fun limit(place: String): Long = if (isNet(place) && serverOf(place)?.kind == DRIVE) GoogleDrive.limit() else Long.MAX_VALUE

    /** bytes left where [place] is; 0: not known */
    fun free(place: String): Long = try { if (serverOf(place)?.kind == DRIVE) GoogleDrive.client.free().coerceAtLeast(0) else 0 } catch (_: Exception) { 0 }

    /** a stream reading [place] from [offset]; closing it closes the connection */
    fun read(place: String, offset: Long = 0): InputStream {
        val s = serverOf(place) ?: throw java.io.FileNotFoundException(place)
        val fs = open(s)
        val inp = try { fs.openRead(pathOf(place), offset) } catch (e: Throwable) { fs.close(); throw e }
        return object : java.io.FilterInputStream(inp) {
            override fun close() { try { inp.close() } finally { fs.close() } }
        }
    }

    /** size of a file of a server, -1 when it cannot be reached */
    fun size(place: String): Long = try { serverOf(place)?.let { s -> open(s).use { it.stat(pathOf(place))?.size } } ?: -1 } catch (_: Throwable) { -1 }

    /** the same, 0 when there is no such file; throws when the server cannot be asked */
    fun sizeNow(place: String): Long { val s = serverOf(place) ?: throw java.io.FileNotFoundException(place); return open(s).use { it.stat(pathOf(place))?.size ?: 0 } }

    fun mkdirs(place: String) { val s = serverOf(place) ?: throw java.io.FileNotFoundException(place); val p = pathOf(place); if (p.isNotEmpty()) open(s).use { it.mkdirs(p) } }

    fun delete(place: String) { try { serverOf(place)?.let { s -> open(s).use { it.delete(pathOf(place)) } } } catch (_: Throwable) {} }
}
