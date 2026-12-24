package com.thoxy.teluma.bridge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.view.FrameMetrics
import com.thoxy.teluma.App
import com.thoxy.teluma.ui.MainActivity

/**
 * Frame timing per screen (FrameMetrics of the activity's window), memory, uncaught exceptions, the device. Started
 * with the bridge; nothing of it exists in a release build.
 */
object Perf {
    class Frames { var n = 0; var jank = 0; var slow = 0; var frozen = 0; var worstMs = 0.0; var totalMs = 0.0 }
    /** per screen class: frames drawn while it was on top */
    val frames = java.util.concurrent.ConcurrentHashMap<String, Frames>()
    val crashes = java.util.concurrent.CopyOnWriteArrayList<Map<String, Any?>>()
    @Volatile private var frameNs = 16_666_667L

    fun start(ctx: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                crashes += linkedMapOf("t" to System.currentTimeMillis(), "thread" to t.name, "error" to e.toString(),
                    "stack" to generateSequence(e) { it.cause }.take(4).flatMap { c -> listOf("! $c") + c.stackTrace.take(10).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }.toList())
                Events.add("ev.crash", 'E', e.toString())
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
        (ctx as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) { if (a is MainActivity) watchFrames(a) }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        MainActivity.current?.let { watchFrames(it) }
    }

    private val watched = java.util.WeakHashMap<Activity, Boolean>()

    private fun watchFrames(a: MainActivity) {
        if (watched.put(a, true) != null) return
        val h = android.os.Handler(android.os.HandlerThread("bridge-frames").apply { isDaemon = true; start() }.looper)
        @Suppress("DEPRECATION") val rate = a.windowManager.defaultDisplay.refreshRate
        if (rate > 1) frameNs = (1e9 / rate).toLong()
        a.window.addOnFrameMetricsAvailableListener({ _, m, _ ->
            val ns = m.getMetric(FrameMetrics.TOTAL_DURATION)
            val f = frames.getOrPut(a.top?.javaClass?.simpleName ?: "?") { Frames() }
            synchronized(f) {
                f.n++; val ms = ns / 1e6; f.totalMs += ms
                if (ns > frameNs) f.jank++
                if (ns > 2 * frameNs) f.slow++
                if (ms > 700) f.frozen++
                if (ms > f.worstMs) f.worstMs = ms
            }
        }, h)
    }

    fun framesJson() = frames.mapValues { (_, f) -> synchronized(f) { linkedMapOf("n" to f.n, "jank" to f.jank, "slow" to f.slow, "frozen" to f.frozen.takeIf { it > 0 }, "worstMs" to f.worstMs, "avgMs" to if (f.n > 0) f.totalMs / f.n else null) } }

    fun memory(): Map<String, Any?> {
        val rt = Runtime.getRuntime()
        val mi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        return linkedMapOf("heapKb" to (rt.totalMemory() - rt.freeMemory()) / 1024, "heapMaxKb" to rt.maxMemory() / 1024, "nativeKb" to Debug.getNativeHeapAllocatedSize() / 1024,
            "pssKb" to mi.totalPss, "graphicsKb" to mi.getMemoryStat("summary.graphics")?.toLongOrNull(), "codeKb" to mi.getMemoryStat("summary.code")?.toLongOrNull(),
            "gcCount" to Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull(), "gcMs" to Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull())
    }

    fun summary(): Map<String, Any?> = linkedMapOf("frameMs" to frameNs / 1e6, "frames" to framesJson(), "mem" to memory(), "threads" to Thread.activeCount(), "crashes" to crashes.size.takeIf { it > 0 })

    fun ips(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { i -> i.inetAddresses.toList().map { "${i.name}:${it.hostAddress?.substringBefore('%')}" } }
    } catch (_: Throwable) { emptyList() }

    fun device(): Map<String, Any?> {
        val ctx = App.app
        val a = MainActivity.current
        @Suppress("DEPRECATION") val d = (a?.windowManager ?: ctx.getSystemService(android.view.WindowManager::class.java)).defaultDisplay
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val bat = ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return linkedMapOf(
            "model" to "${Build.MANUFACTURER} ${Build.MODEL}", "device" to Build.DEVICE, "api" to Build.VERSION.SDK_INT, "release" to Build.VERSION.RELEASE, "abis" to Build.SUPPORTED_ABIS.toList(),
            "display" to linkedMapOf("mode" to d.mode.let { "${it.physicalWidth}x${it.physicalHeight}@${it.refreshRate}" }, "modes" to d.supportedModes.map { "${it.physicalWidth}x${it.physicalHeight}@${"%.2f".format(it.refreshRate)}" }.distinct(),
                "hdr" to hdrTypes(d)?.map { when (it) { 1 -> "DV"; 2 -> "HDR10"; 3 -> "HLG"; 4 -> "HDR10+"; else -> "$it" } }, "density" to ctx.resources.displayMetrics.densityDpi),
            "net" to linkedMapOf("wifi" to caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI), "eth" to caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET),
                "cell" to caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR), "metered" to cm?.isActiveNetworkMetered, "ips" to ips()),
            "battery" to bat?.let { linkedMapOf("pct" to it.getIntExtra("level", -1), "plugged" to (it.getIntExtra("plugged", 0) != 0)) },
            "memClassMb" to ctx.getSystemService(android.app.ActivityManager::class.java)?.memoryClass,
        )
    }

    /** the decoders of the device (MediaCodecList): name, types, hardware or not */
    fun codecs(filter: String?): List<List<Any?>> = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
        .filter { !it.isEncoder && (filter == null || it.name.contains(filter, true) || it.supportedTypes.any { t -> t.contains(filter, true) }) }
        .map { listOf(it.name, it.supportedTypes.joinToString(","), if (Build.VERSION.SDK_INT >= 29) (if (it.isHardwareAccelerated) "hw" else "sw") else null) }
}

/** the HDR formats [d] says it shows (given by its mode since Android 14) */
private fun hdrTypes(d: android.view.Display): IntArray? =
    if (Build.VERSION.SDK_INT >= 34) d.mode.supportedHdrTypes else @Suppress("DEPRECATION") d.hdrCapabilities?.supportedHdrTypes
