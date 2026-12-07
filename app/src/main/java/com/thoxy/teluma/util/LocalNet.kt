package com.thoxy.teluma.util

import android.os.Build
import com.thoxy.teluma.ui.MainActivity

/**
 * Android 17 keeps an app off the local network until the user allows it (ACCESS_LOCAL_NETWORK): a playlist, a
 * portal or a Jellyfin server at home then times out as if it were down. The permission is asked for when an
 * address of the local network is about to be used, not before.
 */
object LocalNet {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /**
     * Whether [address] (a URL or a bare host) names a machine of the local network, told from the name alone (no
     * DNS on the UI thread): a private or link-local address, a name without a dot or one ending in .local, .lan,
     * .home or .home.arpa. This device itself (localhost, 127.x) is not one.
     */
    fun isLocal(address: String): Boolean {
        var h = address.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()
        if (h.startsWith("[")) h = h.substring(1).substringBefore(']')            // [fe80::1]:8096
        else if (h.count { it == ':' } == 1) h = h.substringBefore(':')            // host:port
        if (h.isEmpty() || h == "localhost") return false
        if (':' in h) return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
        val p = h.split('.')
        if (p.size == 4 && p.all { it.toIntOrNull() in 0..255 }) {
            val a = p[0].toInt(); val b = p[1].toInt()
            return a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || a == 169 && b == 254
        }
        return '.' !in h || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".home.arpa")
    }

    /**
     * Runs [then] once the local network may be reached: at once before Android 17, when none of [addresses] is
     * local, or when the access was given already; else after the system's question, whatever the answer (refused,
     * the request fails with its usual message). No [addresses]: the local network itself is searched.
     */
    /**
     * Whether the local network may be reached now, without asking (what runs outside a screen: the linked devices'
     * discovery and server). Before Android 17 it always may.
     */
    fun granted(ctx: android.content.Context): Boolean =
        Build.VERSION.SDK_INT < 37 || ctx.checkSelfPermission(PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun ensure(act: MainActivity, addresses: Collection<String>?, then: () -> Unit) {
        if (Build.VERSION.SDK_INT < 37 || addresses != null && addresses.none(::isLocal)) { then(); return }
        act.withPermission(PERMISSION) { then() }
    }
}
