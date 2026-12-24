package com.thoxy.teluma.bridge

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.thoxy.teluma.App

/**
 * Starts the bridge with the process (a provider is created before the app's onCreate: the start is posted after it),
 * and answers `adb shell content call --uri content://<pkg>.bridge --method rpc --arg '<json>'` without any port.
 * Only adb (shell), root and the app itself are answered.
 */
class BridgeEntry : ContentProvider() {
    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        Handler(Looper.getMainLooper()).post { BridgeMain.start(ctx.applicationContext) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0 && uid != android.os.Process.myUid()) throw SecurityException("bridge: adb only")
        BridgeMain.start(context!!.applicationContext)
        val text = when (method) {
            "rpc" -> arg ?: "{\"cmd\":\"help\"}"
            else -> Json.write(mapOf("cmd" to method, "args" to (arg?.let { runCatching { Json.parse(it) }.getOrNull() } ?: emptyMap<String, Any?>())))
        }
        return Bundle().apply { putString("r", Bridge.handle(text, trusted = true)) }
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/**
 * `adb shell am broadcast -a com.thoxy.teluma.BRIDGE -p <pkg> --es cmd '<json>'`: the answer comes back as the
 * broadcast's result data (and in logcat, tag TelumaBridge). The receiver needs the DUMP permission of its sender,
 * which only the shell and the system hold.
 */
class BridgeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        BridgeMain.start(c.applicationContext)
        val text = i.getStringExtra("cmd") ?: "{\"cmd\":\"help\"}"
        val pending = goAsync()
        Thread {
            val r = try { Bridge.handle(text, trusted = true) } catch (t: Throwable) { "{\"ok\":false,\"error\":{\"code\":\"error\",\"message\":\"$t\"}}" }
            Log.i("TelumaBridge", "broadcast answer: " + r.take(3000))
            pending.resultCode = 0
            pending.resultData = r
            pending.finish()
        }.start()
    }
}

/** The bridge's start: what registers, the servers, the watchers. */
object BridgeMain {
    @Volatile private var started = false
    /** the owner's released package: what destroys data is refused there, whatever build this is */
    const val REAL_PACKAGE = "com.thoxy.teluma"

    @Synchronized fun start(ctx: Context) {
        if (started) return
        started = true
        Bridge.onMain = { f ->
            if (Looper.myLooper() == Looper.getMainLooper()) f()
            else {
                val l = java.util.concurrent.CountDownLatch(1)
                var r: Any? = null; var err: Throwable? = null
                App.main.post { try { r = f() } catch (t: Throwable) { err = t }; l.countDown() }
                if (!l.await(8, java.util.concurrent.TimeUnit.SECONDS)) throw java.util.concurrent.TimeoutException("main thread busy for 8 s")
                err?.let { throw it }
                r
            }
        }
        Providers.register()
        Commands.register()
        Manage.register()
        Options.register()
        Inspect.register()
        Audit.register()
        Forms.register()
        LinkBridge.register()
        NetRecorder.register()
        Diag.register(ctx)
        Gestures.register()
        Events.startLogcat(android.os.Process.myPid())
        BridgeServer.startLocal(ctx.packageName)
        Perf.start(ctx)
        Watch.start()
    }

    fun destructiveAllowed(ctx: Context = App.app) {
        if (ctx.packageName == REAL_PACKAGE) throw Bridge.Fail("refused", "destructive commands are refused on $REAL_PACKAGE", "use a suffixed debug build (-Pteluma.debugIdSuffix=.bridge)")
    }
}
