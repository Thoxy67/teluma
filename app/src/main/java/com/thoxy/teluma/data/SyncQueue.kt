package com.thoxy.teluma.data

/**
 * Updates one at a time, the others waiting their turn instead of being refused (an import from a linked device, the
 * assistant, "Update all" while the start-up update runs). A request for what already waits is merged into it
 * ([merge]): one update, every caller told. Thread-safe: the test and the start are one step (two threads never both
 * start one).
 */
class SyncQueue<T>(private val merge: (T, T) -> T) {
    private val waiting = LinkedHashMap<String, T>()
    private var running: String? = null

    /** Offers [item] under [key]; true: nothing runs, the caller starts it now (and calls [done] at its end). */
    @Synchronized fun offer(key: String, item: T): Boolean {
        if (running == null) { running = key; return true }
        waiting[key] = waiting[key]?.let { merge(it, item) } ?: item
        return false
    }

    /** The update that ran is over: the next one to start, null when none waits. */
    @Synchronized fun done(): Pair<String, T>? {
        val e = waiting.entries.firstOrNull() ?: run { running = null; return null }
        waiting.remove(e.key)
        running = e.key
        return e.key to e.value
    }

    /** something runs */
    val busy: Boolean @Synchronized get() = running != null

    /** requests waiting (tests) */
    val queued: Int @Synchronized get() = waiting.size
}
