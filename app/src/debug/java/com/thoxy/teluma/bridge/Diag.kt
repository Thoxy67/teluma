package com.thoxy.teluma.bridge

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import java.io.File

/**
 * What goes wrong without a screen saying so, in a debug build: StrictMode violations (disk or network on the main
 * thread, leaked closables, cursors, receivers), the main thread stalling (an ANR watchdog: a tick posted every second,
 * the main thread's stack taken when it has not run for [STALL_MS]), crashes kept in a file across the process's death,
 * and the system's own record of how the last processes ended (ANR, crash, killed for memory).
 */
object Diag {
    private const val STALL_MS = 2_000L
    private const val KEEP = 200

    private class V(val kind: String, val where: String) { var n = 0; var last = 0L; var stack: List<String> = emptyList() }
    private val violations = LinkedHashMap<String, V>()
    private val stalls = ArrayDeque<Map<String, Any?>>()
    @Volatile private var strictOn = false
    private lateinit var crashFile: File

    /** the first frame of the app's own code in [t] (what to fix), else the top frame */
    private fun appFrame(t: Throwable): String = t.stackTrace.firstOrNull { it.className.startsWith("com.thoxy.teluma") && !it.className.contains(".bridge.") }
        ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } ?: t.stackTrace.firstOrNull()?.toString() ?: "?"

    private fun record(kind: String, t: Throwable) {
        val where = appFrame(t)
        synchronized(violations) {
            val v = violations.getOrPut("$kind@$where") { V(kind, where) }
            if (v.n++ == 0) { v.stack = t.stackTrace.take(12).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }; Events.add("ev.strict", 'W', "$kind at $where") }
            v.last = System.currentTimeMillis()
            while (violations.size > KEEP) violations.remove(violations.keys.first())
        }
    }

    fun strict(on: Boolean) {
        if (Build.VERSION.SDK_INT < 28) return
        strictOn = on
        val ex = java.util.concurrent.Executors.newSingleThreadExecutor()
        Handler(Looper.getMainLooper()).post {
            if (!on) { StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX); StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX); return@post }
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls()
                .penaltyListener(ex) { v -> record(v.javaClass.simpleName.removeSuffix("Violation"), v) }.build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().detectLeakedSqlLiteObjects().detectActivityLeaks()
                .detectLeakedRegistrationObjects().detectFileUriExposure()
                .penaltyListener(ex) { v -> record(v.javaClass.simpleName.removeSuffix("Violation"), v) }.build())
        }
    }

    /** a tick on the main thread every second; one that has not run for [STALL_MS] is a stall, its stack taken */
    private fun watchdog() {
        val main = Handler(Looper.getMainLooper())
        Thread({
            var tick = 0L
            while (true) {
                val sent = ++tick
                val ran = java.util.concurrent.atomic.AtomicLong()
                val t0 = System.currentTimeMillis()
                main.post { ran.set(sent) }
                var reported = false
                while (ran.get() != sent) {
                    Thread.sleep(100)
                    val late = System.currentTimeMillis() - t0
                    if (!reported && late >= STALL_MS) {
                        reported = true
                        val st = Looper.getMainLooper().thread.stackTrace.take(25).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        val m = linkedMapOf<String, Any?>("t" to t0, "ms" to late, "top" to MainActivity.top(), "stack" to st)
                        synchronized(stalls) { stalls.addLast(m); while (stalls.size > 50) stalls.removeFirst() }
                        Events.add("ev.stall", 'W', "main thread stalled ${late} ms at ${st.firstOrNull { it.isNotEmpty() }}")
                    }
                }
                if (reported) synchronized(stalls) { stalls.lastOrNull()?.let { (it as MutableMap<String, Any?>)["ms"] = System.currentTimeMillis() - t0 } }
                Thread.sleep(1000)
            }
        }, "bridge-anr").apply { isDaemon = true }.start()
    }

    /** crashes go to a file before the process dies: read back by the next one */
    private fun keepCrashes() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val stack = generateSequence(e) { it.cause }.take(4).flatMap { c -> listOf("! $c") + c.stackTrace.take(14).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }.toList()
                crashFile.appendText(Json.write(linkedMapOf("t" to System.currentTimeMillis(), "thread" to t.name, "error" to e.toString().take(300), "where" to appFrame(e), "stack" to stack)) + "\n")
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    private fun crashes(): List<Any?> = try { crashFile.readLines().takeLast(20).mapNotNull { runCatching { Json.parse(it) }.getOrNull() } } catch (_: Throwable) { emptyList() }

    /** how the system says the last processes of this app ended (API 30+): ANR, crash, native crash, low memory, killed... */
    private fun exits(ctx: Context, stacks: Boolean): List<Map<String, Any?>> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return emptyList()
        return am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10).map { x ->
            val reason = when (x.reason) {
                android.app.ApplicationExitInfo.REASON_ANR -> "anr"; android.app.ApplicationExitInfo.REASON_CRASH -> "crash"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash"; android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"; android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "signaled"; android.app.ApplicationExitInfo.REASON_FREEZER -> "freezer"
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"; android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resources"; android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init_failure"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"; android.app.ApplicationExitInfo.REASON_OTHER -> "other"
                else -> "code ${x.reason}"
            }
            val m = linkedMapOf<String, Any?>("t" to x.timestamp, "reason" to reason, "desc" to x.description, "importance" to x.importance, "pssKb" to x.pss.takeIf { it > 0 })
            if (stacks && (x.reason == android.app.ApplicationExitInfo.REASON_ANR || x.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE))
                m["trace"] = try { x.traceInputStream?.use { s -> String(s.readNBytes(6000)) } } catch (_: Throwable) { null }
            m
        }
    }

    fun register(ctx: Context) {
        crashFile = File(ctx.filesDir, "bridge-crashes.jsonl")
        keepCrashes()
        strict(true)
        watchdog()
        Bridge.command("diag", "StrictMode violations (grouped by kind and app frame), main-thread stalls over ${STALL_MS} ms (with the main stack), crashes kept across " +
            "restarts, how the last processes ended (system: anr, crash, low_memory...); clear forgets, strict=false turns StrictMode off",
            Bridge.arg("clear", "bool", ""), Bridge.arg("strict", "bool", "StrictMode on (default) or off"), Bridge.arg("stacks", "bool", "stacks and ANR traces")) { r ->
            r.bool("strict")?.let { strict(it) }
            val stacks = r.bool("stacks") == true
            val out = linkedMapOf<String, Any?>(
                "strict" to strictOn,
                "violations" to synchronized(violations) { violations.values.sortedByDescending { it.n }.map { v -> linkedMapOf("kind" to v.kind, "where" to v.where, "n" to v.n, "last" to v.last, "stack" to v.stack.takeIf { stacks }) } },
                "stalls" to synchronized(stalls) { stalls.map { if (stacks) it else it - "stack" + ("at" to (it["stack"] as? List<*>)?.firstOrNull()) } },
                "crashes" to crashes().map { c -> if (stacks || c !is Map<*, *>) c else c - "stack" },
                "exits" to exits(ctx, stacks),
            )
            if (r.bool("clear") == true) { synchronized(violations) { violations.clear() }; synchronized(stalls) { stalls.clear() }; crashFile.delete() }
            out
        }
    }

    private object MainActivity { fun top(): String? = try { com.thoxy.teluma.ui.MainActivity.current?.top?.javaClass?.simpleName } catch (_: Throwable) { null } }
}
