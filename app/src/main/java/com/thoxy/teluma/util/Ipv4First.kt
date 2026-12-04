package com.thoxy.teluma.util

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL

/**
 * IPv4 before IPv6 for Teluma's own requests (lists, guides, panel APIs), as IPTV players do: on a box whose IPv6
 * route is broken (an AAAA record, an address from the router, no way out), the system tries IPv6 first and every
 * request waits for the connect timeout before it falls back.
 *
 * HttpURLConnection takes no resolver, so for a name that has both kinds of address:
 *  - http: the request goes to the IPv4 address itself, with the name in the Host header;
 *  - https: the name has to stay (certificate, SNI), so only the time an address is given to answer is shortened:
 *    a silent IPv6 one is left after [HTTPS_CONNECT_MS] for the next address instead of the full timeout.
 * A name with one kind of address only, or an address written as such, is left alone.
 */
object Ipv4First {
    const val HTTPS_CONNECT_MS = 5_000

    /** Name resolution (tests give their own). */
    @Volatile var resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }

    /** Where a request for [url] connects: [url] itself or its IPv4 form, the Host header to send, the connect timeout. */
    class Target(val url: String, val host: String?, val connectTimeout: Int)

    fun target(url: String, connectTimeout: Int): Target {
        val same = Target(url, null, connectTimeout)
        val u = try { URL(url) } catch (_: Exception) { return same }
        val http = u.protocol.equals("http", true)
        if (!http && !u.protocol.equals("https", true)) return same
        val host = u.host
        if (host.isNullOrEmpty() || isLiteral(host)) return same
        // a name that does not resolve: the connection itself reports it, as before
        val all = try { resolver(host) } catch (_: Exception) { return same }
        val v4 = all.firstOrNull { it is Inet4Address } ?: return same
        if (all.none { it is Inet6Address }) return same
        if (!http) return Target(url, null, minOf(connectTimeout, HTTPS_CONNECT_MS))
        val ip = v4.hostAddress ?: return same
        val direct = URL("http", ip, u.port, u.file).toString()
        return Target(direct, if (u.port == -1 || u.port == 80) host else "$host:${u.port}", connectTimeout)
    }

    /** An address written in the URL ("10.0.0.2", "[::1]"): nothing to resolve. */
    fun isLiteral(host: String): Boolean =
        host.startsWith('[') || ':' in host || host.all { it.isDigit() || it == '.' } && host.count { it == '.' } == 3
}
