package com.thoxy.teluma.feature

import android.content.Intent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Secrets
import com.thoxy.teluma.util.drive.DriveClient
import com.thoxy.teluma.util.drive.DriveFull
import com.thoxy.teluma.util.drive.DriveSpool
import com.thoxy.teluma.util.drive.GoogleAuth
import com.thoxy.teluma.util.drive.SignedOut
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Google Drive as a network storage ([NetStorage.DRIVE]), with the viewer's own Google Cloud project
 * (docs/google-drive.md): the sign-in by a code typed on another screen, the storage ([DriveClient]), and what waits on
 * the device to be sent there ([DriveSpool]). One account. The tokens are in [Secrets], in no backup.
 */
object GoogleDrive {
    private const val TOKENS = "gdrive_tokens"
    /** always the same: the places of a recording are good again once the account is connected again */
    private const val ID = "gdrive"

    private val auth = GoogleAuth({ DevApi.base("gauth", "https://oauth2.googleapis.com") }, { ApiKeys.driveId }, { ApiKeys.driveSecret }, MetaCache.userAgent,
        kept = { Secrets.text(TOKENS).ifEmpty { null } }, keep = { Secrets.setText(TOKENS, it.orEmpty()) })
    internal val client = DriveClient({ DevApi.base("gdrive", "https://www.googleapis.com") }, MetaCache.userAgent, { auth.token(it) }, { App.app.getString(R.string.gd_full) })

    /** one user of what is sent at a time: the processor and the network stay awake while it goes forward */
    private var letSleep: (() -> Unit)? = null
    private val spool by lazy {
        DriveSpool(File(App.app.filesDir, "drive"), client, working = { on ->
            synchronized(this) {
                if (on) { if (letSleep == null) letSleep = Recorder.awake(App.app) } else { letSleep?.invoke(); letSleep = null }
            }
            if (!on) RecordService.finish()
        }, stuck = { e ->
            Journal.add("drive", "not sent: ${e.javaClass.simpleName}")
            message(when (e) { is DriveFull -> App.app.getString(R.string.gd_full); is SignedOut -> App.app.getString(R.string.gd_signed_out); else -> App.app.getString(R.string.net_failed, e.message ?: "") })
        })
    }
    /** something is on its way there */
    val busy get() = started && spool.busy
    @Volatile private var started = false
    val pending get() = spool.pending

    val connected get() = ApiKeys.driveId.isNotEmpty() && ApiKeys.driveSecret.isNotEmpty() && Secrets.has(TOKENS)
    val server get() = NetStorage.Server(ID, NetStorage.DRIVE, "Google Drive", "", 0, "", "", "")

    // ---- the account

    class Code(val url: String, val code: String)
    @Volatile var code: Code? = null; private set
    /** why the last connection failed */
    @Volatile var error: String? = null; private set
    @Volatile private var attempt = 0

    /** Asks for a code, then waits for the viewer to type it; [changed] runs on the UI thread at each step. */
    fun connect(changed: () -> Unit) {
        val me = ++attempt
        error = null
        Thread({
            try {
                val c = auth.askCode()
                if (me != attempt) return@Thread
                code = Code(c.url, c.code)
                App.main.post(changed)
                var wait = c.everySec
                while (me == attempt) {
                    Thread.sleep(wait * 1000)
                    if (me != attempt) break
                    if (System.currentTimeMillis() > c.until) throw IOException("the code is too old")
                    when (auth.poll(c)) {
                        GoogleAuth.Typed.YES -> { client.forget(); NetStorage.save(server); resume(); break }
                        GoogleAuth.Typed.NOT_YET -> {}
                        GoogleAuth.Typed.SLOWER -> wait += 5
                    }
                }
            } catch (t: Throwable) { if (me == attempt) error = t.message ?: t.javaClass.simpleName }
            if (me == attempt) { code = null; App.main.post(changed) }
        }, "gdrive").start()
    }

    fun cancel() { attempt++; code = null }

    fun disconnect() { cancel(); client.forget(); NetStorage.remove(ID); val tell = auth.signOut(); App.net.execute { tell() } }

    // ---- the storage

    internal fun open() = spool.view()

    /** for a recording or a download: on the device at once, on Drive as fast as that goes */
    internal fun write(path: String, append: Boolean): OutputStream {
        if (!append) {
            if (!connected) throw SignedOut(App.app.getString(R.string.gd_signed_out))
            // known to be full, or found so now; not reached: it is sent later
            val room = if (System.currentTimeMillis() - spool.fullAt < 600_000L) 0 else try { client.free() } catch (e: SignedOut) { throw e } catch (_: IOException) { -1 }
            if (room in 0 until RecordFile.MIN_FREE) throw WriteFailed(App.app.getString(R.string.gd_full), full = true)
        }
        started = true
        return spool.write(path, append)
    }

    /** what to tell the viewer of [e], null: nothing better than "not reached" */
    internal fun refusal(e: IOException): String? = e.message.takeIf { e is SignedOut || e is WriteFailed && e.full }

    /** the largest file worth writing there: it stays on the device until it is sent */
    internal fun limit(): Long = limit(App.app.filesDir.usableSpace)
    internal fun limit(free: Long): Long = (free / 4).coerceIn(64L shl 20, 2L shl 30)

    /** The process starts: what was left is sent. Not for the UI thread. */
    fun resume() {
        if (!Secrets.has(TOKENS) || File(App.app.filesDir, "drive").list().isNullOrEmpty()) return
        started = true
        spool.start()
        if (busy) try { App.app.startForegroundService(Intent(App.app, RecordService::class.java)) } catch (_: Throwable) { /* refused from the background: as long as the process lives */ }
    }

    private fun message(text: String) = App.main.post { android.widget.Toast.makeText(App.app, text, android.widget.Toast.LENGTH_LONG).show() }
}
