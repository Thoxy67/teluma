package com.thoxy.teluma.feature

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.confirm
import com.thoxy.teluma.util.Adb
import kotlin.concurrent.thread

/**
 * Settings > About > Private DNS (an addition of this app, Android 9+): the device's DNS-over-TLS setting.
 * Anyone may read it; changing it needs WRITE_SECURE_SETTINGS, which only the system or ADB can give. So the
 * change is written directly when the app holds that permission, else run as `settings put global ...` over the
 * device's own network debugging ([Adb]), the app granting itself the permission in the same command. Phones and
 * tablets have none: there it goes through Wireless debugging, paired once with its code ([AdbWireless]).
 *
 * Ported from TV Launcher (same author: Platform.kt, SettingsSystem.kt), MIT License, Copyright (c) 2026 Thoxy.
 */
object PrivateDns {
    const val OFF = "off"
    const val AUTO = "opportunistic"
    const val HOST = "hostname"

    class Dns(val mode: String, val host: String)

    /** well-known DNS-over-TLS providers: host, name, what it blocks (the TV Launcher's list) */
    val PRESETS = listOf(
        Triple("dns.adguard-dns.com", "AdGuard", R.string.dns_ads),
        Triple("family.adguard-dns.com", "AdGuard Family", R.string.dns_family),
        Triple("adblock.dns.mullvad.net", "Mullvad Adblock", R.string.dns_ads_nolog),
        Triple("dns.quad9.net", "Quad9", R.string.dns_malware),
        Triple("security.cloudflare-dns.com", "Cloudflare Security", R.string.dns_malware),
        Triple("one.one.one.one", "Cloudflare", R.string.dns_fast),
        Triple("dns.google", "Google", R.string.dns_nothing),
    )

    /** a DNS name: letters, digits and hyphens in dot-separated labels, at least two labels; no scheme, port or path */
    private val NAME = Regex("""^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$""")

    /** the typed host name, trimmed, or null when it is not one */
    fun cleanHost(typed: String): String? = typed.trim().trimEnd('.').takeIf { it.length <= 253 && NAME.matches(it) }

    private const val SECURE = "android.permission.WRITE_SECURE_SETTINGS"

    fun read(): Dns {
        val r = App.app.contentResolver
        return Dns(Settings.Global.getString(r, "private_dns_mode").orEmpty().ifEmpty { AUTO }, Settings.Global.getString(r, "private_dns_specifier").orEmpty())
    }

    /** what the row shows: Off, Automatic or the host name */
    fun label(d: Dns = read()): String = when (d.mode) {
        HOST -> d.host
        OFF -> App.app.getString(R.string.dns_off)
        else -> App.app.getString(R.string.dns_auto)
    }

    /** last host name typed in "Another provider" (prefilled the next time) */
    var lastCustom: String
        get() = App.prefs.sv("dns_custom").orEmpty()
        set(v) = App.prefs.setSv("dns_custom", v)

    private fun secure() = App.app.checkCallingOrSelfPermission(SECURE) == PackageManager.PERMISSION_GRANTED
    private fun direct(write: () -> Unit) = secure() && runCatching { write() }.isSuccess

    /** Network debugging was switched off: back on when the app may. Called off the UI thread by [Adb]. */
    fun wakeDebugging(): Boolean = direct { Settings.Global.putInt(App.app.contentResolver, Settings.Global.ADB_ENABLED, 1) }

    private val keys = object : Adb.Keys {
        override var adbKey: String get() = com.thoxy.teluma.data.Secrets.text("ap_adb_key"); set(v) = com.thoxy.teluma.data.Secrets.setText("ap_adb_key", v)
        override var adbPort: Int get() = App.prefs.i("adb_port", 5555); set(v) = App.prefs.setI("adb_port", v)
        override var adbTrusted: Boolean get() = App.prefs.b("adb_trusted", false); set(v) = App.prefs.setB("adb_trusted", v)
    }

    /** Sets [mode] (and [host] for HOST); [done] runs on the UI thread with the setting as it now is. */
    fun set(act: MainActivity, mode: String, host: String?, done: (Dns) -> Unit) {
        val r = App.app.contentResolver
        if (direct {
                if (mode == HOST) Settings.Global.putString(r, "private_dns_specifier", host)
                Settings.Global.putString(r, "private_dns_mode", mode)
            }) { done(read()); return }
        // the host name was checked by cleanHost: letters, digits, dots and hyphens only, nothing the shell reads
        // the same session gives the app the permission, so that the next change needs no debugging (the key may
        // have been allowed only once)
        val cmd = (if (mode == HOST) "settings put global private_dns_specifier $host; " else "") + "settings put global private_dns_mode $mode" +
            (if (secure()) "" else "; pm grant ${App.app.packageName} $SECURE")
        adb(act, "shell:$cmd") { done(read()) }
    }

    private fun reason(e: Exception) = App.app.getString(when (e.message) {
        Adb.NOT_ACCEPTED -> R.string.adb_not_accepted
        Adb.REFUSED -> R.string.adb_refused
        else -> R.string.adb_no_answer
    })

    private fun developerOptions(act: MainActivity) {
        try { act.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) } catch (_: Throwable) {
            try { act.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
        }
    }

    /**
     * Runs [service] over the device's own ADB. While the device shows "Allow debugging?", a card says so (Cancel stops);
     * when debugging is off, or the prompt is refused, a card says how to get it back. [done] runs when it went through.
     */
    private fun adb(act: MainActivity, service: String, done: () -> Unit) {
        var waiting: android.app.Dialog? = null
        val s = { id: Int -> act.getString(id) }
        // the answer can come long after: a card on an activity that was closed, or made again, crashes
        fun gone() = act.isFinishing || act.isDestroyed
        thread(name = "adb") {
            val ok = try {
                Adb.run(keys, service) {
                    App.main.post {
                        if (!gone()) waiting = act.confirm(s(R.string.allow_debugging), act.getString(R.string.allow_debugging_msg, s(R.string.app_name)),
                            act.getString(android.R.string.ok), onCancel = { Adb.cancel() }) {}
                    }
                }
                true
            } catch (e: Adb.NotEnabled) {
                // phones and tablets: Wireless debugging instead (TV devices keep the card about network debugging)
                if (AdbWireless.supported(act)) {
                    App.main.post { runCatching { waiting?.dismiss() } }
                    AdbWireless.start(act, keys, service, done)
                    return@thread
                }
                App.main.post {
                    runCatching { waiting?.dismiss() }
                    if (!gone()) act.confirm(s(R.string.adb_off_title), act.getString(R.string.adb_off_msg, keys.adbPort), s(R.string.open_developer_options)) { developerOptions(act) }
                }
                false
            } catch (e: Exception) {
                App.main.post {
                    runCatching { waiting?.dismiss() }
                    if (e.message != Adb.CANCELLED && !gone())
                        act.confirm(s(R.string.did_not_work), act.getString(R.string.adb_failed_msg, reason(e)), s(R.string.open_developer_options)) { developerOptions(act) }
                }
                false
            }
            App.main.post { runCatching { waiting?.dismiss() }; if (!gone()) { if (ok) done(); act.focusPanels() } }
        }
    }
}
