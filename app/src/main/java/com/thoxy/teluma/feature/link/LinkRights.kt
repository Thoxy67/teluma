package com.thoxy.teluma.feature.link

import com.thoxy.teluma.data.Json

/**
 * What the other devices of the group may do with this one (docs/link.md, "Rights"). Each device decides for itself:
 * no device of the group is the admin of the others.
 *
 * Pure (no Android, no [Link]): the stored decisions, the signature policy and the requests asked on demand, so the
 * tests drive them with their own clocks.
 *
 * - A device is PENDING (heard, nothing decided: every right Ask), APPROVED, or REFUSED (every right Refuse, its
 *   requests refused silently). Its statuses and the streams they hold always count, whatever it is: the connection
 *   limit is not a right.
 * - Each right is Allow, Ask (a request shows a prompt here: Refuse, Always refuse, Allow once, Always allow) or Refuse.
 * - A device's key ([DeviceKey]) is pinned when it is approved (or, for a device approved before keys existed, on its
 *   first signed status): from then on what it sends must carry its signature.
 */
enum class Right(val code: String) {
    REMOTE("rm"), TAKE("tk"), RELAY("rl"), PARTY("pt"), ADMIN("ad");
    companion object { fun of(code: Any?): Right? = entries.firstOrNull { it.code == code } }
}

enum class Choice(val c: Char) {
    ALLOW('a'), ASK('k'), REFUSE('r');
    companion object { fun of(c: Char): Choice? = entries.firstOrNull { it.c == c } }
}

/** what the user of this device answers to a request */
enum class Answer(val code: String) {
    REFUSE("r"), REFUSE_ALWAYS("R"), ONCE("o"), ALWAYS("a");
    companion object { fun of(code: Any?): Answer? = entries.firstOrNull { it.code == code } }
}

/** how far a message is known to come from the device it names ([LinkRights.authOf]) */
enum class Auth {
    /** signed with the key pinned for that device */
    SIGNED,
    /** signed with the key its status says, none pinned yet */
    NEW_KEY,
    /** no signature, no key pinned: a device of a version without keys */
    UNSIGNED,
    /** signed by a key that device never said: its status is asked for */
    UNKNOWN,
    /** a key is pinned and the signature is missing or wrong: someone else's */
    FORGED,
}

class LinkRights(
    private val load: () -> String,
    private val save: (String) -> Unit,
    /** monotonic ms (once grants, prompts, cool-downs) */
    private val mono: () -> Long = { LinkClock.now() },
    /** the date (the history) */
    private val wall: () -> Long = { LinkClock.wall() },
) {
    enum class State(val code: String) {
        PENDING("p"), APPROVED("a"), REFUSED("r");
        companion object { fun of(c: Any?) = entries.firstOrNull { it.code == c } ?: PENDING }
    }

    /** a decision, for the history (date, right or null for the device itself, what was decided) */
    class Event(val at: Long, val right: Right?, val what: String)

    class Entry(val id: String) {
        var name = ""
        var model = ""
        /** the name the user gave it here (empty: its own) */
        var alias = ""
        /** the pinned key (base64 of the P-256 point), null: none yet */
        var key: String? = null
        var state = State.PENDING
        /** approved without a key (a device approved before keys, or of an older version): unsigned orders count until a key is pinned */
        var legacy = false
        /** the key its last status said (not pinned: what an approval pins) */
        var said: String? = null
        /** a status of it came without a key (a version without keys): only then may it be approved without one */
        var unsigned = false
        /** approved with no key pinned: unsigned orders count only for a device known to have none */
        internal fun settle() { legacy = key == null && unsigned }
        val rights = java.util.EnumMap<Right, Choice>(Right::class.java).apply { Right.entries.forEach { put(it, Choice.ASK) } }
        val history = ArrayList<Event>()
        fun choice(r: Right): Choice = if (state == State.REFUSED) Choice.REFUSE else rights[r] ?: Choice.ASK
    }

    /** a request waiting for the user of this device */
    class Pending(val id: String, val right: Right, val since: Long, val until: Long,
                  /** a device below this one in the priorities asks to take its stream over: always asked, a yes is for once */
                  val yieldOnly: Boolean = false) {
        val key get() = keyOf(id, right)
        /** the answers that wait for it (the request ids of the asking device) */
        val rids = LinkedHashSet<String>()
    }

    /** What a request gets at once. */
    enum class Request { GRANTED, REFUSED, PROMPT, WAITING }

    /** What an order gets. */
    enum class Verdict(val ok: Boolean) { ALLOW(true), ONCE(true), ASK(false), REFUSE(false), AUTH(false) }

    private val entries = LinkedHashMap<String, Entry>()
    private val once = HashMap<String, Long>()
    private val pendings = LinkedHashMap<String, Pending>()
    private val cooldown = HashMap<String, Long>()
    private val prompts = HashMap<String, ArrayDeque<Long>>()
    /** the store was empty (never written): [migrate] fills it */
    var fresh = false; private set

    init { read() }

    // ---- the store

    @Synchronized private fun read() {
        val text = load()
        if (text.isBlank()) { fresh = true; return }
        val root = runCatching { Json.parse(text) as? Map<*, *> }.getOrNull() ?: return
        for ((id, v) in root) {
            val m = v as? Map<*, *> ?: continue
            val e = Entry(id as? String ?: continue)
            e.name = (m["n"] as? String).orEmpty(); e.model = (m["m"] as? String).orEmpty(); e.alias = (m["al"] as? String).orEmpty()
            e.key = m["k"] as? String; e.said = m["sk"] as? String
            e.state = State.of(m["s"]); e.legacy = m["l"] == true; e.unsigned = m["u"] == true
            decode(m["r"] as? String)?.let { e.rights.putAll(it) }
            (m["h"] as? List<*>)?.forEach { h -> (h as? List<*>)?.takeIf { it.size >= 3 }?.let {
                e.history += Event((it[0] as? Number)?.toLong() ?: 0L, Right.of(it[1]), it[2] as? String ?: "")
            } }
            entries[e.id] = e
        }
    }

    @Synchronized private fun write() {
        fresh = false
        val root = LinkedHashMap<String, Any?>()
        for (e in entries.values) root[e.id] = linkedMapOf("n" to e.name, "m" to e.model, "al" to e.alias.ifEmpty { null }, "k" to e.key, "sk" to e.said, "s" to e.state.code,
            "l" to e.legacy, "u" to e.unsigned, "r" to encode(e.rights), "h" to e.history.map { listOf(it.at, it.right?.code, it.what) })
        save(Json.write(root).toString())
    }

    /**
     * The first start of a version with rights: the devices this one already knew ([known]) keep working as home
     * devices, their keys pinned when they first say one. True when there were any (the user is told once).
     */
    @Synchronized fun migrate(known: Collection<String>): Boolean {
        if (!fresh) return false
        for (id in known) entries.getOrPut(id) { Entry(id) }.apply {
            state = State.APPROVED; legacy = true; unsigned = true; rights.putAll(HOME); history += Event(wall(), null, "migrated")
        }
        write()
        return known.isNotEmpty()
    }

    @Synchronized fun entry(id: String): Entry? = entries[id]
    @Synchronized fun all(): List<Entry> = entries.values.toList()
    @Synchronized fun keyOf(id: String): String? = entries[id]?.key

    // ---- what the devices say of themselves

    /**
     * A status of [id] (not forged): its name, model and key. True when this device is new here (a request to approve
     * it is to be shown). A device approved without a key gets the one its signed status says pinned.
     */
    @Synchronized fun seen(id: String, name: String, model: String, key: String?, auth: Auth): Boolean {
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) return false
        var e = entries[id]
        val new = e == null
        if (e == null) { e = Entry(id); e.history += Event(wall(), null, "heard"); entries[id] = e; trim() }
        var dirty = new
        if (name.isNotEmpty() && e.name != name) { e.name = name.take(40); dirty = true }
        if (model.isNotEmpty() && e.model != model) { e.model = model.take(40); dirty = true }
        if (key != null && auth == Auth.NEW_KEY && e.said != key) { e.said = key; dirty = true }
        if (auth == Auth.UNSIGNED && !e.unsigned) { e.unsigned = true; dirty = true }
        // decided about before its key was heard (approved before keys existed, of an older version, refused): pinned now
        if (key != null && auth == Auth.NEW_KEY && e.key == null && e.state != State.PENDING) {
            e.key = key; e.legacy = false; e.history += Event(wall(), null, "key"); dirty = true
        }
        if (dirty) write()
        return new
    }

    private fun trim() { while (entries.size > 64) entries.remove(entries.keys.firstOrNull { entries[it]?.state == State.PENDING } ?: entries.keys.first()) }

    // ---- the user's decisions

    /** [id] approved with [rights] (a preset, or chosen one by one); its key ([key], else the one it said) pinned. */
    @Synchronized fun approve(id: String, rights: Map<Right, Choice>, key: String? = null) {
        val e = entries.getOrPut(id) { Entry(id) }
        e.state = State.APPROVED
        e.rights.putAll(rights)
        e.key = key ?: e.key ?: e.said
        e.settle()
        Right.entries.forEach { if (e.rights[it] != Choice.ALLOW) once.remove(keyOf(id, it)) }
        e.history += Event(wall(), null, "approved:" + encode(e.rights)); cap(e)
        dropPendings(id)
        write()
    }

    /** [id] refused: every right Refuse, its requests refused without a word. */
    @Synchronized fun refuse(id: String) {
        val e = entries.getOrPut(id) { Entry(id) }
        e.state = State.REFUSED
        Right.entries.forEach { e.rights[it] = Choice.REFUSE; once.remove(keyOf(id, it)) }
        e.key = e.key ?: e.said
        e.history += Event(wall(), null, "refused"); cap(e)
        dropPendings(id)
        write()
    }

    /** One right of [id]: Allow, Ask, Refuse (a refused device set to anything but Refuse is approved again). */
    @Synchronized fun set(id: String, right: Right, choice: Choice) {
        val e = entries.getOrPut(id) { Entry(id) }
        if (e.state != State.APPROVED) { e.state = State.APPROVED; e.key = e.key ?: e.said; e.settle()
            if (e.rights.values.all { it == Choice.REFUSE }) Right.entries.forEach { e.rights[it] = Choice.ASK } }
        e.rights[right] = choice
        if (choice != Choice.ALLOW) once.remove(keyOf(id, right))
        if (choice == Choice.ASK) cooldown.remove(keyOf(id, right))
        e.history += Event(wall(), right, "set:" + choice.c); cap(e)
        if (choice != Choice.ASK) pendings.remove(keyOf(id, right))
        write()
    }

    /** "Revoke all rights": every right Refuse (still a device of the group: its streams count). */
    @Synchronized fun revoke(id: String) {
        val e = entries[id] ?: return
        Right.entries.forEach { e.rights[it] = Choice.REFUSE; once.remove(keyOf(id, it)) }
        e.history += Event(wall(), null, "revoked"); cap(e)
        dropPendings(id)
        write()
    }

    /** [id] was approved as a device of the home: every right of [HOME] allowed, or it is an admin */
    @Synchronized fun atHome(id: String): Boolean = entries[id]?.let { e -> e.state == State.APPROVED &&
        (e.choice(Right.ADMIN) == Choice.ALLOW || HOME.all { (r, c) -> c != Choice.ALLOW || e.choice(r) == Choice.ALLOW }) } == true

    /** The name [id] goes by here (empty: its own). */
    @Synchronized fun rename(id: String, alias: String) {
        val e = entries[id] ?: return
        e.alias = alias.trim().take(40)
        write()
    }

    /** Forgotten: heard again, it is a new device (asked about again). */
    @Synchronized fun forget(id: String) {
        if (entries.remove(id) == null) return
        Right.entries.forEach { once.remove(keyOf(id, it)) }
        dropPendings(id)
        write()
    }

    /** Leaving the group: nothing of its devices is kept. */
    @Synchronized fun clear() { entries.clear(); once.clear(); pendings.clear(); cooldown.clear(); prompts.clear(); write() }

    private fun dropPendings(id: String) { pendings.values.removeAll { it.id == id } }
    private fun cap(e: Entry) { while (e.history.size > HISTORY) e.history.removeAt(0) }

    // ---- orders

    /**
     * May [id] do what needs [right] now (its message's [auth] known)? An allowance given once is used up here (a
     * remote's goes on while it is used).
     */
    @Synchronized fun permits(id: String, right: Right, auth: Auth, yieldOnly: Boolean = false): Verdict {
        if (auth == Auth.FORGED || auth == Auth.UNKNOWN) return Verdict.AUTH
        val e = entries[id] ?: return Verdict.ASK
        // a device without keys: only once the user approved it as such
        if (auth == Auth.UNSIGNED && !(e.legacy && e.state == State.APPROVED)) return Verdict.AUTH
        return when (e.choice(right)) {
            // a device below this one in the priorities: Allow counts as Ask (only a yes given here, for once)
            Choice.ALLOW -> if (!yieldOnly) Verdict.ALLOW else if (useOnce(id, right)) Verdict.ONCE else Verdict.ASK
            Choice.REFUSE -> Verdict.REFUSE
            Choice.ASK -> if (useOnce(id, right)) Verdict.ONCE else Verdict.ASK
        }
    }

    /** an allowance given once for [right] to [id] is still there ([permits] would use it) */
    @Synchronized fun hasOnce(id: String, right: Right): Boolean = once[keyOf(id, right)]?.let { it > mono() } == true

    private fun useOnce(id: String, right: Right): Boolean {
        val k = keyOf(id, right)
        val until = once[k] ?: return false
        if (until <= mono()) { once.remove(k); return false }
        // a remote: the allowance lasts while it is used; anything else: one order
        if (right == Right.REMOTE) once[k] = mono() + ONCE_REMOTE_MS else once.remove(k)
        return true
    }

    // ---- requests asked on demand

    /**
     * [id] asks for [right] (its request [rid]): what it gets at once, or a prompt here. [yieldOnly]: a device below this
     * one in the priorities asking to take its stream over: asked even when Take over is allowed (refused when refused).
     */
    @Synchronized fun request(id: String, right: Right, rid: String?, yieldOnly: Boolean = false): Request {
        expire()
        val e = entries[id]
        when (e?.choice(right) ?: Choice.ASK) {
            Choice.ALLOW -> if (!yieldOnly) return Request.GRANTED
            Choice.REFUSE -> return Request.REFUSED
            Choice.ASK -> {}
        }
        if (hasOnce(id, right)) return Request.GRANTED
        val k = keyOf(id, right)
        pendings[k]?.let { p -> rid?.let { p.rids += it }; return Request.WAITING }
        val now = mono()
        if ((cooldown[k] ?: 0L) > now) return Request.REFUSED
        val q = prompts.getOrPut(id) { ArrayDeque() }
        while (q.isNotEmpty() && now - q.first() > RATE_WINDOW_MS) q.removeFirst()
        if (q.size >= RATE_MAX) return Request.REFUSED
        q.addLast(now)
        pendings[k] = Pending(id, right, now, now + REQUEST_TTL_MS, yieldOnly).also { p -> rid?.let { p.rids += it } }
        return Request.PROMPT
    }

    /** The requests waiting for the user here (the expired ones gone). */
    @Synchronized fun pending(): List<Pending> { expire(); return pendings.values.toList() }

    /** Answers the request [key] ([Pending.key]): the request ids to answer, and whether it is granted (null: no such request). */
    @Synchronized fun answer(key: String, a: Answer): Pair<Pending, Boolean>? {
        expire()
        val p = pendings.remove(key) ?: return null
        val k = keyOf(p.id, p.right)
        val e = entries.getOrPut(p.id) { Entry(p.id) }
        if (a == Answer.REFUSE) cooldown[k] = mono() + COOLDOWN_MS
        when {
            // a device below this one in the priorities taking its stream over: a yes is for this once, whatever was answered
            p.yieldOnly && (a == Answer.ONCE || a == Answer.ALWAYS) -> once[k] = mono() + ONCE_MS
            a == Answer.ONCE -> once[k] = mono() + (if (p.right == Right.REMOTE) ONCE_REMOTE_MS else ONCE_MS)
            a == Answer.REFUSE_ALWAYS || a == Answer.ALWAYS -> {
                if (e.state == State.PENDING) { e.state = State.APPROVED; e.key = e.key ?: e.said; e.settle() }
                e.rights[p.right] = if (a == Answer.ALWAYS) Choice.ALLOW else Choice.REFUSE
            }
        }
        e.history += Event(wall(), p.right, "ans:" + a.code); cap(e)
        write()
        return p to (a == Answer.ONCE || a == Answer.ALWAYS)
    }

    private fun expire() { val now = mono(); pendings.values.removeAll { it.until <= now } }

    // ---- what goes in this device's status

    /** `rg`: for each device, its rights here, one letter each ([Choice.c]; `o`: Ask, with an allowance given once now) */
    @Synchronized fun said(): Map<String, String> = entries.values.associate { e ->
        e.id to Right.entries.map { r -> e.choice(r).let { c -> if (c == Choice.ASK && hasOnce(e.id, r)) 'o' else c.c } }.joinToString("")
    }

    companion object {
        /** the history kept per device */
        const val HISTORY = 12
        /** an allowance given once, for one order */
        const val ONCE_MS = 10 * 60_000L
        /** a remote allowed once: until it has not been used for this long */
        const val ONCE_REMOTE_MS = 5 * 60_000L
        /** a request shown here (a prompt, a notification) is answered within this */
        const val REQUEST_TTL_MS = 5 * 60_000L
        /** the asking device waits this long for the answer (then: refused) */
        const val ASK_WAIT_MS = 30_000L
        /** after "Refuse", the same request is refused without a prompt this long */
        const val COOLDOWN_MS = 60_000L
        /** at most this many prompts per device in [RATE_WINDOW_MS] */
        const val RATE_MAX = 4
        const val RATE_WINDOW_MS = 10 * 60_000L

        fun keyOf(id: String, right: Right) = "$id/${right.code}"

        val HOME: Map<Right, Choice> = Right.entries.associateWith { if (it == Right.ADMIN) Choice.ASK else Choice.ALLOW }
        val GUEST: Map<Right, Choice> = Right.entries.associateWith { if (it == Right.PARTY) Choice.ALLOW else Choice.ASK }

        /** the rights as letters, in [Right] order */
        fun encode(m: Map<Right, Choice>): String = Right.entries.map { (m[it] ?: Choice.ASK).c }.joinToString("")
        fun decode(s: String?): Map<Right, Choice>? {
            if (s == null || s.length < Right.entries.size) return null
            return Right.entries.mapIndexedNotNull { i, r -> Choice.of(s[i])?.let { r to it } }.toMap().takeIf { it.size == Right.entries.size }
        }

        /**
         * What a message of type [t] needs; null: nothing (statuses, goodbyes, the end of a relay, the answers to this
         * device's own questions, requests for a right). Unknown types need nothing: nothing handles them.
         */
        fun rightFor(t: Any?, m: Map<*, *> = emptyMap<String, Any>()): Right? = when (t) {
            "key", "text", "cast", "be" -> Right.REMOTE
            "take", "mv" -> Right.TAKE
            "rq" -> if (m["pt"] == true) Right.PARTY else Right.RELAY
            "plq" -> Right.RELAY
            "pinv" -> Right.PARTY
            "adm" -> Right.ADMIN
            else -> null
        }

        /**
         * How far a message is that of its device: [pinned] the key pinned for it, [said] the key it says (its status's,
         * or the last one heard), [signed] whether it carries a signature, [verify] checks it against a key.
         */
        fun authOf(pinned: String?, said: String?, signed: Boolean, verify: (String) -> Boolean): Auth = when {
            pinned != null -> if (signed && verify(pinned)) Auth.SIGNED else Auth.FORGED
            !signed -> Auth.UNSIGNED
            said != null -> if (verify(said)) Auth.NEW_KEY else Auth.UNKNOWN
            else -> Auth.UNKNOWN
        }

        /**
         * What this device may do on another, as that one's status said it (`rg`, this device's letters): null (a
         * device of a version without rights) is everything; `o` is Allow for now.
         */
        fun mine(letters: String?, right: Right): Choice {
            if (letters == null) return Choice.ALLOW
            val c = letters.getOrNull(right.ordinal) ?: return Choice.ASK
            return if (c == 'o') Choice.ALLOW else Choice.of(c) ?: Choice.ASK
        }
    }
}
