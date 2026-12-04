package com.thoxy.teluma

import com.thoxy.teluma.feature.UpdateFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateFeedTest {
    private val base = "https://git.thoxy.xyz/thoxy/teluma/releases/download"

    private fun asset(tag: String, name: String, url: String = "$base/$tag/$name") =
        """{"id":1,"name":"$name","size":100,"browser_download_url":"$url"}"""

    private fun release(tag: String, assets: List<String>, draft: Boolean = false, pre: Boolean = false) =
        """{"id":7,"tag_name":"$tag","draft":$draft,"prerelease":$pre,"assets":[${assets.joinToString(",")}]}"""

    private fun full(name: String) = release("v$name", listOf("arm64", "armv7", "x86_64", "x86").map {
        asset("v$name", "Teluma-$name-$it.apk")
    } + asset("v$name", "SHA256SUMS.txt"))

    @Test fun assetNames() {
        assertEquals("1.0" to "arm64-v8a", UpdateFeed.asset("Teluma-1.0-arm64.apk"))
        assertEquals("1.2.3" to "armeabi-v7a", UpdateFeed.asset("Teluma-1.2.3-armv7.apk"))
        assertEquals("1.2.3" to "x86_64", UpdateFeed.asset("Teluma-1.2.3-x86_64.apk"))
        assertEquals("2.0" to "x86", UpdateFeed.asset("Teluma-2.0-x86.apk"))
        assertNull(UpdateFeed.asset("Teluma-1.0-mips.apk"))
        assertNull(UpdateFeed.asset("Teluma-1.0.apk"))
        assertNull(UpdateFeed.asset("teluma-1.0-1-arm64-v8a.apk"))
        assertNull(UpdateFeed.asset("Teluma-1.0-arm64.apk.txt"))
    }

    @Test fun versionOrder() {
        assertTrue(UpdateFeed.compare("1.10", "1.9") > 0)
        assertTrue(UpdateFeed.compare("1.2", "1.2.1") < 0)
        assertEquals(0, UpdateFeed.compare("1.2", "1.2.0"))
        // the 1.0 release, then the major.minor.fixes ones
        assertTrue(UpdateFeed.compare("1.1.0", "1.0") > 0)
        assertTrue(UpdateFeed.compare("1.0.1", "1.0") > 0)
        assertTrue(UpdateFeed.compare("2.0", "1.99.9") > 0)
    }

    @Test fun newestReleaseAndDeviceAbi() {
        val json = "[" + full("1.2") + "," + full("1.1") + "]"
        val r = UpdateFeed.pick(json, listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!
        assertEquals("1.2", r.name)
        assertEquals("arm64-v8a", r.abi)
        assertEquals("Teluma-1.2-arm64.apk", r.asset)
        assertEquals("$base/v1.2/Teluma-1.2-arm64.apk", r.apkUrl)
        assertEquals("$base/v1.2/SHA256SUMS.txt", r.sumsUrl)
        // a 32-bit ARM box, and the emulator
        assertEquals("armeabi-v7a", UpdateFeed.pick(json, listOf("armeabi-v7a", "armeabi"))!!.abi)
        assertEquals("x86_64", UpdateFeed.pick(json, listOf("x86_64", "x86", "arm64-v8a"))!!.abi)
        assertEquals("x86", UpdateFeed.pick(json, listOf("x86"))!!.abi)
        assertNull(UpdateFeed.pick(json, listOf("mips")))
    }

    @Test fun orderOfTheFeedDoesNotMatter() {
        assertEquals("1.10", UpdateFeed.pick("[" + full("1.9") + "," + full("1.10") + "]", listOf("arm64-v8a"))!!.name)
    }

    @Test fun skipsDraftsPrereleasesAndIncompleteReleases() {
        val draft = release("v2.0", listOf(asset("v2.0", "Teluma-2.0-arm64.apk"), asset("v2.0", "SHA256SUMS.txt")), draft = true)
        val pre = release("v1.9", listOf(asset("v1.9", "Teluma-1.9-arm64.apk"), asset("v1.9", "SHA256SUMS.txt")), pre = true)
        val noSums = release("v1.8", listOf(asset("v1.8", "Teluma-1.8-arm64.apk")))
        val noAbi = release("v1.7", listOf(asset("v1.7", "Teluma-1.7-x86.apk"), asset("v1.7", "SHA256SUMS.txt")))
        val http = release("v1.6", listOf(asset("v1.6", "Teluma-1.6-arm64.apk", "http://x/a.apk"), asset("v1.6", "SHA256SUMS.txt")))
        val json = "[$draft,$pre,$noSums,$noAbi,$http," + full("1.0") + "]"
        assertEquals("1.0", UpdateFeed.pick(json, listOf("arm64-v8a"))!!.name)
        assertNull(UpdateFeed.pick("[]", listOf("arm64-v8a")))
    }

    @Test fun releaseSurvivesPrefs() {
        val r = UpdateFeed.pick("[" + full("1.2") + "]", listOf("x86_64"))!!
        val back = UpdateFeed.Release.decode(r.encode())!!
        assertEquals(r.encode(), back.encode())
        assertNull(UpdateFeed.Release.decode(""))
        assertNull(UpdateFeed.Release.decode("1.2\nx86\na\nb\nc"))
    }

    @Test fun checksums() {
        val a = "a".repeat(64)
        val b = "B".repeat(64)
        val sums = "$a  Teluma-1.2-arm64.apk\n$b  Teluma-1.2-x86.apk\n"
        assertEquals(a, UpdateFeed.sumFor(sums, "Teluma-1.2-arm64.apk"))
        assertEquals("b".repeat(64), UpdateFeed.sumFor(sums, "Teluma-1.2-x86.apk"))
        assertEquals(a, UpdateFeed.sumFor("$a *Teluma-1.2-arm64.apk", "Teluma-1.2-arm64.apk"))
        assertNull(UpdateFeed.sumFor(sums, "Teluma-1.2-x86_64.apk"))
        assertNull(UpdateFeed.sumFor("abc  Teluma-1.2-x86.apk", "Teluma-1.2-x86.apk"))
    }

    @Test fun sha256OfAFile() {
        val f = File.createTempFile("upd", ".bin")
        try {
            f.writeText("abc")
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UpdateFeed.sha256(f))
        } finally { f.delete() }
    }
}
