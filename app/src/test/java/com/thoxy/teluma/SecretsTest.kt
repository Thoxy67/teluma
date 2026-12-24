package com.thoxy.teluma

import com.thoxy.teluma.data.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The device's secrets (IMP-12): moved once, never lost, whatever the Keystore does. */
class SecretsTest {
    private class Mem(var broken: Boolean = false) : SecretStore.Kv {
        val m = HashMap<String, String>()
        override fun get(k: String) = m[k]
        override fun put(k: String, v: String?): Boolean { if (broken) return false; if (v == null) m.remove(k) else m[k] = v; return true }
    }

    /** a Keystore: what one key sealed, another does not open */
    private class Box(val key: Int) : SecretStore.Box {
        override fun seal(v: ByteArray) = byteArrayOf(key.toByte()) + v.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun open(v: ByteArray): ByteArray { check(v[0] == key.toByte()) { "another key" }; return v.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray() }
    }

    private val file = Mem(); private val old = Mem(); private val rescue = Mem()
    private fun store(box: () -> SecretStore.Box = { Box(1) }) = SecretStore(file, old, rescue, box)

    @Test fun whatWasAmongTheSettingsMovesOnce() {
        old.m["link_code"] = "K7QM2XVD9RTA"; old.m["link_dk"] = "private:public"
        val s = store()
        assertTrue(s.has("link_code"))
        assertEquals("K7QM2XVD9RTA", s.text("link_code"))
        assertEquals("private:public", s.text("link_dk"))
        assertTrue("no copy left in clear among the settings", old.m.isEmpty())
        assertFalse(file.m.values.any { "K7QM" in it || "private" in it })
        // the next start
        assertEquals("K7QM2XVD9RTA", store().text("link_code"))
        assertEquals("private:public", store().text("link_dk"))
        assertEquals("", store().text("link_iroh"))
    }

    @Test fun withoutAKeystoreTheSecretsAreKeptAsTheyWere() {
        old.m["link_code"] = "K7QM2XVD9RTA"
        val none = { error("no keystore") }
        assertEquals("K7QM2XVD9RTA", store(none).text("link_code"))
        assertEquals("K7QM2XVD9RTA", store(none).text("link_code"))
        // and one that seals what it cannot open again is not trusted with anything
        val liar = object : SecretStore.Box { override fun seal(v: ByteArray) = v; override fun open(v: ByteArray): ByteArray = error("lost") }
        store { liar }.setText("link_dk", "abc")
        assertEquals("abc", store { liar }.text("link_dk"))
    }

    @Test fun aKeystoreThatLostItsKeysDoesNotLoseTheGroup() {
        store().setText("link_code", "K7QM2XVD9RTA"); store().setText("link_dk", "private:public")
        assertEquals("K7QM2XVD9RTA", store { Box(2) }.text("link_code"))
        // sealed again, with the key there is now
        assertEquals("K7QM2XVD9RTA", store { Box(2) }.text("link_code"))
        // a key is made again by whoever needs it
        assertEquals("", store { Box(2) }.text("link_dk"))
    }

    @Test fun aKeystoreThatAnswersLateIsAskedAgain() {
        store().setText("link_dk", "private:public")
        var n = 0
        assertEquals("private:public", store { if (++n < 3) error("busy") else Box(1) }.text("link_dk"))
    }

    @Test fun nothingLeavesTheSettingsUntilItIsWrittenElsewhere() {
        old.m["link_code"] = "K7QM2XVD9RTA"
        file.broken = true
        assertEquals("K7QM2XVD9RTA", store().text("link_code"))
        assertEquals("K7QM2XVD9RTA", old.m["link_code"])
    }

    @Test fun leavingTheGroupLeavesNoCopy() {
        val s = store()
        s.setText("link_code", "K7QM2XVD9RTA")
        s.setText("link_code", "")
        assertFalse(s.has("link_code"))
        assertEquals("", store().text("link_code"))
        assertNull(file.m["link_code"]); assertNull(rescue.m["link_code"]); assertNull(old.m["link_code"])
    }
}
