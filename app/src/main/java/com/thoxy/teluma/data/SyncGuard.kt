package com.thoxy.teluma.data

/** What an update may replace of what is kept. */
object SyncGuard {
    /**
     * Whether a finished download may replace the list kept: [fresh] items now, [old] before. An answer that brings
     * nothing where there was something (a provider hiccup, an error page, a suspended account) does not wipe the
     * list: the old one stays and the update reports an error, as the reference does.
     */
    fun mayReplace(fresh: Int, old: Int): Boolean = fresh > 0 || old == 0
}
