package com.thoxy.teluma

import com.thoxy.teluma.util.DiskLru
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiskLruTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(dir: File, name: String, bytes: Int, usedAt: Long) =
        File(dir, name).apply { writeBytes(ByteArray(bytes)); setLastModified(usedAt) }

    @Test fun sizeCountsEveryFile() {
        val d = tmp.newFolder()
        file(d, "a", 100, 1_000_000); file(d, "b", 250, 2_000_000)
        assertEquals(350L, DiskLru(d).size())
    }

    @Test fun nothingGoesUnderTheLimit() {
        val d = tmp.newFolder()
        file(d, "a", 100, 1_000_000); file(d, "b", 100, 2_000_000)
        assertEquals(0L, DiskLru(d).trim(200))
        assertEquals(200L, DiskLru(d).size())
    }

    @Test fun leastRecentlyUsedGoFirstDownToTheTarget() {
        val d = tmp.newFolder()
        val old = file(d, "old", 100, 1_000_000)
        val mid = file(d, "mid", 100, 2_000_000)
        val new = file(d, "new", 100, 3_000_000)
        val lru = DiskLru(d)
        lru.touch(old) // used now: newest of all
        assertEquals(200L, lru.trim(max = 250, target = 150))
        assertTrue(old.exists())
        assertFalse(mid.exists())
        assertFalse(new.exists())
        assertEquals(100L, lru.size())
    }

    @Test fun onlyStaleHalfDownloadsAreCleaned() {
        val d = tmp.newFolder()
        val stale = file(d, "x.tmp", 10, System.currentTimeMillis() - 120_000)
        val fresh = file(d, "y.tmp", 10, System.currentTimeMillis())
        val done = file(d, "z", 10, System.currentTimeMillis() - 120_000)
        assertEquals(1, DiskLru(d).cleanTemp(60_000))
        assertFalse(stale.exists()); assertTrue(fresh.exists()); assertTrue(done.exists())
    }

    @Test fun clearReturnsTheBytesFreed() {
        val d = tmp.newFolder()
        file(d, "a", 30, 1_000_000); file(d, "b", 70, 1_000_000)
        assertEquals(100L, DiskLru(d).clear())
        assertEquals(0L, DiskLru(d).size())
    }
}
