package com.thoxy.teluma

import com.thoxy.teluma.data.Json
import com.thoxy.teluma.data.Playlist
import com.thoxy.teluma.feature.link.Auth
import com.thoxy.teluma.feature.link.DeviceKey
import com.thoxy.teluma.feature.link.Link
import com.thoxy.teluma.feature.link.LinkClock
import com.thoxy.teluma.feature.link.LinkCore
import com.thoxy.teluma.feature.link.LinkCrypto
import com.thoxy.teluma.feature.link.LinkEnv
import com.thoxy.teluma.feature.link.LinkRights
import com.thoxy.teluma.feature.link.LinkSig
import com.thoxy.teluma.feature.link.LinkTransport
import com.thoxy.teluma.feature.link.Right
import com.thoxy.teluma.feature.link.Slots
import com.thoxy.teluma.feature.link.acctOf
import com.thoxy.teluma.feature.link.acctV1Of
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import java.util.Random

/**
 * Several devices of a group at once ([LinkCore]), over a simulated clock and network: standby, cuts, restarts, old
 * messages handed again, claims that cross, a device of 1.2. After every single step, the streams open at the provider
 * are counted: never more than the account allows.
 */
class LinkSimTest {
    private val keepMono = LinkClock.mono
    private val keepWall = LinkClock.wall
    @After fun restore() { LinkClock.mono = keepMono; LinkClock.wall = keepWall }

    // ---- one device alone, two devices

    @Test fun theSecondDeviceIsRefusedWhileTheFirstPlays() {
        val s = Sim(1, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        assertEquals(Link.Grant.OK, s.ask(a))
        s.run(1_000)
        assertEquals(Link.Grant.FULL, s.ask(b))
        a.stop()
        s.run(3_000)
        assertEquals(Link.Grant.OK, s.ask(b))
    }

    @Test fun twoPlacesTakeTwoDevicesNotThree() {
        val s = Sim(2, limit = 2); val d = listOf(s.dev("a"), s.dev("b"), s.dev("c"))
        s.start(*d.toTypedArray())
        assertEquals(listOf(Link.Grant.OK, Link.Grant.OK, Link.Grant.FULL), d.map { s.ask(it) })
    }

    // ---- downloads

    /** the player takes the place of this device's download, whose connection is closed first (the count is checked at each step) */
    @Test fun aDownloadGivesItsPlaceToThePlayer() {
        for (alone in listOf(true, false)) {
            val s = Sim(41, limit = 1); val a = s.dev("a")
            if (alone) s.start(a) else s.start(a, s.dev("b"))
            s.on(a) { a.askDownload() }; s.run(10_000)
            assertEquals(Link.Grant.OK, a.dl)
            assertEquals(Link.Grant.OK, s.ask(a))
            assertEquals(setOf(Link.PLAYER), a.open)
            // never the other way round
            s.on(a) { a.askDownload() }; s.run(10_000)
            assertEquals(Link.Grant.FULL, a.dl)
            assertEquals(setOf(Link.PLAYER), a.open)
            a.stop(); s.run(5_000)
            s.on(a) { a.askDownload() }; s.run(10_000)
            assertEquals(Link.Grant.OK, a.dl)
        }
    }

    /** a place is free beside it: it goes on; stopping it would not make room: it goes on too */
    @Test fun aDownloadStopsOnlyForAPlace() {
        val s = Sim(42, limit = 2); val a = s.dev("a"); val b = s.dev("b"); val c = s.dev("c")
        s.start(a, b, c)
        s.on(a) { a.askDownload() }; s.run(10_000)
        assertEquals(Link.Grant.OK, s.ask(a))
        assertEquals(2, a.open.size)
        assertEquals(Link.Grant.FULL, s.ask(b))
        assertEquals(2, a.open.size)
    }

    @Test fun anUnknownLimitIsOneStream() {
        val s = Sim(3, limit = null); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        assertEquals(Link.Grant.OK, s.ask(a))
        assertEquals(Link.Grant.FULL, s.ask(b))
    }

    // ---- claims that cross

    @Test fun crossedClaimsOpenOneStream() {
        for (seed in 0L until 30L) {
            val s = Sim(seed, limit = 1); val a = s.dev("a"); val b = s.dev("b"); val c = s.dev("c", home = null)
            s.start(a, b, c)
            // asked within a moment of each other, before any of them can have heard the others
            for (d in listOf(a, b, c)) s.at(s.rnd.nextInt(400).toLong()) { s.on(d) { d.ask() } }
            s.run(12_000)
            assertEquals("seed $seed: ${a.answer} ${b.answer} ${c.answer}", 1, listOf(a, b, c).count { it.answer == Link.Grant.OK })
        }
    }

    // ---- taking over

    @Test fun aTakenStreamClosesBeforeTheOtherOpens() {
        val s = Sim(5, limit = 1); val a = s.dev("a", closeMs = 4_000); val b = s.dev("b")
        s.start(a, b)
        assertEquals(Link.Grant.OK, s.ask(a))
        s.run(1_000)
        assertTrue(s.take(b, a))
        assertEquals("b", a.lostTo)
        assertEquals(Link.Grant.OK, s.ask(b))
        s.run(5_000)
        assertTrue(a.open.isEmpty() && b.open.isNotEmpty())
    }

    // ---- standby

    @Test fun aDeviceBackFromALongStandbyLetsItsStreamGo() {
        val s = Sim(6, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        assertEquals(Link.Grant.OK, s.ask(a))
        s.run(5_000)
        s.sleep(a)
        // its place is kept for it a while
        s.run(60_000)
        assertEquals(Link.Grant.FULL, s.ask(b))
        s.run(60_000)
        assertEquals(Link.Grant.OK, s.ask(b))
        s.wake(a)
        s.run(20_000)
        assertTrue("the stream of before standby is over", a.open.isEmpty() && a.core.mine.isEmpty())
        assertTrue("and what the other device plays goes on", b.open.isNotEmpty() && b.lostTo == null)
        assertEquals(Link.Grant.FULL, s.ask(a))
    }

    @Test fun aClaimLeftByAStandbyIsMadeAgain() {
        val s = Sim(7, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        s.sleep(b); s.run(Link.ONLINE_MS / 2)
        // b is not there to acknowledge: the claim stands until this device sleeps itself
        s.on(a) { a.ask() }
        s.run(500)
        s.sleep(a); s.wake(b)
        s.run(200_000)
        assertEquals(Link.Grant.OK, s.ask(b))
        s.wake(a)
        s.run(20_000)
        assertEquals(Link.Grant.FULL, a.answer)
    }

    // ---- the local network

    /** a router that drops the broadcasts: the address each says through the server is tried, and what is there answers */
    @Test fun devicesOfOneNetworkFindEachOtherWithoutBroadcasts() {
        val s = Sim(51, limit = 1); val a = s.dev("a"); val b = s.dev("b"); val c = s.dev("c", home = 2)
        s.quiet = true
        s.start(a, b, c)
        s.run(20_000)
        assertTrue(a.core.peers.getValue("b").onLan && b.core.peers.getValue("a").onLan)
        assertTrue(!a.core.peers.getValue("c").onLan && !c.core.peers.getValue("a").onLan)
    }

    /** a server faster than the local network (it is on it): its copy comes first, the devices are at home all the same */
    @Test fun aServerFasterThanTheLocalNetworkHidesNobody() {
        val s = Sim(53, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.fast = true
        s.start(a, b)
        s.run(20_000)
        repeat(20) {
            s.run(10_000)
            assertTrue("at ${it * 10} s", a.core.peers.getValue("b").onLan && b.core.peers.getValue("a").onLan)
        }
        // what b said, posted again at once from another address of the network: b stays where it is
        val home = a.core.peers.getValue("b").lan
        for (m in s.recorded.filter { it.from === b }) s.on(a) { a.take(m.sealed, LinkTransport.From("lan", lan = "10.0.1.99")) }
        s.run(1_000)
        assertEquals(home, a.core.peers.getValue("b").lan)
    }

    /** the server does not see sizes: a key, a pause and a status weigh the same steps */
    @Test fun whatIsSaidWeighsWholeSteps() {
        val s = Sim(52, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b); s.ask(a)
        s.on(a) { a.core.sendTo(a.core.peers.getValue("b"), mapOf("t" to "key", "to" to "b", "k" to "é")) }
        s.run(5_000)
        val sizes = s.recorded.filter { it.from === a }.map { LinkSig.split(it.text).first.toByteArray().size }
        assertTrue("$sizes", sizes.size > 3 && sizes.all { it % LinkSig.STEP == 0 })
    }

    // ---- cuts

    @Test fun aDeviceCutOffStopsBeforeTheOthersStopCountingIt() {
        val s = Sim(8, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        assertEquals(Link.Grant.OK, s.ask(a))
        s.run(30_000)
        // cut from the group, not from the provider: its stream goes on
        s.cut(a)
        val cutAt = s.now
        while (a.open.isNotEmpty()) s.run(500)
        assertTrue("fenced after ${s.now - cutAt} ms", s.now - cutAt < Link.HOLD_MS - 5_000)
        assertTrue("told", a.cut)
        // whoever waits gets the place in the end, never before (checked at each step)
        var tries = 0
        while (s.ask(b) != Link.Grant.OK) { s.run(2_000); tries++; assertTrue(tries < 60) }
        s.join(a, home = 1)
        s.run(20_000)
        assertEquals(Link.Grant.FULL, s.ask(a))
    }

    /** two servers in one group: a device that cannot be heard may hold the place, nothing opens without the user's word */
    @Test fun aDeviceOnAnotherServerIsNotTakenAsHeard() {
        for (home in listOf(1, 2)) {
            val s = Sim(31L + home, limit = 1); val a = s.dev("a"); val b = s.dev("b")
            s.start(a, b)
            assertEquals(Link.Grant.OK, s.ask(a))
            b.srv = "two"; s.join(b, home)
            s.run(Link.HOLD_MS + 5_000)
            // on the same network they still hear each other; elsewhere, nothing says that the place is free
            assertEquals(if (home == 1) Link.Grant.FULL else Link.Grant.UNREACHABLE, s.ask(b))
            // both on one server again
            a.srv = "two"; s.join(a, 1); s.run(20_000)
            assertEquals(1, listOf(a, b).count { s.ask(it) == Link.Grant.OK })
        }
    }

    @Test fun aDeviceCutOffOpensNothing() {
        val s = Sim(9, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        s.cut(b)
        s.run(Link.HOLD_MS + 5_000)
        assertEquals(Link.Grant.UNREACHABLE, s.ask(b))
        assertEquals(Link.Grant.OK, s.ask(a))
    }

    @Test fun aRestartedDeviceHearsTheStreamsFirst() {
        for (seed in 0L until 10L) {
            val s = Sim(100 + seed, limit = 1); val a = s.dev("a", home = 1); val b = s.dev("b", home = 2)
            s.start(a, b)
            assertEquals(Link.Grant.OK, s.ask(a))
            s.run(1_000 + s.rnd.nextInt(20_000).toLong())
            // the device that plays may itself be cut: what it said last is kept on the server
            if (seed % 2 == 1L) s.cut(a)
            s.restart(b)
            s.on(b) { b.ask() }
            s.run(15_000)
            assertEquals("seed $seed", Link.Grant.FULL, b.answer)
        }
    }

    // ---- old messages handed again

    @Test fun oldMessagesFreeNothingAndStopNothing() {
        val s = Sim(10, limit = 1); val a = s.dev("a"); val b = s.dev("b")
        s.start(a, b)
        s.run(20_000)
        // the statuses of before (nobody plays), then a real take-over
        assertEquals(Link.Grant.OK, s.ask(a)); s.run(1_000)
        assertTrue(s.take(b, a)); s.run(1_000)
        val old = s.recorded.toList()
        assertTrue(old.any { it.text.contains("\"t\":\"take\"") })
        s.run(60_000)
        assertEquals(Link.Grant.OK, s.ask(a))
        // everything said until then, posted again by someone on the network, by a relay, to both
        for (d in listOf(a, b)) for (m in old) {
            s.at(s.rnd.nextInt(20_000).toLong()) { s.on(d) { d.take(m.sealed, LinkTransport.From("lan", lan = "10.0.1.99")) } }
            s.at(s.rnd.nextInt(20_000).toLong()) { s.on(d) { d.take(m.sealed, LinkTransport.From("mqtt")) } }
        }
        repeat(10) { s.run(2_000); assertEquals(Link.Grant.FULL, s.ask(b)) }
        assertTrue("the stream plays on", a.open.isNotEmpty() && a.lostTo == null)
        // to a device that has just started, and has heard nothing yet to tell them by
        s.restart(b)
        for (m in old) s.at(s.rnd.nextInt(1_500).toLong()) { s.on(b) { b.take(m.sealed, LinkTransport.From("mqtt")) } }
        s.on(b) { b.ask() }
        s.run(12_000)
        assertEquals(Link.Grant.FULL, b.answer)
    }

    // ---- a device of 1.2 in the group

    @Test fun aDeviceOfOnePointTwoIsCounted() {
        val s = Sim(11, limit = 1); val a = s.dev("a"); val o = s.old("o")
        s.start(a, o)
        s.on(o) { o.ask() }
        s.run(3_000)
        assertTrue(o.open.isNotEmpty())
        assertEquals(Link.Grant.FULL, s.ask(a))
        s.on(o) { o.stop() }
        s.run(5_000)
        assertEquals(Link.Grant.OK, s.ask(a))
        s.run(1_000)
        s.on(o) { o.ask() }
        s.run(5_000)
        assertTrue("it counts ours too", o.open.isEmpty())
    }

    /** It knows an account by its old name only: asked under the new one, it refused every take-over. */
    @Test fun aStreamIsTakenOverFromADeviceOfOnePointTwo() {
        val s = Sim(12, limit = 1); val a = s.dev("a"); val o = s.old("o")
        s.start(a, o)
        s.on(o) { o.ask() }
        s.run(3_000)
        assertTrue(s.take(a, o))
        assertEquals(Link.Grant.OK, s.ask(a))
    }

    @Test fun claimsThatCrossWithOnePointTwo() {
        for (seed in 0L until 30L) {
            val s = Sim(200 + seed, limit = 1); val a = s.dev("a"); val b = s.dev("b"); val o = s.old("o")
            s.start(a, b, o)
            s.at(s.rnd.nextInt(300).toLong()) { s.on(a) { a.ask() } }
            s.at(s.rnd.nextInt(300).toLong()) { s.on(b) { b.ask() } }
            s.at(s.rnd.nextInt(300).toLong()) { s.on(o) { o.ask() } }
            s.run(12_000)
            assertEquals("seed $seed", 1, listOf(a, b, o).count { it.open.isNotEmpty() })
        }
    }

    // ---- anything, in any order

    @Test fun whateverHappensTheLimitHolds() {
        for (seed in 0L until 12L) {
            val s = Sim(1_000 + seed, limit = 1 + (seed % 2).toInt(), dup = 0.2)
            val d = listOf(s.dev("a"), s.dev("b"), s.dev("c", home = 2), s.dev("d", home = null))
            s.start(*d.toTypedArray())
            repeat(100) {
                val x = d[s.rnd.nextInt(d.size)]
                when (s.rnd.nextInt(12)) {
                    in 0..4 -> if (!x.asleep) s.on(x) { x.ask() }
                    5 -> if (!x.asleep) x.stop()
                    6 -> { val y = d.firstOrNull { it !== x && it.open.isNotEmpty() }; if (y != null && !x.asleep) s.on(x) { x.takeFrom(y) } }
                    7 -> if (!x.asleep) s.sleep(x)
                    8 -> s.cut(x)
                    9 -> s.restart(x)
                    else -> { if (x.asleep) s.wake(x); if (!x.net) s.join(x, x.home0) }
                }
                s.run(s.rnd.nextInt(15_000).toLong())
            }
            // the group heals: everyone back, one of them plays again (nothing stays counted for ever)
            for (x in d) { if (x.asleep) s.wake(x); if (!x.net) s.join(x, x.home0); x.stop() }
            s.run(Link.HOLD_MS + 20_000)
            assertEquals("seed $seed", Link.Grant.OK, s.ask(d[0]))
        }
    }

    // ---- the simulation

    /** the account of every device here, one playlist */
    private val playlist = Playlist(1, "p", Playlist.TYPE_XTREAM, "http://tv.example:8080", "user", "pass", "", "", 0, 0, "")
    private val acct = acctOf(playlist)

    private class Sent(val from: Node, val sealed: ByteArray, private val key: ByteArray) {
        val text get() = LinkCrypto.unseal(key, sealed)
    }

    /** The world: one clock, one queue of what is to happen, the network. */
    private inner class Sim(seed: Long, val limit: Int?, val dup: Double = 0.0) {
        val rnd = Random(seed)
        val keys = Link.Keys(ByteArray(32) { 7 }, "tag", "hint")
        var now = 1_000_000L
        private var seq = 0L
        private inner class Ev(val at: Long, val n: Long, val dev: Node?, val run: Runnable)
        private val queue = PriorityQueue<Ev>(compareBy<Ev> { it.at }.thenBy { it.n })
        /** what a device in standby was to run, and how long each had left (its timers stop with it) */
        private val frozen = HashMap<Node, List<Pair<Long, Runnable>>>()
        val nodes = ArrayList<Node>()
        private var cur: Node? = null
        /** every message said, as a listener of the network has them */
        val recorded = ArrayList<Sent>()
        /** the server keeps the last status of a device that plays ([LinkTransport.status]) */
        private val kept = HashMap<Node, Pair<Long, ByteArray>>()

        init {
            LinkClock.mono = { now }
            // (each device has its own date, minutes or years apart)
            LinkClock.wall = { 1_800_000_000_000L + now + (cur?.skew ?: 0L) }
        }

        fun dev(id: String, home: Int? = 1, closeMs: Long = 300) = Dev(this, id, home, closeMs).also { nodes += it }
        fun old(id: String) = Old(this, id).also { nodes += it }

        fun at(ms: Long, dev: Node? = null, run: Runnable) {
            if (dev != null && dev.asleep) { frozen[dev] = frozen[dev].orEmpty() + (ms to run); return }
            queue += Ev(now + ms, seq++, dev, run)
        }
        fun cancel(dev: Node, run: Runnable) {
            queue.removeAll { it.dev === dev && it.run === run }
            frozen[dev]?.let { l -> frozen[dev] = l.filter { it.second !== run } }
        }

        /** [f] on the thread of [d], under its date */
        fun <T> on(d: Node, f: () -> T): T {
            val was = cur
            cur = d
            try { return f() } finally { cur = was; check() }
        }

        fun run(ms: Long) {
            val end = now + ms
            while (true) {
                val e = queue.peek()?.takeIf { it.at <= end } ?: break
                queue.poll()
                now = maxOf(now, e.at)
                if (e.dev != null) on(e.dev) { e.run.run() } else e.run.run()
                check()
            }
            now = end
            check()
        }

        /** the invariant: what the provider sees */
        private fun check() {
            val open = nodes.sumOf { it.connections() }
            if (open > (limit ?: Slots.UNKNOWN)) throw AssertionError("$open streams at ${now - 1_000_000} ms: " +
                nodes.joinToString { "${it.id} open=${it.open} closing=${it.closing.map { t -> t - now }} asleep=${it.asleep} net=${it.net}" })
        }

        fun start(vararg d: Node) {
            for (x in d) on(x) { x.boot(nodes.filter { it !== x }.map { it.id }) }
            run(5_000)
        }

        /** [d] asks for its stream and gets its answer */
        fun ask(d: Dev): Link.Grant {
            on(d) { d.ask() }
            var n = 0
            while (d.answer == null) { run(100); if (++n > 200) throw AssertionError("no answer to ${d.id}") }
            return d.answer!!
        }

        fun take(by: Dev, from: Node): Boolean {
            var got: Boolean? = null
            on(by) { by.core.takeOver(by.core.peers.getValue(from.id), acct) { got = it } }
            var n = 0
            while (got == null) { run(100); if (++n > 200) throw AssertionError("no answer") }
            // (its status without the stream travels beside the answer)
            run(700)
            return got!!
        }

        fun serverOf(id: String) = nodes.firstOrNull { it.id == id }?.srv

        // -- what happens to a device

        fun sleep(d: Node) {
            val mine = queue.filter { it.dev === d }
            queue.removeAll(mine.toSet())
            frozen[d] = mine.sortedWith(compareBy<Ev> { it.at }.thenBy { it.n }).map { (it.at - now) to it.run }
            d.asleep = true
            d.closing.clear()
        }

        fun wake(d: Node) {
            d.asleep = false
            // the player finds its connection dead, and opens it again if it still has its place
            d.awakeAt = now + 2_500
            frozen.remove(d).orEmpty().forEach { (left, run) -> at(left, d, run) }
        }

        /** [d] reaches nobody of the group any more; the provider, still */
        fun cut(d: Node) {
            d.net = false; d.home = null
            on(d) { d.network(false) }
        }

        fun join(d: Node, home: Int?) {
            d.net = true; d.home = home
            if (d.asleep) return
            on(d) { d.network(true) }
        }

        /** the app of [d] dies (its connections with it) and starts again */
        fun restart(d: Dev) {
            queue.removeAll { it.dev === d }
            frozen.remove(d)
            d.asleep = false; d.open.clear(); d.closing.clear()
            on(d) { d.boot(emptyList()) }
        }

        // -- the network

        private fun near(a: Node, b: Node) = a.home != null && a.home == b.home && !a.asleep && !b.asleep

        private fun deliver(to: Node, sealed: ByteArray, from: LinkTransport.From) = on(to) { to.take(sealed, from) }

        /** a post to an address of the local network: [done] true once that device took it */
        fun post(from: Node, addr: String?, sealed: ByteArray, done: (Boolean) -> Unit) {
            record(from, sealed)
            val to = nodes.firstOrNull { "${it.ip}:9" == addr }
            val ip = from.ip
            at(2 + rnd.nextInt(30).toLong()) {
                if (to != null && ip != null && near(from, to)) {
                    deliver(to, sealed, LinkTransport.From("lan", lan = ip))
                    at(2) { done(true) }
                } else at(1_500) { done(false) }
            }
        }

        /** through the server: every device that listens gets it, late, perhaps twice, in any order */
        fun relay(from: Node, sealed: ByteArray, done: (Boolean) -> Unit) {
            if (!from.net || from.asleep) return done(false)
            record(from, sealed)
            at(40 + rnd.nextInt(150).toLong()) { from.tookAt = now; done(true) }
            for (to in nodes) if (to !== from && to.srv == from.srv) repeat(if (rnd.nextDouble() < dup) 2 else 1) { i ->
                at((if (fast) 1L else 50 + rnd.nextInt(550).toLong()) + i * rnd.nextInt(5_000)) {
                    if (to.net && !to.asleep) deliver(to, sealed, LinkTransport.From("mqtt"))
                }
            }
        }

        private fun record(from: Node, sealed: ByteArray) { recorded += Sent(from, sealed, keys.key) }

        fun keep(from: Node, sealed: ByteArray) { if (from.net) kept[from] = now to sealed }

        /** [d] listens to the server (again): what it keeps comes first, then it says it is there */
        fun subscribe(d: Dev) {
            val core = d.core
            at(300, d) {
                if (!d.net || d.core !== core) return@at
                for ((from, k) in kept) if (from !== d && from.srv == d.srv && now - k.first < 120_000) d.take(k.second, LinkTransport.From("mqtt"))
                core.wayUp(first = true)
            }
        }

        /** the server answers before the local network does */
        var fast = false

        /** the network drops the broadcasts */
        var quiet = false

        /** [d] says on its network that it is there */
        fun announce(d: Dev) {
            if (quiet) return
            for (o in nodes) if (o !== d) at(5) {
                if (!near(d, o)) return@at
                on(o) { o.greeted(d.id, "${d.ip}:9") }
                on(d) { d.greeted(o.id, "${o.ip}:9") }
            }
        }
    }

    /** What the provider and the network see of a device. */
    private abstract class Node(val sim: Sim, val id: String, val home0: Int?) {
        var home = home0
        var net = true
        var asleep = false
        var awakeAt = 0L
        /** its date against the others' */
        var skew = 0L
        /** the server it listens to; null: a device of a version from before the servers */
        var srv: String? = "one"
        /** when the server last took a message of it */
        var tookAt = 0L
        /** its streams open at the provider, and those being closed (when each will be) */
        val open = LinkedHashSet<String>()
        val closing = ArrayList<Long>()
        val ip get() = home?.let { "10.0.$it.${sim.nodes.indexOf(this) + 1}" }

        fun connections(): Int {
            closing.removeAll { it <= sim.now }
            return if (asleep) 0 else closing.size + if (sim.now < awakeAt) 0 else open.size
        }

        fun close(stream: String, ms: Long) { if (open.remove(stream) && !asleep && sim.now >= awakeAt) closing += sim.now + ms }

        abstract fun boot(others: List<String>)
        abstract fun take(sealed: ByteArray, from: LinkTransport.From)
        abstract fun network(up: Boolean)
        /** a device announced itself on this one's network */
        abstract fun greeted(dev: String, addr: String)
    }

    /** A device of this version. */
    private inner class Dev(sim: Sim, id: String, home: Int?, val closeMs: Long) : Node(sim, id, home) {
        private val store = HashMap<String, String>()
        private val key = DeviceKey.create()
        lateinit var rights: LinkRights
        lateinit var core: LinkCore
        /** what its last question got, who took its stream, its streams stopped for want of the group */
        var answer: Link.Grant? = null
        var lostTo: String? = null
        var cut = false

        init { skew = (id[0] - 'a') * 400_000L }

        /** the app starts: what is stored is all it has */
        override fun boot(others: List<String>) {
            rights = LinkRights({ store["link_rights"].orEmpty() }, { store["link_rights"] = it })
            // (the devices of the household, approved)
            if (rights.fresh) rights.migrate(others)
            answer = null; tookAt = 0
            val c = LinkCore(env()); core = c
            c.up(sim.keys)
            c.ways = listOf(Lan(this), Room(this))
            c.tickAt = LinkClock.now()
            sim.announce(this)
            if (net) sim.subscribe(this)
            val beat = object : Runnable { override fun run() { c.beat(); sim.at(Link.TICK_MS, this@Dev, this) } }
            sim.at(Link.TICK_MS, this, beat)
        }

        override fun take(sealed: ByteArray, from: LinkTransport.From) = core.receive(LinkCrypto.unseal(sim.keys.key, sealed), from)
        override fun network(up: Boolean) = core.networkChanged(up)
        override fun greeted(dev: String, addr: String) = core.greet(addr)

        /** the player opens the channel */
        fun ask() {
            answer = null; lostTo = null
            core.acquire(Link.PLAYER, playlist, "ch", "Channel", lost = { by -> lostTo = by; close(Link.PLAYER, closeMs) }) { g ->
                answer = g
                if (g == Link.Grant.OK) open += Link.PLAYER
            }
        }

        /** a download of this device asks for a place */
        var dl: Link.Grant? = null
        fun askDownload(n: Int = 1) {
            dl = null
            val id = Link.DOWNLOAD + n
            core.acquire(id, playlist, null, "Film", true, lost = { close(id, closeMs) }) { g -> dl = g; if (g == Link.Grant.OK) open += id }
        }

        fun stop() = sim.on(this) { close(Link.PLAYER, closeMs); core.release(Link.PLAYER) }

        fun takeFrom(d: Node) { core.takeOver(core.peers[d.id] ?: return, acct) { ok -> if (ok) ask() } }

        private fun env() = object : LinkEnv {
            override val id get() = this@Dev.id
            override val name get() = this@Dev.id
            override val key get() = this@Dev.key
            override val rights get() = this@Dev.rights
            override val enabled get() = true
            override fun text(k: String) = store[k].orEmpty()
            override fun setText(k: String, v: String) { store[k] = v }
            override fun post(run: Runnable) = sim.at(0, this@Dev, run)
            override fun later(ms: Long, run: Runnable) = sim.at(ms, this@Dev, run)
            override fun cancel(run: Runnable) = sim.cancel(this@Dev, run)
            override fun changed() {}
            override fun playlists(): Collection<Playlist> = listOf(playlist)
            override fun known(pl: Playlist) = sim.limit
            override fun byHand(pl: Playlist) = false
            override fun rankOf(id: String): Int? = null
            override fun quiet(then: () -> Unit) = sim.at((closing.maxOrNull() ?: sim.now) - sim.now, this@Dev) { then() }
            override fun said(): Map<String, Any?> = mapOf("name" to id, "lan" to ip?.let { "$it:9" }, "dk" to this@Dev.key.said, "rv" to 1L)
            override fun postTo(addr: String, sealed: ByteArray) = sim.post(this@Dev, addr, sealed) {}
            override fun wanted() {}
            override fun idle() = false
            override fun networkLost() {}
            override fun networkUp() { if (net) sim.subscribe(this@Dev) }
            override fun announce() = sim.announce(this@Dev)
            override fun near(addr: String?) = addr != null && ip != null && addr.substringBeforeLast('.') == ip!!.substringBeforeLast('.')
            override fun onRights(peer: Link.Peer, m: Map<*, *>, auth: Auth, fresh: Boolean) {
                (m["dk"] as? String)?.let { peer.dk = it }
                if (fresh) this@Dev.rights.seen(peer.id, peer.id, "", peer.dk, auth)
            }
            override fun onAddresses(peer: Link.Peer, m: Map<*, *>) {}
            override fun onServer(peer: Link.Peer, m: Map<*, *>) {}
            override fun onStatusTaken(peer: Link.Peer) {}
            override fun may(peer: Link.Peer, right: Right, auth: Auth, t: Any?, m: Map<*, *>) = this@Dev.rights.permits(peer.id, right, auth).ok
            override fun refused(peer: Link.Peer, right: Right, t: Any?, m: Map<*, *>) {
                if (t == "take") core.sendTo(peer, mapOf("t" to "took", "to" to peer.id, "rid" to m["rid"], "ok" to false))
            }
            override fun onOrder(peer: Link.Peer, t: Any?, m: Map<*, *>) {}
            override fun probeGone(peer: Link.Peer, then: (Boolean) -> Unit) = then(false)
            override fun cutOff() { cut = true }
        }
    }

    /** the local network, as [LinkCore] sees it */
    private class Lan(val d: Node) : LinkTransport {
        override val name = "lan"
        override val room = false
        override val up get() = d.home != null
        override fun start() {}
        override fun close() {}
        override fun reaches(peer: Link.Peer) = peer.onLan
        override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = done(false)
        override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = d.sim.post(d, peer.lan, sealed, done)
    }

    /** the server */
    private class Room(val d: Node) : LinkTransport {
        override val name = "mqtt"
        override val room = true
        override val up get() = d.net
        override val tookAt get() = d.tookAt
        override fun start() {}
        override fun close() {}
        override fun reaches(peer: Link.Peer) = d.net
        override fun covers(id: String) = d.srv != null && d.sim.serverOf(id) == d.srv
        override fun status(sealed: ByteArray) { d.sim.keep(d, sealed); d.sim.relay(d, sealed) {} }
        override fun broadcast(sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = d.sim.relay(d, sealed, done)
        override fun direct(peer: Link.Peer, sealed: ByteArray, kind: LinkTransport.Kind, done: (Boolean) -> Unit) = d.sim.relay(d, sealed, done)
    }

    /**
     * A device of 1.2, by what it says and does: no signature, no nonce, no acknowledgement of claims, the old name of
     * the account; a status every 25 s; a claim stands 1.2 s, then opens when nothing it heard comes before it.
     */
    private inner class Old(sim: Sim, id: String) : Node(sim, id, 1) {
        private val name = acctV1Of(playlist)
        private var n = 0L
        private var lamport = 0L
        private var hold: Slots.Hold? = null
        private val others = HashMap<String, List<Slots.Hold>>()
        private val at = HashMap<String, Long>()
        private val addrs = HashMap<String, String>()

        override fun boot(others: List<String>) {
            srv = null
            val beat = object : Runnable { override fun run() { publish(); sim.at(25_000, this@Old, this) } }
            sim.at(500, this) { publish(ask = true) }
            sim.at(25_000, this, beat)
        }

        override fun network(up: Boolean) {}
        override fun greeted(dev: String, addr: String) { if (addrs.put(dev, addr) != addr) publish(ask = true) }

        private fun send(body: Map<String, Any?>) {
            val m = linkedMapOf<String, Any?>("v" to 1L, "from" to id, "s" to "old", "n" to ++n, "at" to LinkClock.wall())
            m.putAll(body)
            val sealed = LinkCrypto.seal(sim.keys.key, Json.write(m).toString())
            for (a in addrs.values) sim.post(this, a, sealed) {}
            sim.relay(this, sealed) {}
        }

        private fun publish(ask: Boolean = false) = send(linkedMapOf<String, Any?>("t" to "st", "name" to id, "lan" to "$ip:9",
            "holds" to listOfNotNull(hold).map { h -> linkedMapOf("a" to h.acct, "c" to h.ch, "ti" to h.title, "k" to "live", "i" to h.id, "ts" to h.ts, "p" to h.pending) },
            "lim" to emptyList<Any>()).apply { if (ask) put("q", true) })

        fun ask() {
            if (others.values.any { l -> l.any { it.acct == name } }) return
            lamport = maxOf(LinkClock.wall(), lamport + 1)
            val h = Slots.Hold(name, "ch", "Channel", id = Link.PLAYER, ts = lamport, pending = true)
            hold = h
            publish()
            sim.at(1_200, this) {
                if (hold !== h) return@at
                hold = if (Slots.keeps(1, id, h, listOf(h), others)) { open += Link.PLAYER; Slots.Hold(name, "ch", "Channel", id = Link.PLAYER, ts = h.ts) } else null
                publish()
            }
        }

        fun stop() { close(Link.PLAYER, 0); hold = null; publish() }

        override fun take(sealed: ByteArray, from: LinkTransport.From) {
            // (it reads the signature as one more field)
            val m = Json.parse(LinkSig.split(LinkCrypto.unseal(sim.keys.key, sealed)).first) as Map<*, *>
            val dev = m["from"] as String
            val to = m["to"] as? String
            if (dev == id || to != null && to != id) return
            when (m["t"]) {
                "st" -> {
                    if ((m["n"] as Number).toLong() <= (at.put(dev, (m["n"] as Number).toLong()) ?: 0L)) return
                    if (from.lan != null) addrs[dev] = "${from.lan}:9"
                    others[dev] = (m["holds"] as List<*>).map { h -> (h as Map<*, *>).let {
                        Slots.Hold(it["a"] as String, it["c"] as? String, "", id = it["i"] as String, ts = (it["ts"] as Number).toLong(), pending = it["p"] == true)
                    } }
                    others.values.forEach { l -> l.forEach { if (it.ts > lamport) lamport = it.ts } }
                    if (m["q"] == true || hold != null && others.getValue(dev).any { it.pending }) sim.at(300, this) { publish() }
                    val h = hold ?: return
                    if (!Slots.keeps(1, id, h, listOf(h), others)) stop()
                }
                "take" -> {
                    val ok = hold != null && m["a"] == name
                    if (ok) stop()
                    send(mapOf("t" to "took", "to" to dev, "rid" to m["rid"], "ok" to ok))
                }
            }
        }
    }
}
