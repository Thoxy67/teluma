package com.thoxy.teluma.feature

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.MenuItem
import com.thoxy.teluma.ui.SidePanel
import com.thoxy.teluma.ui.ask
import com.thoxy.teluma.ui.confirm
import com.thoxy.teluma.ui.progress
import com.thoxy.teluma.util.Adb
import com.thoxy.teluma.util.AdbMdns
import com.thoxy.teluma.util.AdbPairing
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Phones and tablets (Android 11+) have no network debugging port: what [PrivateDns] runs over ADB goes through
 * Wireless debugging instead. Once, the user pairs this app with "Pair device with pairing code" ([AdbPairing]): a
 * short guide says where, finds the pairing port over mDNS ([AdbMdns]) and takes the 6-digit code, in the app or
 * in a notification (the pairing window must stay open meanwhile: split screen or the notification). Then every
 * change connects to the TLS port with the paired key ([Adb.runTls]). TV devices keep the network debugging port.
 */
object AdbWireless {
    private val ctx get() = App.app
    private fun s(id: Int) = ctx.getString(id)

    /** the TLS port that last answered (it changes each time Wireless debugging is turned on) */
    private var tlsPort: Int
        get() = App.prefs.i("adb_tls_port", 0)
        set(v) = App.prefs.setI("adb_tls_port", v)

    /** Wireless debugging is how this device is reached: touch interface, Android 11+ */
    fun supported(act: MainActivity) = Build.VERSION.SDK_INT >= 30 && !act.isTv

    /** Wireless debugging works on Wi-Fi only */
    private fun onWifi(): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        // a Wi-Fi already there is told at once
        val seen = java.util.concurrent.CountDownLatch(1)
        val cb = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(network: android.net.Network) = seen.countDown() }
        cm.registerNetworkCallback(android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), cb)
        try { seen.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) } finally { cm.unregisterNetworkCallback(cb) }
    }.getOrDefault(true)

    /** Wireless debugging is off (no TLS port answers) */
    class Off : IOException("wireless debugging off")

    /**
     * Runs [service] over the TLS port: the last one, else the ones announced now. Throws [Off] when none answers,
     * an IOException([Adb.NOT_PAIRED]) when the device does not know the key. Not on the UI thread.
     */
    fun runPaired(keys: Adb.Keys, service: String): String {
        val hosts = AdbMdns.ownHosts()
        fun at(port: Int): String? = try { Adb.runTls(keys, hosts, port, service).also { tlsPort = port } } catch (e: IOException) {
            if (e.message == Adb.NOT_PAIRED) throw e
            null
        }
        tlsPort.takeIf { it > 0 }?.let { at(it) }?.let { return it }
        val ports = if (AdbMdns.allowed(ctx)) AdbMdns.find(ctx, AdbMdns.CONNECT, 3000) else scan()
        for (port in ports.filter { it != tlsPort }) at(port)?.let { return it }
        throw Off()
    }

    /**
     * Without mDNS (Android 17+, local network access refused): the TLS port among this device's open loopback ports
     * of the range Linux hands out (adbd takes a free one).
     */
    private fun scan(): List<Int> {
        val open = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
        for (chunk in (32768..60999).chunked(512)) pool.execute {
            for (port in chunk) {
                val s = java.net.Socket()
                try { s.connect(java.net.InetSocketAddress("127.0.0.1", port), 200); open.add(port) } catch (_: IOException) {} finally { runCatching { s.close() } }
            }
        }
        pool.shutdown()
        pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        return open.sorted().filter { Adb.isTlsPort(it) }
    }

    /**
     * Network debugging did not answer on a phone or tablet: runs [service] over Wireless debugging when the key is
     * paired and it is on, else opens the pairing guide. [done] runs on the UI thread once [service] went through.
     * Called off the UI thread.
     */
    fun start(act: MainActivity, keys: Adb.Keys, service: String, done: () -> Unit) {
        if (!onWifi()) {
            App.main.post {
                if (!act.isFinishing && !act.isDestroyed) act.confirm(s(R.string.did_not_work), s(R.string.wd_no_wifi) + "\n\n" + grantNote(), s(R.string.open_developer_options)) { developerOptions(act) }
            }
            return
        }
        var wait: android.app.Dialog? = null
        App.main.post { if (!act.isFinishing && !act.isDestroyed) wait = act.progress(s(R.string.wd_title) + "…") }
        val ran = try { runPaired(keys, service); true } catch (e: Exception) { false }
        App.main.post {
            runCatching { wait?.dismiss() }
            if (act.isFinishing || act.isDestroyed) return@post
            if (ran) done() else guide(act, keys, service, done)
        }
    }

    /** "Or, once, from a computer: adb shell pm grant …" */
    fun grantNote(): String = ctx.getString(R.string.dns_grant, ctx.packageName)

    /** Developer options (next to this app in split screen), Wireless debugging highlighted; About phone while they are hidden. */
    fun developerOptions(act: MainActivity) {
        val dev = runCatching { Settings.Global.getInt(act.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 }.getOrDefault(true)
        val i = Intent(if (dev) Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS else Settings.ACTION_DEVICE_INFO_SETTINGS)
        if (dev) i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        if (act.isInMultiWindowMode) i.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { act.startActivity(i) } catch (_: Throwable) {
            try { act.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ the pairing guide

    private class Flow(val act: MainActivity, val keys: Adb.Keys, val service: String, val done: () -> Unit) {
        /** the pairing port found over mDNS, 0 = none yet */
        @Volatile var port = 0
        @Volatile var busy = false
        var panel: SidePanel? = null
        var mdns: AdbMdns? = null
    }

    @Volatile private var flow: Flow? = null

    private const val NOTE = 0x7e1d
    const val CODE = "code"

    private fun guide(act: MainActivity, keys: Adb.Keys, service: String, done: () -> Unit) {
        flow?.let { stop(it) }
        val f = Flow(act, keys, service, done)
        flow = f
        val build = { items(f) }
        val panel = SidePanel(act, s(R.string.wd_title), build(), builder = build)
        panel.onClose = { if (!f.busy) stop(f) }
        f.panel = panel
        panel.show()
        // Android 17+: mDNS needs the local network access (else the system shows a device picker); then the code can
        // be typed in a notification while the pairing window stays open
        fun notifications() { if (Build.VERSION.SDK_INT >= 33) act.withPermission(android.Manifest.permission.POST_NOTIFICATIONS) {} }
        if (Build.VERSION.SDK_INT >= 37) act.withPermission("android.permission.ACCESS_LOCAL_NETWORK") { listen(f); notifications() }
        else { listen(f); notifications() }
    }

    private fun items(f: Flow): List<MenuItem> = listOf(
        MenuItem(s(R.string.wd_step1), s(R.string.wd_step1_sub), keepOpen = true) { developerOptions(f.act) },
        MenuItem(s(R.string.wd_step2), s(R.string.wd_step2_sub), info = true),
        MenuItem(s(R.string.wd_step3), if (f.port > 0) ctx.getString(R.string.wd_port_found, f.port) else s(R.string.wd_searching), keepOpen = true) { askCode(f) },
        MenuItem(grantNote(), enabled = false),
    )

    /** watches for the pairing port (announced while the pairing window is open) */
    private fun listen(f: Flow) {
        if (flow !== f) return
        f.mdns?.stop()
        f.mdns = AdbMdns(ctx, AdbMdns.PAIRING) { port ->
            App.main.post {
                if (flow !== f || f.port == port) return@post
                f.port = port
                f.panel?.rebuild()
                if (!f.busy) notify(s(R.string.wd_notify), input = true)
            }
        }.also { it.start() }
    }

    private fun stop(f: Flow) {
        f.mdns?.stop(); f.mdns = null
        if (flow === f) flow = null
        cancelNote()
    }

    private fun askCode(f: Flow) {
        val fields = listOf(s(R.string.wd_code) to "") + if (f.port > 0) emptyList() else listOf(s(R.string.wd_port) to "")
        f.act.ask(s(R.string.wd_step3), fields) { v -> pair(f, v[0], v.getOrNull(1)?.toIntOrNull() ?: f.port, inApp = true) }
    }

    /** a reply typed in the notification */
    fun fromNotification(code: String) {
        val f = flow ?: run { cancelNote(); return }
        App.main.post { pair(f, code, f.port, inApp = false) }
    }

    /** Pairs with [code] on [port], then runs the service; on the UI thread. */
    private fun pair(f: Flow, code: String, port: Int, inApp: Boolean) {
        val c = code.filter { !it.isWhitespace() }
        if (!Regex("\\d{6}").matches(c)) { fail(f, s(R.string.wd_bad_code), inApp, retry = true); return }
        if (port !in 1..65535) { fail(f, s(R.string.wd_no_pairing), inApp, retry = false); return }
        if (f.busy) return
        f.busy = true
        notify(s(R.string.wd_pairing), input = false, ongoing = true)
        val wait = if (inApp && !f.act.isFinishing) f.act.progress(s(R.string.wd_pairing)) else null
        thread(name = "adb-pair") {
            val error: Pair<String, Boolean>? = try {
                AdbPairing.pair(f.keys, AdbMdns.ownHosts(), port, c)
                runPaired(f.keys, f.service)
                null
            } catch (e: AdbPairing.WrongCode) { s(R.string.wd_wrong_code) to true
            } catch (e: AdbPairing.NoPairing) { f.port = 0; s(R.string.wd_no_pairing) to false
            } catch (e: Off) { s(R.string.wd_off) to false
            } catch (e: Exception) { ctx.getString(R.string.wd_failed, e.message ?: e.javaClass.simpleName) to false }
            App.main.post {
                runCatching { wait?.dismiss() }
                f.busy = false
                if (error == null) {
                    stop(f)
                    f.panel?.close()
                    f.done()
                    notify(ctx.getString(R.string.dns_set, PrivateDns.label()), input = false, ongoing = false)
                } else {
                    // the port changes when the pairing window is opened again: look for the new one
                    if (!error.second) { f.panel?.rebuild(); listen(f) }
                    fail(f, error.first, inApp, retry = error.second)
                }
            }
        }
    }

    private fun fail(f: Flow, msg: String, inApp: Boolean, retry: Boolean) {
        if (inApp && !f.act.isFinishing) {
            cancelNote()
            f.act.confirm(s(R.string.did_not_work), msg, s(if (retry) R.string.wd_step3 else R.string.open_developer_options)) {
                if (retry) askCode(f) else developerOptions(f.act)
            }
        } else notify(msg, input = retry || f.port > 0)
    }

    // ------------------------------------------------------------------ the notification

    private fun notify(text: String, input: Boolean, ongoing: Boolean = false) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("events", s(R.string.app_name), NotificationManager.IMPORTANCE_HIGH))
        val b = Notification.Builder(ctx, "events").setSmallIcon(R.drawable.ic_tv).setContentTitle(s(R.string.wd_title))
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setOngoing(ongoing).setAutoCancel(!input && !ongoing)
        if (input) {
            val reply = PendingIntent.getBroadcast(ctx, 1, Intent(ctx, AdbPairReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
            b.addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_tv), s(R.string.wd_code), reply)
                .addRemoteInput(RemoteInput.Builder(CODE).setLabel(s(R.string.wd_code)).build()).build())
        }
        try { nm.notify(NOTE, b.build()) } catch (_: Exception) {}
    }

    private fun cancelNote() { runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTE) } }
}

/** the pairing code typed in [AdbWireless]'s notification */
class AdbPairReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val code = RemoteInput.getResultsFromIntent(i)?.getCharSequence(AdbWireless.CODE)?.toString() ?: return
        AdbWireless.fromNotification(code)
    }
}
