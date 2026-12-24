package com.thoxy.teluma

import com.thoxy.teluma.feature.link.Answer
import com.thoxy.teluma.feature.link.Auth
import com.thoxy.teluma.feature.link.Choice
import com.thoxy.teluma.feature.link.DeviceKey
import com.thoxy.teluma.feature.link.LinkRights
import com.thoxy.teluma.feature.link.LinkSig
import com.thoxy.teluma.feature.link.Prio
import com.thoxy.teluma.feature.link.Right
import com.thoxy.teluma.feature.link.Slots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-device keys, rights and requests of the linked devices ([LinkRights], [LinkSig], [Prio]). */
class LinkRightsTest {
    private var now = 1_000_000L
    private var stored = ""
    private fun rights(text: String = stored) = LinkRights({ text }, { stored = it }, mono = { now }, wall = { 1_700_000_000_000L + now })

    private fun verifier(frame: String, sig: ByteArray?): (String) -> Boolean = { k -> sig != null && LinkSig.verify(k, frame, sig) }

    // ---- signatures

    @Test fun aSignedFrameChecksAgainstItsKeyAndNoOther() {
        val k = DeviceKey.create(); val other = DeviceKey.create()
        val frame = """{"v":2,"from":"tv","s":"ab","n":7,"at":1,"t":"key","to":"x","k":"ok"}"""
        val sent = LinkSig.sign(frame, k)
        val (t, sig) = LinkSig.split(sent)
        assertEquals(frame, t)
        assertNotNull(sig)
        assertTrue(LinkSig.verify(k.said, t, sig!!))
        assertFalse(LinkSig.verify(other.said, t, sig))
        // what is signed cannot be changed: another key press under the same signature
        assertFalse(LinkSig.verify(k.said, t.replace("\"ok\"", "\"back\""), sig))
        // an older device reads it as JSON with one more field
        val m = com.thoxy.teluma.data.Json.parse(sent) as Map<*, *>
        assertEquals("ok", m["k"]); assertTrue(m["sg"] is String)
    }

    @Test fun anUnsignedTextIsLeftAsItCame() {
        val frame = """{"v":2,"from":"tv","t":"st","name":"x"}"""
        assertNull(LinkSig.split(frame).second)
        assertEquals(frame, LinkSig.split(frame).first)
    }

    @Test fun theKeyIsKeptAndReadBack() {
        val k = DeviceKey.create()
        val back = DeviceKey.read(k.write())!!
        assertEquals(k.said, back.said)
        val f = """{"a":1}"""
        val (t, sig) = LinkSig.split(LinkSig.sign(f, back))
        assertTrue(LinkSig.verify(k.said, t, sig!!))
        assertNull(DeviceKey.read("garbage"))
    }

    @Test fun authOfAMessage() {
        val k = DeviceKey.create(); val evil = DeviceKey.create()
        val f = """{"from":"tv","t":"key"}"""
        val (t, sig) = LinkSig.split(LinkSig.sign(f, k))
        val (te, sige) = LinkSig.split(LinkSig.sign(f, evil))
        assertEquals(Auth.SIGNED, LinkRights.authOf(k.said, null, true, verifier(t, sig)))
        // a valid group seal but the wrong device signature: a forged sender
        assertEquals(Auth.FORGED, LinkRights.authOf(k.said, evil.said, true, verifier(te, sige)))
        // no signature where a key is pinned: no downgrade to "an older device"
        assertEquals(Auth.FORGED, LinkRights.authOf(k.said, null, false, verifier(f, null)))
        assertEquals(Auth.UNSIGNED, LinkRights.authOf(null, null, false, verifier(f, null)))
        assertEquals(Auth.NEW_KEY, LinkRights.authOf(null, k.said, true, verifier(t, sig)))
        assertEquals(Auth.UNKNOWN, LinkRights.authOf(null, k.said, true, verifier(te, sige)))
        assertEquals(Auth.UNKNOWN, LinkRights.authOf(null, null, true, verifier(t, sig)))
    }

    // ---- what each message needs

    @Test fun rightPerMessageType() {
        assertEquals(Right.REMOTE, LinkRights.rightFor("key")); assertEquals(Right.REMOTE, LinkRights.rightFor("text"))
        assertEquals(Right.REMOTE, LinkRights.rightFor("cast")); assertEquals(Right.REMOTE, LinkRights.rightFor("be"))
        assertEquals(Right.TAKE, LinkRights.rightFor("take")); assertEquals(Right.TAKE, LinkRights.rightFor("mv"))
        assertEquals(Right.RELAY, LinkRights.rightFor("rq")); assertEquals(Right.RELAY, LinkRights.rightFor("plq"))
        assertEquals(Right.PARTY, LinkRights.rightFor("rq", mapOf("pt" to true))); assertEquals(Right.PARTY, LinkRights.rightFor("pinv"))
        assertEquals(Right.ADMIN, LinkRights.rightFor("adm"))
        // the connection limit is not a right: statuses, goodbyes, ends of relays and answers always pass
        for (t in listOf("st", "bye", "re", "took", "rs", "mvok", "casted", "pls", "rr", "ra", "nr", "ado", "prio")) assertNull(t, LinkRights.rightFor(t))
    }

    @Test fun ordersFollowTheChoices() {
        val r = rights()
        assertTrue(r.seen("tab", "Tablet", "SM-X200", "K", Auth.NEW_KEY))
        // heard, nothing decided: every right is asked
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.REMOTE, Auth.NEW_KEY))
        r.approve("tab", LinkRights.GUEST)
        assertEquals("K", r.keyOf("tab"))
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("tab", Right.PARTY, Auth.SIGNED))
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.REMOTE, Auth.SIGNED))
        assertEquals(LinkRights.Verdict.AUTH, r.permits("tab", Right.PARTY, Auth.FORGED))
        r.set("tab", Right.REMOTE, Choice.ALLOW)
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("tab", Right.REMOTE, Auth.SIGNED))
        r.set("tab", Right.TAKE, Choice.REFUSE)
        assertEquals(LinkRights.Verdict.REFUSE, r.permits("tab", Right.TAKE, Auth.SIGNED))
        r.revoke("tab")
        for (x in Right.entries) assertEquals(LinkRights.Verdict.REFUSE, r.permits("tab", x, Auth.SIGNED))
        // kept
        assertEquals(LinkRights.Verdict.REFUSE, rights().permits("tab", Right.REMOTE, Auth.SIGNED))
    }

    @Test fun presets() {
        assertEquals("aaaak", LinkRights.encode(LinkRights.HOME))
        assertEquals("kkkak", LinkRights.encode(LinkRights.GUEST))
        assertEquals(LinkRights.HOME, LinkRights.decode("aaaak"))
        assertNull(LinkRights.decode("aa"))
    }

    @Test fun aRefusedDeviceIsRefusedEverythingButItsStatusesStillCount() {
        val r = rights()
        r.seen("x", "X", "", "K", Auth.NEW_KEY)
        r.refuse("x")
        assertEquals(LinkRights.Verdict.REFUSE, r.permits("x", Right.PARTY, Auth.SIGNED))
        assertEquals(LinkRights.Request.REFUSED, r.request("x", Right.REMOTE, "r1"))
        // statuses need no right
        assertNull(LinkRights.rightFor("st"))
        assertEquals("rrrrr", r.said()["x"])
    }

    // ---- migration and older devices

    @Test fun knownDevicesBecomeHomeDevicesOnce() {
        val r = rights("")
        assertTrue(r.fresh)
        assertTrue(r.migrate(listOf("tv", "phone")))
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("tv", Right.REMOTE, Auth.UNSIGNED))
        assertEquals(LinkRights.Verdict.ASK, r.permits("tv", Right.ADMIN, Auth.UNSIGNED))
        // not again
        val again = rights()
        assertFalse(again.fresh)
        assertFalse(again.migrate(listOf("tv", "other")))
        assertNull(again.entry("other"))
        // its key is pinned with its first signed status; unsigned orders no longer pass then
        again.seen("tv", "TV", "", "KTV", Auth.NEW_KEY)
        assertEquals("KTV", again.keyOf("tv"))
        assertEquals(LinkRights.Verdict.AUTH, again.permits("tv", Right.REMOTE, Auth.FORGED))
        assertEquals(LinkRights.Verdict.ALLOW, again.permits("tv", Right.REMOTE, Auth.SIGNED))
    }

    @Test fun anOlderDeviceOrdersOnlyOnceApproved() {
        val r = rights()
        r.seen("old", "Old phone", "", null, Auth.UNSIGNED)
        assertEquals(LinkRights.Verdict.AUTH, r.permits("old", Right.REMOTE, Auth.UNSIGNED))
        r.approve("old", LinkRights.HOME)
        assertTrue(r.entry("old")!!.legacy)
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("old", Right.REMOTE, Auth.UNSIGNED))
    }

    @Test fun aNewDeviceSaidByAnUnknownKeyIsNotTaken() {
        val r = rights()
        assertFalse(r.seen("x", "X", "", "K", Auth.FORGED))
        assertNull(r.entry("x"))
    }

    @Test fun approvingADeviceNeverHeardDoesNotLetUnsignedOrdersIn() {
        val r = rights()
        // a request from a device whose status was not heard yet, answered "always"
        r.request("ghost", Right.REMOTE, "r1"); r.answer(LinkRights.keyOf("ghost", Right.REMOTE), Answer.ALWAYS)
        assertEquals(LinkRights.Verdict.AUTH, r.permits("ghost", Right.REMOTE, Auth.UNSIGNED))
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("ghost", Right.REMOTE, Auth.NEW_KEY))
        // its key, once heard, is pinned
        r.seen("ghost", "G", "", "KG", Auth.NEW_KEY)
        assertEquals("KG", r.keyOf("ghost"))
    }

    @Test fun holdsCountWhateverTheRights() {
        // a refused device, an unapproved one, a forged status: the streams they hold still fill the account
        val r = rights(); r.seen("x", "X", "", "K", Auth.NEW_KEY); r.refuse("x")
        val theirs = Slots.Hold("A", "c", "t", id = "player", ts = 10)
        val mine = Slots.Hold("A", "d", "u", id = "player", ts = 20, pending = true)
        assertFalse(Slots.keeps(1, "me", mine, listOf(mine), mapOf("x" to listOf(theirs))))
        assertNull(LinkRights.rightFor("st"))
    }

    // ---- requests on demand

    @Test fun allowOnceThenAskedAgain() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY); r.approve("tab", LinkRights.GUEST)
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.TAKE, "r1"))
        // asked again meanwhile: the same prompt, both answered
        assertEquals(LinkRights.Request.WAITING, r.request("tab", Right.TAKE, "r2"))
        val (p, ok) = r.answer(LinkRights.keyOf("tab", Right.TAKE), Answer.ONCE)!!
        assertTrue(ok); assertEquals(setOf("r1", "r2"), p.rids)
        assertEquals("kokak", r.said()["tab"])
        assertEquals(LinkRights.Verdict.ONCE, r.permits("tab", Right.TAKE, Auth.SIGNED))
        // used up
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.TAKE, Auth.SIGNED))
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.TAKE, "r3"))
    }

    @Test fun aDeviceBelowMayOnlyAskToTakeOver() {
        // a home device (Take over allowed) below this one in the priorities: its take is not followed without a yes here
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY); r.approve("tab", LinkRights.HOME)
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("tab", Right.TAKE, Auth.SIGNED))
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.TAKE, Auth.SIGNED, yieldOnly = true))
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.TAKE, "r1", yieldOnly = true))
        val p = r.pending().single(); assertTrue(p.yieldOnly)
        // "always" to such a request is a yes for this once: the right itself is unchanged, the next take asks again
        r.answer(p.key, Answer.ALWAYS)
        assertEquals(LinkRights.Verdict.ONCE, r.permits("tab", Right.TAKE, Auth.SIGNED, yieldOnly = true))
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.TAKE, Auth.SIGNED, yieldOnly = true))
        assertEquals(Choice.ALLOW, r.entry("tab")!!.choice(Right.TAKE))
        // a refused device stays refused, silently
        r.set("tab", Right.TAKE, Choice.REFUSE)
        assertEquals(LinkRights.Request.REFUSED, r.request("tab", Right.TAKE, "r2", yieldOnly = true))
        assertEquals(LinkRights.Verdict.REFUSE, r.permits("tab", Right.TAKE, Auth.SIGNED, yieldOnly = true))
    }

    @Test fun aRemoteAllowedOnceLastsWhileItIsUsed() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY); r.approve("tab", LinkRights.GUEST)
        r.request("tab", Right.REMOTE, "r1"); r.answer(LinkRights.keyOf("tab", Right.REMOTE), Answer.ONCE)
        repeat(5) { now += 60_000; assertEquals(LinkRights.Verdict.ONCE, r.permits("tab", Right.REMOTE, Auth.SIGNED)) }
        now += LinkRights.ONCE_REMOTE_MS + 1
        assertEquals(LinkRights.Verdict.ASK, r.permits("tab", Right.REMOTE, Auth.SIGNED))
    }

    @Test fun alwaysAllowNoMorePrompts() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY); r.approve("tab", LinkRights.GUEST)
        r.request("tab", Right.REMOTE, "r1"); r.answer(LinkRights.keyOf("tab", Right.REMOTE), Answer.ALWAYS)
        assertEquals(LinkRights.Request.GRANTED, r.request("tab", Right.REMOTE, "r2"))
        assertEquals(LinkRights.Verdict.ALLOW, r.permits("tab", Right.REMOTE, Auth.SIGNED))
        assertTrue(r.pending().isEmpty())
    }

    @Test fun alwaysRefuseIsSilentUntilSetBackToAsk() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY); r.approve("tab", LinkRights.GUEST)
        r.request("tab", Right.RELAY, "r1"); r.answer(LinkRights.keyOf("tab", Right.RELAY), Answer.REFUSE_ALWAYS)
        assertEquals(LinkRights.Request.REFUSED, r.request("tab", Right.RELAY, "r2"))
        assertTrue(r.pending().isEmpty())
        r.set("tab", Right.RELAY, Choice.ASK)
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.RELAY, "r3"))
    }

    @Test fun refusedThisTimeCoolsDown() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY)
        r.request("tab", Right.REMOTE, "r1"); r.answer(LinkRights.keyOf("tab", Right.REMOTE), Answer.REFUSE)
        assertEquals(LinkRights.Request.REFUSED, r.request("tab", Right.REMOTE, "r2"))
        now += LinkRights.COOLDOWN_MS + 1
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.REMOTE, "r3"))
    }

    @Test fun promptsAreRateLimitedPerDevice() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY)
        var shown = 0
        for (i in 0 until 10) {
            val right = Right.entries[i % 4]
            if (r.request("tab", right, "r$i") == LinkRights.Request.PROMPT) shown++
            r.answer(LinkRights.keyOf("tab", right), Answer.REFUSE)
            now += LinkRights.COOLDOWN_MS + 1
        }
        assertEquals(LinkRights.RATE_MAX, shown)
        now += LinkRights.RATE_WINDOW_MS
        assertEquals(LinkRights.Request.PROMPT, r.request("tab", Right.PARTY, "late"))
    }

    @Test fun anUnansweredRequestExpires() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY)
        r.request("tab", Right.REMOTE, "r1")
        assertEquals(1, r.pending().size)
        now += LinkRights.REQUEST_TTL_MS + 1
        assertTrue(r.pending().isEmpty())
        assertNull(r.answer(LinkRights.keyOf("tab", Right.REMOTE), Answer.ALWAYS))
        // the asking device gives up well before
        assertTrue(LinkRights.ASK_WAIT_MS < LinkRights.REQUEST_TTL_MS)
    }

    @Test fun theHistoryIsCapped() {
        val r = rights(); r.seen("tab", "Tab", "", "K", Auth.NEW_KEY)
        repeat(40) { r.set("tab", Right.REMOTE, if (it % 2 == 0) Choice.ALLOW else Choice.ASK) }
        assertEquals(LinkRights.HISTORY, rights().entry("tab")!!.history.size)
    }

    @Test fun whatThisDeviceMayDoElsewhere() {
        assertEquals(Choice.ALLOW, LinkRights.mine(null, Right.ADMIN))
        assertEquals(Choice.ALLOW, LinkRights.mine("kokak", Right.TAKE))
        assertEquals(Choice.ASK, LinkRights.mine("kokak", Right.REMOTE))
        assertEquals(Choice.REFUSE, LinkRights.mine("rrrrr", Right.PARTY))
    }

    // ---- priorities

    private fun signed(v: Long, by: DeviceKey, byId: String, order: List<String>) = Prio(v, byId, order, by.sign(Prio.data(v, byId, order)))
    private fun verify(keys: Map<String, DeviceKey>): (Prio) -> Boolean = { p ->
        val k = keys[p.by]
        k != null && p.sig != null && java.security.Signature.getInstance(DeviceKey.ALG).run {
            initVerify(com.thoxy.teluma.feature.link.JoinKeys.decode(k.public)); update(Prio.data(p.v, p.by, p.order)); verify(p.sig)
        }
    }

    @Test fun priorityOrdersCrossingClaimsAndStreams() {
        // the tablet stamped first, but the TV is above it: the TV's claim stands, the tablet gives way
        val tv = Slots.Hold("A", "c", "x", id = "player", ts = 200, pending = true, rank = 0)
        val tab = Slots.Hold("A", "d", "y", id = "player", ts = 100, pending = true, rank = 1)
        assertTrue(Slots.keeps(1, "tv", tv, listOf(tv), mapOf("tab" to listOf(tab))))
        assertFalse(Slots.keeps(1, "tab", tab, listOf(tab), mapOf("tv" to listOf(tv))))
        // two streams that opened without hearing each other: the one below stops (it self-fences), not the later one
        val tvOn = Slots.Hold("A", "c", "x", id = "player", ts = 200, rank = 0)
        val tabOn = Slots.Hold("A", "d", "y", id = "player", ts = 100, rank = 1)
        assertTrue(Slots.keeps(1, "tv", tvOn, listOf(tvOn), mapOf("tab" to listOf(tabOn))))
        assertFalse(Slots.keeps(1, "tab", tabOn, listOf(tabOn), mapOf("tv" to listOf(tvOn))))
        // a claim above still gives way to a stream that plays: priority takes over, it never opens beside it
        assertFalse(Slots.keeps(1, "tv", tv, listOf(tv), mapOf("tab" to listOf(tabOn))))
        // not both listed: the stamps, as before
        val un = Slots.Hold("A", "d", "y", id = "player", ts = 100, pending = true)
        assertFalse(Slots.keeps(1, "tv", tv, listOf(tv), mapOf("tab" to listOf(un))))
    }

    @Test fun priorityRecordsConverge() {
        val a = DeviceKey.create(); val b = DeviceKey.create()
        val keys = mapOf("a" to a, "b" to b)
        val admin = { _: String, _: String -> true }
        val v1 = signed(1, a, "a", listOf("a", "b"))
        assertTrue(Prio.accepts(null, null, v1, verify(keys), admin))
        // two written at once from v1: every device ends on the same one, whatever order they came in
        val fromA = signed(2, a, "a", listOf("b", "a"))
        val fromB = signed(2, b, "b", listOf("b", "a", "c"))
        fun converge(vararg seq: Prio): Prio? {
            var cur: Prio? = null; var base: Prio? = null
            for (p in seq) if (Prio.accepts(cur, base, p, verify(keys), admin)) { if (cur == null || p.v > cur.v) base = cur; cur = p }
            return cur
        }
        assertEquals(converge(v1, fromA, fromB)?.by, converge(v1, fromB, fromA)?.by)
        assertEquals("b", converge(v1, fromA, fromB)?.by)
        // an older one changes nothing
        assertFalse(Prio.accepts(fromB, v1, v1, verify(keys), admin))
    }

    @Test fun aPriorityRecordMustBeSignedByItsAuthor() {
        val a = DeviceKey.create(); val b = DeviceKey.create()
        val forged = Prio(5, "a", listOf("b", "a"), b.sign(Prio.data(5, "a", listOf("b", "a"))))
        assertFalse(Prio.accepts(null, null, forged, verify(mapOf("a" to a, "b" to b))) { _, _ -> true })
        val unsigned = Prio(5, "a", listOf("b", "a"))
        assertFalse(Prio.accepts(null, null, unsigned, verify(mapOf("a" to a))) { _, _ -> true })
    }

    @Test fun movingADeviceNeedsTheAdminRightOnIt() {
        val a = DeviceKey.create(); val keys = mapOf("a" to a)
        val cur = signed(1, a, "a", listOf("tv", "a", "tab"))
        // a raises itself above the TV: the TV moves, a needs Admin on it
        val up = signed(2, a, "a", listOf("a", "tv", "tab"))
        assertEquals(setOf("tv"), Prio.moved(cur.order, up.order, "a"))
        assertFalse(Prio.accepts(cur, null, up, verify(keys)) { _, x -> x != "tv" })
        assertTrue(Prio.accepts(cur, null, up, verify(keys)) { _, x -> x == "tv" })
        // a device added at the end moves nobody
        val add = signed(2, a, "a", listOf("tv", "a", "tab", "new"))
        assertTrue(Prio.moved(cur.order, add.order, "a").isEmpty())
        assertTrue(Prio.accepts(cur, null, add, verify(keys)) { _, _ -> false })
        assertEquals(listOf("tv", "a", "tab", "new"), Prio.appended(cur, "new"))
        assertNull(Prio.appended(cur, "tab"))
    }

    /** LINK-3: with no list before, whoever writes one puts itself where it likes: it needs Admin on all the others. */
    @Test fun aFirstListNeedsTheAdminRightOnEveryDeviceItNames() {
        val a = DeviceKey.create(); val keys = mapOf("a" to a)
        val first = signed(1, a, "a", listOf("a", "tv", "tab"))
        assertEquals(setOf("tv", "tab"), Prio.moved(null, first.order, "a"))
        assertEquals(setOf("tv", "tab"), Prio.moved(emptyList(), first.order, "a"))
        assertFalse(Prio.accepts(null, null, first, verify(keys)) { _, _ -> false })
        assertFalse(Prio.accepts(null, null, first, verify(keys)) { _, x -> x == "tv" })
        assertTrue(Prio.accepts(null, null, first, verify(keys)) { _, x -> x == "tv" || x == "tab" })
        // the same in two steps, itself alone and then the others "at the end": refused by the device named without its leave
        val alone = signed(1, a, "a", listOf("a"))
        val then = signed(2, a, "a", listOf("a", "tv"))
        assertTrue(Prio.accepts(null, null, alone, "tv", verify(keys)) { _, _ -> false })
        assertFalse(Prio.accepts(alone, null, then, "tv", verify(keys)) { _, _ -> false })
        assertTrue(Prio.accepts(alone, null, then, "tv", verify(keys)) { _, x -> x == "tv" })
    }

    /** The replaced list as it is kept across a restart: a list of the same version is still checked against it. */
    @Test fun theListBeforeIsKeptWhole() {
        val a = DeviceKey.create(); val b = DeviceKey.create(); val keys = mapOf("a" to a, "b" to b)
        val base = signed(1, a, "a", listOf("tv", "a", "b"))
        val kept = Prio.of(com.thoxy.teluma.data.Json.parse(com.thoxy.teluma.data.Json.write(base.toMap()).toString()))!!
        assertEquals(base.order, kept.order); assertEquals(base.v, kept.v); assertTrue(verify(keys)(kept))
        val cur = signed(2, a, "a", listOf("tv", "a", "b", "new"))
        val same = signed(2, b, "b", listOf("tv", "a", "b", "other"))
        // without it, the same list would move every device
        assertTrue(Prio.accepts(cur, kept, same, verify(keys)) { _, _ -> false })
        assertFalse(Prio.accepts(cur, null, same, verify(keys)) { _, _ -> false })
    }

    @Test fun aboveBelowOrNeither() {
        assertEquals(true, Prio.above(0, 1)); assertEquals(false, Prio.above(2, 1))
        assertNull(Prio.above(null, 1)); assertNull(Prio.above(1, 1))
    }
}
