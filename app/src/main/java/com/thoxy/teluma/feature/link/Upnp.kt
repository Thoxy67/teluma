package com.thoxy.teluma.feature.link

import com.thoxy.teluma.feature.PhoneLan
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL

/**
 * Asks the home's router (UPnP) for a UDP port that leads to this device while a direct link is on ([Direct]): a mobile
 * network gives its phones another port for each address they speak to, and only a device with an open port can hear
 * them. The lease ends by itself. A router without UPnP, or that says no, is no error: the link is tried without it.
 */
internal object Upnp {
    /** a port of the router that leads here; [close] gives it back */
    class Port(val at: InetSocketAddress, private val control: String, private val service: String) {
        fun close() { runCatching { call(control, service, "DeletePortMapping", "<NewRemoteHost></NewRemoteHost><NewExternalPort>${at.port}</NewExternalPort><NewProtocol>UDP</NewProtocol>") } }
    }

    private const val LEASE_S = 3600
    private const val WAIT_MS = 1_200

    fun open(local: Int): Port? = runCatching {
        val here = PhoneLan.address() ?: return null
        val (control, service) = router(here) ?: return null
        val ip = tag(call(control, service, "GetExternalIPAddress", ""), "NewExternalIPAddress")?.let { numeric(it) } ?: return null
        // behind another router (a carrier's): a port of this one leads nowhere
        if (!public(ip)) return null
        call(control, service, "AddPortMapping", "<NewRemoteHost></NewRemoteHost><NewExternalPort>$local</NewExternalPort><NewProtocol>UDP</NewProtocol>" +
            "<NewInternalPort>$local</NewInternalPort><NewInternalClient>${here.hostAddress}</NewInternalClient><NewEnabled>1</NewEnabled>" +
            "<NewPortMappingDescription>Teluma</NewPortMappingDescription><NewLeaseDuration>$LEASE_S</NewLeaseDuration>")
        Port(InetSocketAddress(ip, local), control, service)
    }.getOrNull()

    private fun numeric(s: String): Inet4Address? =
        s.trim().takeIf { Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(it) }?.let { InetAddress.getByName(it) as? Inet4Address }

    /** an address of the Internet (not a home's, not a carrier's 100.64/10) */
    fun public(a: InetAddress): Boolean {
        val b = a.address
        if (PhoneLan.isLan(a) || a.isAnyLocalAddress || a.isMulticastAddress) return false
        return b.size != 4 || !(b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 64)
    }

    /** the router's control address and the service that opens ports */
    private fun router(here: Inet4Address): Pair<String, String>? {
        val places = LinkedHashSet<String>()
        DatagramSocket(0, here).use { s ->
            s.soTimeout = 300
            for (what in listOf("urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:InternetGatewayDevice:2")) {
                val q = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $what\r\n\r\n".toByteArray()
                s.send(DatagramPacket(q, q.size, InetAddress.getByName("239.255.255.250"), 1900))
            }
            val end = System.nanoTime() + WAIT_MS * 1_000_000L
            val p = DatagramPacket(ByteArray(2048), 2048)
            while (System.nanoTime() < end && places.isEmpty()) {
                p.length = 2048
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                val at = String(p.data, 0, p.length, Charsets.ISO_8859_1).lineSequence().firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim() ?: continue
                // the router speaks for itself: an answer that sends elsewhere is not followed
                if (runCatching { URL(at).host == p.address.hostAddress && PhoneLan.isLan(p.address) }.getOrDefault(false)) places += at
            }
        }
        for (at in places) runCatching {
            val xml = read(URL(at).openConnection() as HttpURLConnection)
            for (m in Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
                val type = tag(m.groupValues[1], "serviceType") ?: continue
                if (!Regex("urn:schemas-upnp-org:service:WAN(IP|PPP)Connection:\\d").matches(type)) continue
                val control = URL(URL(at), tag(m.groupValues[1], "controlURL") ?: continue)
                if (control.host == URL(at).host) return control.toString() to type
            }
        }
        return null
    }

    private fun tag(xml: String, name: String) = Regex("<$name>\\s*(.*?)\\s*</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)

    private fun call(control: String, service: String, action: String, args: String): String {
        val body = ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$service\">$args</u:$action></s:Body></s:Envelope>").toByteArray()
        val c = URL(control).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\""); c.setRequestProperty("SOAPAction", "\"$service#$action\"")
        c.connectTimeout = WAIT_MS; c.readTimeout = WAIT_MS
        c.setFixedLengthStreamingMode(body.size)
        c.outputStream.use { it.write(body) }
        return read(c)
    }

    private fun read(c: HttpURLConnection): String {
        c.connectTimeout = WAIT_MS; c.readTimeout = WAIT_MS; c.instanceFollowRedirects = false
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            c.inputStream.use { i ->
                val o = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
                while (o.size() < 256 * 1024) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n) }
                return o.toString("UTF-8")
            }
        } finally { c.disconnect() }
    }
}
