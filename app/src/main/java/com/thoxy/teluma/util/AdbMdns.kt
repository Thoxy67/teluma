package com.thoxy.teluma.util

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Wireless debugging's ports, which change each time it is turned on: adbd announces them over mDNS
 * ([PAIRING] while "Pair device with pairing code" is open, [CONNECT] while Wireless debugging is on). Only this
 * device's own services count (other phones of the network announce theirs too).
 */
class AdbMdns(private val ctx: Context, private val type: String, private val found: (port: Int) -> Unit) {
    companion object {
        const val PAIRING = "_adb-tls-pairing._tcp"
        const val CONNECT = "_adb-tls-connect._tcp"

        /** Android 17+ shows a device picker for apps without the local network permission: then no mDNS at all */
        fun allowed(ctx: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
            ctx.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == android.content.pm.PackageManager.PERMISSION_GRANTED

        /** this device's addresses (loopback first): where its own adbd listens */
        fun ownHosts(): List<String> = listOf("127.0.0.1") + runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())

        private fun own(a: InetAddress?): Boolean = a != null && (a.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(a) != null }.getOrDefault(false))

        /** the ports of this device's [type] services announced within [ms] (blocks: not on the UI thread) */
        fun find(ctx: Context, type: String, ms: Long): List<Int> {
            if (!allowed(ctx)) return emptyList()
            val ports = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val first = CountDownLatch(1)
            val m = AdbMdns(ctx, type) { ports.addIfAbsent(it); first.countDown() }
            m.start()
            try {
                // the first answer, then a little more for a second one
                if (first.await(ms, TimeUnit.MILLISECONDS)) Thread.sleep(300)
            } finally { m.stop() }
            return ports.toList()
        }
    }

    private val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
    @Volatile private var running = false
    // older systems resolve one service at a time: the others wait their turn
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private val discovery = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) { running = false }
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onServiceLost(service: NsdServiceInfo?) {}
        override fun onServiceFound(service: NsdServiceInfo?) {
            if (service == null) return
            synchronized(queue) { queue.addLast(service) }
            next()
        }
    }

    private fun next() {
        val s = synchronized(queue) {
            if (resolving || !running) return
            queue.removeFirstOrNull()?.also { resolving = true } ?: return
        }
        val done = { synchronized(queue) { resolving = false }; next() }
        if (Build.VERSION.SDK_INT >= 34 && nsd != null) { ask(nsd, s, done); return }
        try {
            @Suppress("DEPRECATION") // up to Android 13
            nsd?.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) { done() }
                override fun onServiceResolved(info: NsdServiceInfo?) {
                    if (info != null && running && hosts(info).any { own(it) } && info.port in 1..65535) found(info.port)
                    done()
                }
            }) ?: done()
        } catch (_: Throwable) { done() }
    }

    /** Android 14+: the first full answer is taken, then the service is no longer followed; 5 s at most. */
    private fun ask(nsd: NsdManager, s: NsdServiceInfo, done: () -> Unit) {
        if (Build.VERSION.SDK_INT < 34) { done(); return }
        val over = java.util.concurrent.atomic.AtomicBoolean()
        val cb = object : NsdManager.ServiceInfoCallback {
            fun end() { if (over.compareAndSet(false, true)) { runCatching { nsd.unregisterServiceInfoCallback(this) }; done() } }
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { if (over.compareAndSet(false, true)) done() }
            override fun onServiceUpdated(info: NsdServiceInfo) {
                if (over.get() || info.port !in 1..65535 || info.hostAddresses.isEmpty()) return
                if (running && hosts(info).any { own(it) }) found(info.port)
                end()
            }
            override fun onServiceLost() = end()
            override fun onServiceInfoCallbackUnregistered() {}
        }
        try { nsd.registerServiceInfoCallback(s, { it.run() }, cb) } catch (_: Throwable) { if (over.compareAndSet(false, true)) done(); return }
        com.thoxy.teluma.App.main.postDelayed({ cb.end() }, 5_000)
    }

    private fun hosts(info: NsdServiceInfo): List<InetAddress> = Compat.hosts(info)

    fun start() {
        if (running || nsd == null || !allowed(ctx)) return
        running = true
        try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery) } catch (_: Throwable) { running = false }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { nsd?.stopServiceDiscovery(discovery) }
    }
}
