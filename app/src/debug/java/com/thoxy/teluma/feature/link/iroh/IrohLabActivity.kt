package com.thoxy.teluma.feature.link.iroh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.util.Qr
import java.nio.ByteBuffer

/**
 * Debug builds only: the iroh measurement bench (docs/iroh.md). A screen, and the same commands from adb:
 *
 *     adb shell am start -n com.thoxy.teluma/.feature.link.iroh.IrohLabActivity --es cmd "'start'"
 *     adb shell am start -n com.thoxy.teluma/.feature.link.iroh.IrohLabActivity --es cmd "'connect <id or addr>'"
 *     adb shell am start -n com.thoxy.teluma/.feature.link.iroh.IrohLabActivity --es cmd "'ping <id> 100 50'"
 *
 * Commands: `start [norelay] [nodns] [nodht] [dhtip] [nomdns] [fresh] [log=<filter>]`, `stop`, `connect <id|addr>`,
 * `room <code>`, `say <text>` (to the room), `ping <id> [count=50] [interval ms=100]`, `stats`, `netchange`.
 * Every result is a logcat line of tag TelumaIrohLab; the ones to collect start with "M " (measurement).
 * The endpoint lives in [Lab] (the process), so turning the screen or recreating the activity keeps it.
 */
class IrohLabActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var idView: TextView
    private lateinit var qr: ImageView
    private lateinit var input: EditText
    private val onLog: (String) -> Unit = { line -> logView.append(line + "\n") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); setBackgroundColor(Color.BLACK) }
        idView = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; setTextIsSelectable(true) }
        qr = ImageView(this)
        input = EditText(this).apply { hint = "id, address or room code"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); isSingleLine = true }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, cmd: () -> String) = Button(this).apply { text = label; setOnClickListener { Lab.run(this@IrohLabActivity, cmd()) } }.also { buttons.addView(it) }
        button("Start") { "start" }
        button("Connect") { "connect ${input.text.toString().trim()}" }
        button("Room") { "room ${input.text.toString().trim()}" }
        button("Ping") { "ping ${input.text.toString().trim().substringBefore(' ')}" }
        button("Stats") { "stats" }
        button("Stop") { "stop" }
        logView = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        root.addView(LinearLayout(this).apply { addView(qr); addView(idView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) })
        root.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(android.widget.HorizontalScrollView(this).apply { addView(buttons) })
        root.addView(ScrollView(this).apply { addView(logView) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        Lab.lines.forEach(onLog)
        Lab.observers += onLog
        Lab.onAddr = ::showAddr
        showAddr()
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onDestroy() {
        Lab.observers -= onLog
        if (Lab.onAddr == ::showAddr) Lab.onAddr = {}
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        intent?.getStringExtra("cmd")?.let { Lab.run(this, it) }
    }

    private fun showAddr() {
        val a = Lab.iroh?.addr
        idView.text = when {
            !Iroh.available -> "libteluma_iroh is not in this build (teluma.iroh)"
            a == null -> "not started"
            else -> a
        }
        qr.setImageBitmap(a?.let { Qr.bitmap(it.substringBefore(' '), 3) })
    }
}

/** The bench's endpoint and its measurements, for the whole process. Main thread only. */
internal object Lab {
    const val TAG = "TelumaIrohLab"
    val lines = ArrayDeque<String>()
    val observers = mutableListOf<(String) -> Unit>()
    var onAddr: () -> Unit = {}
    var iroh: Iroh? = null; private set
    private var startedAt = 0L
    private var connectAt = HashMap<String, Long>()
    private var directSeen = HashSet<String>()
    private var roomAt = 0L
    private var room: ByteArray? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netChangeAt = 0L

    private fun now() = SystemClock.elapsedRealtime()

    fun log(s: String) {
        Log.i(TAG, s)
        lines.addLast(s)
        while (lines.size > 300) lines.removeFirst()
        observers.forEach { it(s) }
    }

    fun run(context: Context, line: String) {
        val words = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val arg = words.drop(1)
        log("> $line")
        try {
            when (words.firstOrNull()) {
                "start" -> start(context, arg)
                "stop" -> stop(context)
                "connect" -> {
                    val target = line.trim().substringAfter(' ').trim()
                    val id = target.substringBefore(' ')
                    connectAt[id] = now(); directSeen.remove(id)
                    log(if (need().connect(target)) "dialing $id" else "not an id or address")
                }
                "room" -> {
                    roomAt = now()
                    room = need().joinRoom(Iroh.roomSecret(arg.joinToString("")))
                    log("room topic ${room?.let { Iroh.hex(it) }}")
                }
                "say" -> room?.let { need().broadcast(it, arg.joinToString(" ").toByteArray()) } ?: log("no room")
                "ping" -> ping(arg.getOrNull(0) ?: return log("ping <id>"), arg.getOrNull(1)?.toIntOrNull() ?: 50, arg.getOrNull(2)?.toLongOrNull() ?: 100L)
                "stats" -> stats()
                "netchange" -> { netChangeAt = now(); need().networkChange() }
                "link" -> com.thoxy.teluma.feature.link.LinkLab.run(arg, ::log)
                else -> log("commands: start, stop, connect, room, say, ping, stats, netchange, link ...")
            }
        } catch (e: Exception) {
            log("error: $e")
        }
    }

    private fun need() = iroh ?: throw IllegalStateException("not started")

    private fun start(context: Context, arg: List<String>) {
        if (!Iroh.available) return log("libteluma_iroh is not in this build")
        iroh?.let { return log("already started: ${it.id}") }
        val prefs = context.getSharedPreferences("iroh_lab", Context.MODE_PRIVATE)
        if ("fresh" in arg) prefs.edit().remove("secret").apply()
        val secret = prefs.getString("secret", null)?.let { s -> ByteArray(32) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
            ?: Iroh.newSecret().also { prefs.edit().putString("secret", Iroh.hex(it)).apply() }
        val options = Iroh.Options(relays = "norelay" !in arg, n0Dns = "nodns" !in arg, dht = "nodht" !in arg, dhtIp = "dhtip" in arg, mdns = "nomdns" !in arg)
        Iroh.init(context, arg.firstOrNull { it.startsWith("log=") }?.substringAfter('=') ?: "warn")
        if (options.mdns) {
            multicast = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("iroh-lab").apply { setReferenceCounted(false); acquire() }
        }
        startedAt = now()
        iroh = Iroh.start(context, secret, options, { App.main.post(it) }, ::onEvent)
        log("M start id=${iroh?.id} options=$options")
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        netCallback = object : ConnectivityManager.NetworkCallback() {
            var first = true
            override fun onAvailable(network: Network) {
                App.main.post {
                    if (first) { first = false; return@post }
                    netChangeAt = now(); log("M netchange network=$network"); iroh?.networkChange()
                }
            }
            override fun onLost(network: Network) { App.main.post { log("M netlost network=$network") } }
        }.also { cm.registerDefaultNetworkCallback(it) }
    }

    private fun stop(context: Context) {
        netCallback?.let { runCatching { context.applicationContext.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netCallback = null
        multicast?.release(); multicast = null
        iroh?.close(); iroh = null
        pings.clear(); room = null
        log("stopped")
        onAddr()
    }

    private fun onEvent(e: Iroh.Event) {
        val t = now() - startedAt
        when (e) {
            is Iroh.Event.Ready -> { log("M ready ms=$t addr=${e.addr}"); onAddr() }
            is Iroh.Event.Addr -> { log("addr ${e.addr}"); onAddr() }
            is Iroh.Event.Relay -> log("M relay connected=${e.connected} url=${e.url} ms=$t")
            is Iroh.Event.PeerUp -> {
                val c = connectAt[e.peer]
                log("M peerup peer=${e.peer.take(8)} outgoing=${e.outgoing}" + (c?.let { " connect_ms=${now() - it}" } ?: ""))
            }
            is Iroh.Event.PeerDown -> log("M peerdown peer=${e.peer.take(8)} reason=${e.reason}")
            is Iroh.Event.Path -> {
                val c = connectAt[e.peer]
                val since = c?.let { " since_connect_ms=${now() - it}" } ?: ""
                val sinceNet = if (netChangeAt > 0) " since_netchange_ms=${now() - netChangeAt}" else ""
                log("M path peer=${e.peer.take(8)} direct=${e.direct} rtt_ms=${e.rttMs} addr=${e.addr}$since$sinceNet")
                if (e.direct && directSeen.add(e.peer)) log("M direct peer=${e.peer.take(8)}$since")
            }
            is Iroh.Event.Message -> onMessage(e)
            is Iroh.Event.SendFailed -> log("M sendfailed peer=${e.peer.take(8)} reason=${e.reason}")
            is Iroh.Event.Topic -> log("topic from=${e.from.take(8)}: ${String(e.data)}")
            is Iroh.Event.Neighbor -> log("M neighbor peer=${e.peer.take(8)} up=${e.up} since_room_ms=${now() - roomAt}")
            is Iroh.Event.Error -> log("error ${e.what}")
            is Iroh.Event.Sent -> {}
        }
    }

    // ---- pings: 'p' or 'q' (pong), reliable flag, sequence, sender's clock (ns); the other side sends it back as 'q'

    private class Run(val peer: String, val count: Int) {
        val sent = intArrayOf(0, 0)
        val rtts = arrayOf(ArrayList<Double>(), ArrayList<Double>())
    }
    private val pings = HashMap<String, Run>()

    private fun ping(peer: String, count: Int, interval: Long) {
        val iroh = need()
        val run = Run(peer, count)
        pings[peer] = run
        var seq = 0
        val tick = object : Runnable {
            override fun run() {
                if (pings[peer] !== run || this@Lab.iroh !== iroh) return
                if (seq < count) {
                    for (reliable in listOf(true, false)) {
                        val b = ByteBuffer.allocate(14).put('p'.code.toByte()).put(if (reliable) 1 else 0).putInt(seq).putLong(System.nanoTime())
                        if (iroh.send(peer, b.array(), reliable)) run.sent[if (reliable) 0 else 1]++
                    }
                    seq++
                    App.main.postDelayed(this, interval)
                } else App.main.postDelayed({ if (pings[peer] === run) { report(run); pings.remove(peer) } }, 2_000)
            }
        }
        log("pinging ${peer.take(8)}: $count x (stream + datagram), every $interval ms")
        tick.run()
    }

    private fun onMessage(e: Iroh.Event.Message) {
        val d = e.data
        if (d.size == 14 && d[0] == 'p'.code.toByte()) {
            d[0] = 'q'.code.toByte()
            iroh?.send(e.peer, d, e.reliable)
        } else if (d.size == 14 && d[0] == 'q'.code.toByte()) {
            val run = pings[e.peer] ?: return
            val b = ByteBuffer.wrap(d)
            val rtt = (System.nanoTime() - b.getLong(6)) / 1e6
            run.rtts[if (e.reliable) 0 else 1] += rtt
        } else log("message from=${e.peer.take(8)} reliable=${e.reliable} bytes=${d.size}")
    }

    private fun report(run: Run) {
        for ((i, name) in listOf("stream", "datagram").withIndex()) {
            val r = run.rtts[i].sorted()
            val sent = run.sent[i]
            val loss = if (sent == 0) 0.0 else 100.0 * (sent - r.size) / sent
            fun q(p: Double) = if (r.isEmpty()) "-" else String.format(java.util.Locale.ROOT, "%.1f", r[((r.size - 1) * p).toInt()])
            log("M ping peer=${run.peer.take(8)} mode=$name sent=$sent got=${r.size} loss_pct=${String.format(java.util.Locale.ROOT, "%.1f", loss)} rtt_min=${q(0.0)} rtt_med=${q(0.5)} rtt_p90=${q(0.9)} rtt_max=${q(1.0)}")
        }
        stats()
    }

    private fun stats() {
        val iroh = need()
        val rss = runCatching { java.io.File("/proc/self/status").readLines().first { it.startsWith("VmRSS") }.substringAfter(':').trim() }.getOrDefault("?")
        log("M stats peers=${iroh.peers.size} rss=$rss")
        for (p in iroh.peers) log("M peer ${iroh.peerInfo(p)}")
    }
}
