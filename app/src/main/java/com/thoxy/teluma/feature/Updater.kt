package com.thoxy.teluma.feature

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.list
import com.thoxy.teluma.data.obj
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.MenuItem
import com.thoxy.teluma.ui.confirm
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The releases feed, without Android: what [Updater] reads and checks. A release (tag v<versionName>) holds one
 * APK per ABI, Teluma-<versionName>-<abi>.apk with abi = arm64, armv7, x86_64 or x86, and SHA256SUMS.txt
 * (see scripts/version.py).
 */
object UpdateFeed {
    const val RELEASES = "https://git.thoxy.xyz/api/v1/repos/thoxy/teluma/releases?limit=20"
    const val SUMS = "SHA256SUMS.txt"
    /** short ABI name in the file name -> Android's ABI name */
    val ABIS = mapOf("arm64" to "arm64-v8a", "armv7" to "armeabi-v7a", "x86_64" to "x86_64", "x86" to "x86")
    private val ASSET = Regex("Teluma-(\\d+(?:\\.\\d+)*)-(arm64|armv7|x86_64|x86)\\.apk")

    class Release(val name: String, val abi: String, val asset: String, val apkUrl: String, val sumsUrl: String) {
        fun encode() = listOf(name, abi, asset, apkUrl, sumsUrl).joinToString("\n")

        companion object {
            fun decode(s: String): Release? {
                val l = s.split('\n')
                if (l.size != 5 || asset(l[2]) == null) return null
                return Release(l[0], l[1], l[2], l[3], l[4])
            }
        }
    }

    /** "Teluma-1.2-arm64.apk" -> (1.2, arm64-v8a) */
    fun asset(name: String): Pair<String, String>? =
        ASSET.matchEntire(name)?.let { it.groupValues[1] to ABIS.getValue(it.groupValues[2]) }

    /** < 0, 0 or > 0 as version [a] is older than, the same as or newer than [b] ("1.10" > "1.9", "1.2" == "1.2.0") */
    fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    /**
     * The newest published release (highest version) that has an APK for one of [abis] (the device's,
     * preferred first) and its SHA256SUMS.txt; only https links. Drafts and pre-releases are skipped.
     */
    fun pick(json: String, abis: List<String>): Release? {
        var best: Release? = null
        for (r in Json.parse(json).list().orEmpty()) {
            val rel = r.obj() ?: continue
            if (rel["draft"] == true || rel["prerelease"] == true) continue
            val assets = rel["assets"].list().orEmpty().mapNotNull { it.obj() }
            fun url(a: Map<String, Any?>) = (a["browser_download_url"] as? String)?.takeIf { it.startsWith("https://") }
            val sums = assets.firstOrNull { it["name"] == SUMS }?.let(::url) ?: continue
            var pick: Release? = null
            var rank = Int.MAX_VALUE
            for (a in assets) {
                val (name, abi) = asset(a["name"] as? String ?: continue) ?: continue
                val i = abis.indexOf(abi)
                if (i < 0 || i >= rank) continue
                pick = Release(name, abi, a["name"] as String, url(a) ?: continue, sums)
                rank = i
            }
            if (pick != null && (best == null || compare(pick.name, best.name) > 0)) best = pick
        }
        return best
    }

    /** The lowercase sha256 that SHA256SUMS.txt gives for [asset] ("<hex>  <name>" lines). */
    fun sumFor(sums: String, asset: String): String? = sums.lineSequence().map { it.trim().split(Regex("\\s+"), 2) }
        .firstOrNull { it.size == 2 && it[1].removePrefix("*") == asset && it[0].matches(Regex("[0-9a-fA-F]{64}")) }
        ?.get(0)?.lowercase()

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { val b = ByteArray(1 shl 16); while (true) { val n = it.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Teluma-only addition (the reference app updates from its own server): updates itself from the releases of
 * git.thoxy.xyz/thoxy/teluma. Checked every few hours while the app is in front; a new version shows once
 * as a notice and stays in Settings > About, where it is downloaded, checked (SHA256SUMS.txt, package, version,
 * signing key) and handed to Android's package installer.
 */
object Updater {
    private const val CHECK_EVERY = 6 * 3600_000L
    private const val RETRY = 10 * 60_000L
    private val installing = AtomicBoolean(false)
    @Volatile private var checking = false
    /** what About shows under the update row while something happens (null: the plain state) */
    @Volatile private var status: Int? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("teluma_update", Context.MODE_PRIVATE)

    fun installedName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()

    @Suppress("DEPRECATION")
    fun installedCode(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    private fun get(url: String, read: Int): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = read
        setRequestProperty("Accept", "application/json")
        if (responseCode != 200) { disconnect(); error("HTTP $responseCode") }
    }

    /** A release newer than what runs, if any (off the UI thread). */
    fun check(ctx: Context): UpdateFeed.Release? {
        val c = get(UpdateFeed.RELEASES, 15_000)
        val json = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
        return UpdateFeed.pick(json, Build.SUPPORTED_ABIS.toList())?.takeIf { UpdateFeed.compare(it.name, installedName(ctx)) > 0 }
    }

    /** The newer release found by the last check, while it is still newer than what runs. */
    fun found(ctx: Context): UpdateFeed.Release? =
        UpdateFeed.Release.decode(prefs(ctx).getString("found", "").orEmpty())?.takeIf { UpdateFeed.compare(it.name, installedName(ctx)) > 0 }

    private fun remember(ctx: Context, r: UpdateFeed.Release?) = prefs(ctx).edit().putString("found", r?.encode().orEmpty()).apply()

    /** At most every few hours; a failed check (no network yet) is tried again 10 minutes later. */
    private fun maybeCheck(ctx: Context, found: (UpdateFeed.Release) -> Unit) {
        val p = prefs(ctx)
        if (checking || System.currentTimeMillis() < p.getLong("next_check", 0)) return
        checking = true
        thread(name = "update-check", priority = Thread.MIN_PRIORITY) {
            val r = runCatching { check(ctx) }
            if (r.isSuccess) remember(ctx, r.getOrNull())
            p.edit().putLong("next_check", System.currentTimeMillis() + if (r.isSuccess) CHECK_EVERY else RETRY).apply()
            checking = false
            r.getOrNull()?.let { App.main.post { found(it) } }
        }
    }

    // ------------------------------------------------------------------ download and install

    /** The signing certificates of an installed package or of an APK file. */
    @Suppress("DEPRECATION")
    private fun signers(ctx: Context, file: File?): Set<String> {
        val pm = ctx.packageManager
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            // Android 9 reads no signingInfo from a file, only the older field
            val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            val info = if (file != null) pm.getPackageArchiveInfo(file.path, flags) else pm.getPackageInfo(ctx.packageName, flags)
            info?.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } ?: info?.signatures
        } else {
            val flags = PackageManager.GET_SIGNATURES
            (if (file != null) pm.getPackageArchiveInfo(file.path, flags) else pm.getPackageInfo(ctx.packageName, flags))?.signatures
        }
        return sigs.orEmpty().map { it.toCharsString() }.toSet()
    }

    private class Failed(val msg: Int) : Exception()

    /** Downloads [r] and checks it; throws [Failed] with the text to show. */
    private fun download(ctx: Context, r: UpdateFeed.Release): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // an older download, or a broken one
        val f = File(dir, r.asset)
        try {
            val sums = get(r.sumsUrl, 15_000).let { c -> try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() } }
            val want = UpdateFeed.sumFor(sums, r.asset) ?: error("no checksum")
            val c = get(r.apkUrl, 60_000)
            try { c.inputStream.use { input -> f.outputStream().use { input.copyTo(it) } } } finally { c.disconnect() }
            if (UpdateFeed.sha256(f) != want) error("checksum")
        } catch (e: Exception) {
            f.delete(); throw Failed(R.string.upd_download_failed)
        }
        // this app, newer than what runs, signed by the same key (Android would refuse it anyway: fail before)
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageArchiveInfo(f.path, 0)
        @Suppress("DEPRECATION")
        val code = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong() } ?: 0
        val mine = signers(ctx, null)
        if (info?.packageName != ctx.packageName || code <= installedCode(ctx) || mine.isEmpty() || signers(ctx, f).none { it in mine }) {
            f.delete(); throw Failed(R.string.upd_install_failed)
        }
        return f
    }

    /** Hands [f] to Android's package installer, which asks the user; [failed] runs on the UI thread if it fails. */
    private fun sessionInstall(ctx: Context, f: File, failed: () -> Unit) {
        val app = ctx.applicationContext
        val pi = app.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val action = "${app.packageName}.UPDATE_STATUS"
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            @Suppress("DEPRECATION")
                            val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirm == null || runCatching { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
                                runCatching { c.unregisterReceiver(this) }; failed()
                            }
                            return
                        }
                        PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
                        else -> failed()
                    }
                    runCatching { c.unregisterReceiver(this) }
                    f.delete()
                }
            }
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, IntentFilter(action))
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(app, id, Intent(action).setPackage(app.packageName), flags).intentSender)
        }
        // the session holds its own copy: the download is of no use any more (an update kills this process before
        // the result comes; Cache.housekeeping removes what is left anyway)
        f.delete()
    }

    /** [sure]: the user knows that the recordings going on stop (Android closes the app to replace it) */
    private fun install(act: MainActivity, r: UpdateFeed.Release, sure: Boolean = false) {
        if (!sure && Recorder.activeCount > 0) {
            act.confirm(act.getString(R.string.p_stop_rec_q), act.getString(R.string.recording_running), act.getString(R.string.upd_update)) { install(act, r, true) }
            return
        }
        // this app needs "install unknown apps" (Android 8+, minSdk 26); ask first, before downloading 25 MB for nothing
        if (!act.packageManager.canRequestPackageInstalls()) {
            act.toast(act.getString(R.string.upd_allow_unknown))
            val asked = runCatching {
                act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            }.isSuccess
            if (asked) return // some TVs have no such screen: then the installer itself asks
        }
        if (!installing.compareAndSet(false, true)) return
        show(act, R.string.upd_downloading)
        thread(name = "update") {
            val msg = try {
                val f = download(act, r)
                sessionInstall(act, f) { show(act, R.string.upd_install_failed) }
                null
            } catch (e: Failed) {
                e.msg
            } catch (e: Exception) {
                R.string.upd_install_failed
            } finally {
                installing.set(false)
            }
            App.main.post { show(act, msg) }
        }
    }

    private fun show(act: MainActivity, msg: Int?) { status = msg; act.refreshPanels() }

    // ------------------------------------------------------------------ UI hooks

    /** From MainActivity.onResume: the periodic check (Settings > About > Auto update app), and a notice once per new version. */
    fun onResume(act: MainActivity) = if (!App.prefs.b("auto_update", true)) Unit else maybeCheck(act) { r ->
        val p = prefs(act)
        if (UpdateFeed.compare(p.getString("noticed_name", "0").orEmpty(), r.name) >= 0) return@maybeCheck
        p.edit().putString("noticed_name", r.name).apply()
        if (act.isResumedNow) act.toast(act.getString(R.string.upd_new_version, r.name))
        act.refreshPanels()
    }

    /** The update row of Settings > About: "Update the app" when a newer release is known, else "Check for updates". */
    fun aboutRows(act: MainActivity): List<MenuItem> {
        val r = found(act)
        val st = status?.let { act.getString(it) }
        if (r != null) return listOf(MenuItem(act.getString(R.string.upd_update), st ?: act.getString(R.string.upd_new_version, r.name), keepOpen = true) {
            install(act, r)
        })
        return listOf(MenuItem(act.getString(R.string.upd_check), st, keepOpen = true) {
            if (checking) return@MenuItem
            checking = true
            show(act, R.string.loading)
            thread(name = "update-check") {
                val res = runCatching { check(act) }
                if (res.isSuccess) {
                    remember(act, res.getOrNull())
                    prefs(act).edit().putLong("next_check", System.currentTimeMillis() + CHECK_EVERY).apply()
                    res.getOrNull()?.let { prefs(act).edit().putString("noticed_name", it.name).apply() }
                }
                checking = false
                App.main.post {
                    show(act, when {
                        res.isFailure -> R.string.err_server_data
                        res.getOrNull() == null -> R.string.upd_none
                        else -> null
                    })
                }
            }
        })
    }
}
