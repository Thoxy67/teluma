package com.thoxy.teluma.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * The bridge's HTTP/1.1 servers.
 *
 * - adb (always on in debug builds): an abstract Unix socket, reached from the computer with
 *   `adb forward tcp:PORT localabstract:<name>`. Only the shell user (adb), root and the app itself may talk to it (the
 *   peer's uid is checked), so no other app of the device can, and no token is needed. That path is trusted: it may
 *   reveal passwords when asked.
 * - network (off; turned on by the `bridge.network` command or adb): a TCP port on every interface, each request
 *   carrying the token, switching itself off after its time.
 */
object BridgeServer {
    const val TAG = "TelumaBridgeQuiet"
    const val NET_PORT = 8765
    private const val SHELL_UID = 2000

    fun socketName(pkg: String) = "teluma_bridge_$pkg"

    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "bridge-conn").apply { isDaemon = true } }

    @Volatile private var local: LocalServerSocket? = null
    @Volatile private var net: ServerSocket? = null
    @Volatile var netToken: String? = null; private set
    @Volatile var netUntil = 0L; private set
    @Volatile var netPort = 0; private set

    fun startLocal(pkg: String) {
        if (local != null) return
        val s = try { LocalServerSocket(socketName(pkg)) } catch (t: Throwable) { Log.w(TAG, "bridge socket: $t"); return }
        local = s
        Thread({
            while (true) {
                val c = try { s.accept() } catch (_: Throwable) { break }
                pool.execute { serveLocal(c) }
            }
        }, "bridge-local").apply { isDaemon = true; start() }
        Log.i("TelumaBridge", "bridge on localabstract:${socketName(pkg)}")
    }

    private fun serveLocal(c: LocalSocket) {
        c.use {
            val uid = try { c.peerCredentials.uid } catch (_: Throwable) { -1 }
            if (uid != SHELL_UID && uid != 0 && uid != android.os.Process.myUid()) return
            loop(c.inputStream, c.outputStream, token = null, trusted = true)
        }
    }

    /** Network mode for [minutes] (0: off). Returns the token. */
    @Synchronized fun network(on: Boolean, minutes: Int, port: Int = NET_PORT): String? {
        net?.let { runCatching { it.close() } }; net = null; netToken = null; netUntil = 0; netPort = 0
        if (!on) { Events.event("bridge", mapOf("network" to "off")); return null }
        val s = try { ServerSocket(port, 16, InetAddress.getByName("0.0.0.0")) } catch (_: Throwable) { ServerSocket(0, 16, InetAddress.getByName("0.0.0.0")) }
        val tok = Auth.newToken()
        net = s; netToken = tok; netPort = s.localPort
        netUntil = System.currentTimeMillis() + minutes * 60_000L
        Thread({
            while (true) {
                val c = try { s.accept() } catch (_: Throwable) { break }
                if (System.currentTimeMillis() > netUntil) { runCatching { c.close() }; network(false, 0); break }
                pool.execute { c.use { cs -> cs.soTimeout = 120_000; loop(cs.getInputStream(), cs.getOutputStream(), tok, trusted = false) } }
            }
        }, "bridge-net").apply { isDaemon = true; start() }
        // switches itself off when its time is up, even with nobody connecting
        val gen = s
        com.thoxy.teluma.App.main.postDelayed({ if (net === gen) network(false, 0) }, minutes * 60_000L)
        Events.event("bridge", mapOf("network" to "on", "port" to netPort, "minutes" to minutes))
        return tok
    }

    private fun loop(inp: InputStream, out: OutputStream, token: String?, trusted: Boolean) {
        val bin = java.io.BufferedInputStream(inp)
        val bout = java.io.BufferedOutputStream(out, 65536)
        try {
            while (true) {
                val r = HttpReq.read(bin) ?: break
                if (!Auth.allowed(r, token)) {
                    write(bout, 401, "application/json", Json.write(mapOf("ok" to false, "error" to mapOf("code" to "unauthorized", "message" to "token required", "hint" to "Authorization: Bearer <token> (bridge.network shows it)"))).toByteArray(), r.keepAlive)
                    if (!r.keepAlive) break else continue
                }
                val (code, type, body) = route(r, trusted)
                write(bout, code, type, body, r.keepAlive)
                if (!r.keepAlive) break
            }
        } catch (_: Throwable) {}
        runCatching { bout.flush() }
    }

    /** POST /rpc (the JSON request), GET /rpc?cmd=..&k=v (a quick call), GET /shot.jpg (a picture), GET /health */
    fun route(r: HttpReq, trusted: Boolean): Triple<Int, String, ByteArray> = when {
        r.path == "/health" -> Triple(200, "application/json", "{\"ok\":true}".toByteArray())
        r.path == "/shot.jpg" || r.path == "/shot.png" -> try {
            val bmp = Ui.shot(r.query["w"]?.toIntOrNull() ?: 480, r.query["video"] == "1")
            val o = java.io.ByteArrayOutputStream()
            val png = r.path.endsWith("png")
            bmp.compress(if (png) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG, r.query["q"]?.toIntOrNull() ?: 70, o)
            Triple(200, if (png) "image/png" else "image/jpeg", o.toByteArray())
        } catch (t: Throwable) { Triple(500, "application/json", Json.write(mapOf("ok" to false, "error" to mapOf("code" to "shot_failed", "message" to t.toString()))).toByteArray()) }
        r.path == "/rpc" && r.method == "POST" -> Triple(200, "application/json", Bridge.handle(r.body, trusted).toByteArray())
        r.path == "/rpc" || r.path.startsWith("/rpc/") -> {
            val cmd = r.query["cmd"] ?: r.path.removePrefix("/rpc/").ifEmpty { "help" }
            val args = r.query.filterKeys { it != "cmd" && it != "token" }.mapValues { (_, v) -> if (v.startsWith("{") || v.startsWith("[")) runCatching { Json.parse(v) }.getOrDefault(v) else v }
            Triple(200, "application/json", Json.write(Bridge.handleValue(mapOf("cmd" to cmd, "args" to args), trusted)).toByteArray())
        }
        else -> Triple(404, "application/json", "{\"ok\":false,\"error\":{\"code\":\"not_found\",\"message\":\"POST /rpc\"}}".toByteArray())
    }

    private fun write(o: OutputStream, code: Int, type: String, body: ByteArray, keep: Boolean) {
        o.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "X"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: ${if (keep) "keep-alive" else "close"}\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        o.write(body); o.flush()
    }
}
