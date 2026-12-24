package com.thoxy.teluma.feature.link

/**
 * The group's priority list (docs/link.md, "Priorities"): an order of the devices, the first above the others, that
 * decides who gives way at the connection limit. Pure (no Android, no [Link]): the tests drive it.
 *
 * - One record for the whole group: a version, the device that wrote it, the order, and that device's signature
 *   ([DeviceKey]). The highest valid version wins; two of the same version (written at the same time): the one of the
 *   greater author id. Every device says the one it holds in its status (`pr`), so they all come to the same.
 * - A device may write a new one only when it holds the Admin right on every device whose place changes (itself
 *   excepted); devices put at the end of the list move nobody (a device just approved goes there). A first list, or
 *   one received by a device that holds none, moves every device it names (else whoever writes first puts itself
 *   above the others), and a device takes a list that names it for the first time only from an admin of it.
 * - What it decides ([Slots]): a device above another takes its stream over without asking; two claims or streams
 *   that crossed (neither heard the other in time) are sorted by it first, then as before by their stamps. Each hold
 *   carries the place its own device has ([Slots.Hold.rank]), so every device compares the same numbers even while
 *   their lists differ for a moment. It never lets the limit be gone over: it only says who gives way.
 */
class Prio(val v: Long, val by: String, val order: List<String>, val sig: ByteArray? = null) {
    /** the place of [id] (0 first), null: not in the list */
    fun rank(id: String): Int? = order.indexOf(id).takeIf { it >= 0 }

    fun toMap(): Map<String, Any?> = linkedMapOf("v" to v, "by" to by, "o" to order, "sg" to sig?.let { java.util.Base64.getEncoder().encodeToString(it) })

    companion object {
        const val MAX = 64

        /** what the author signs */
        fun data(v: Long, by: String, order: List<String>): ByteArray = "teluma-prio1\n$v\n$by\n${order.joinToString(",")}".toByteArray(Charsets.UTF_8)

        fun of(m: Any?): Prio? {
            val x = m as? Map<*, *> ?: return null
            val v = (x["v"] as? Number)?.toLong() ?: return null
            val by = x["by"] as? String ?: return null
            val order = (x["o"] as? List<*>)?.take(MAX)?.mapNotNull { it as? String }?.distinct() ?: return null
            val sig = (x["sg"] as? String)?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
            return Prio(v, by, order, sig)
        }

        /** [a] wins over [b]: a higher version, or the same written by a greater id */
        fun newer(a: Prio, b: Prio?): Boolean = b == null || a.v > b.v || a.v == b.v && a.by > b.by

        /**
         * The devices whose place changes from [old] to [new] (their index differs, or they left the list), [author]
         * excepted: a device added at the end moves nobody. No list before ([old] null or empty): all those of the new one.
         */
        fun moved(old: List<String>?, new: List<String>, author: String): Set<String> =
            if (old.isNullOrEmpty()) new.filter { it != author }.toSet()
            else old.withIndex().filter { (i, id) -> id != author && new.indexOf(id) != i }.map { it.value }.toSet()

        /**
         * Whether [cand] replaces [cur] ([base]: the record [cur] replaced, against which a record of [cur]'s own
         * version is checked: two written at once from the same one): newer, signed by its author ([verify]), and
         * written by a device holding the Admin right on each device it moves ([admin]: author, device), and on [me],
         * the device that decides, when the list gives it its first place (written in two steps, "itself alone" then
         * "itself, then the others at the end", a list would else put its author above them).
         */
        fun accepts(cur: Prio?, base: Prio?, cand: Prio, me: String?, verify: (Prio) -> Boolean, admin: (String, String) -> Boolean): Boolean {
            if (!newer(cand, cur)) return false
            if (cand.order.size > MAX || cand.order.toSet().size != cand.order.size) return false
            if (!verify(cand)) return false
            val from = (if (cur != null && cand.v == cur.v) base else cur)?.order
            if (me != null && me != cand.by && me in cand.order && me !in from.orEmpty() && !admin(cand.by, me)) return false
            return moved(from, cand.order, cand.by).all { admin(cand.by, it) }
        }

        fun accepts(cur: Prio?, base: Prio?, cand: Prio, verify: (Prio) -> Boolean, admin: (String, String) -> Boolean): Boolean =
            accepts(cur, base, cand, null, verify, admin)

        /** [cur]'s order with [id] at the end (a device just approved), or null when it is in it already */
        fun appended(cur: Prio?, id: String): List<String>? {
            val o = cur?.order.orEmpty()
            return if (id in o) null else o + id
        }

        /**
         * How a device of place [mine] stands against one of place [theirs] for taking a stream: above (takes it over
         * without asking), below (may only ask), or neither (not both in the list: the rights decide).
         */
        fun above(mine: Int?, theirs: Int?): Boolean? = if (mine == null || theirs == null || mine == theirs) null else mine < theirs
    }
}
