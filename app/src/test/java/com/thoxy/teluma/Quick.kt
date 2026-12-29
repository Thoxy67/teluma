package com.thoxy.teluma

import org.junit.Assert.assertTrue

/** Work that has to stay quick, measured so that a machine busy with something else (a release built beside the tests) does not fail it. */
object Quick {
    /**
     * [work] takes less than [ms] of this thread's processor time, in the best of five tries: neither what other programs
     * take nor code not compiled yet counts; work that grew out of proportion fails them all.
     */
    fun under(ms: Long, work: () -> Unit) {
        var best = Long.MAX_VALUE
        for (i in 1..5) { val t = cpu(); work(); best = minOf(best, (cpu() - t) / 1_000_000); if (best < ms) return }
        assertTrue("$best ms at best, not $ms", false)
    }

    // (java.lang.management is not among Android's classes, which the tests are compiled against)
    private val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val time = Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime")
    private fun cpu() = (time.invoke(bean) as Long).also { check(it >= 0) { "no processor time here" } }
}
