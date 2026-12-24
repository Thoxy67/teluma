package com.thoxy.teluma

import android.content.SharedPreferences
import com.thoxy.teluma.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3's limits: a hand-set limit kept, "0 = not set" and a provider's "0" dropped, done once. */
class LimitMigrationTest {
    /** a preference file in memory */
    internal class Mem(val m: HashMap<String, Any?> = HashMap()) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(m)
        override fun getString(k: String?, d: String?) = m[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?) = d
        override fun getInt(k: String?, d: Int) = m[k] as? Int ?: d
        override fun getLong(k: String?, d: Long) = m[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float) = m[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean) = m[k] as? Boolean ?: d
        override fun contains(k: String?) = k in m
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val put = HashMap<String, Any?>(); val del = HashSet<String>()
            override fun putString(k: String, v: String?) = apply { put[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) = apply { put[k] = v }
            override fun putInt(k: String, v: Int) = apply { put[k] = v }
            override fun putLong(k: String, v: Long) = apply { put[k] = v }
            override fun putFloat(k: String, v: Float) = apply { put[k] = v }
            override fun putBoolean(k: String, v: Boolean) = apply { put[k] = v }
            override fun remove(k: String) = apply { del += k }
            override fun clear() = apply { }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() { del.forEach { m.remove(it) }; m.putAll(put) }
        }
    }

    @Test fun handSetLimitsAreKeptAndZerosDropped() {
        val p = Mem(hashMapOf("max_conn_user_3" to 2, "max_conn_user_4" to 0, "max_conn_5" to 0, "max_conn_6" to 3, "ua_3" to "x"))
        Prefs.migrateLimits(p)
        assertEquals(2, p.getInt("conn_user_3", -1))
        assertFalse(p.contains("conn_user_4"))
        assertFalse(p.contains("max_conn_user_3") || p.contains("max_conn_user_4"))
        assertFalse(p.contains("max_conn_5"))
        assertEquals(3, p.getInt("max_conn_6", -1))
        assertEquals("x", p.getString("ua_3", null))
        assertTrue(p.getBoolean("conn_v2", false))
        // once: a later 0 set by the user ("no limit") is not dropped again
        p.edit().putInt("conn_user_7", 0).apply()
        Prefs.migrateLimits(p)
        assertEquals(0, p.getInt("conn_user_7", -1))
    }

    /** what changes at each zap goes to a file of its own: nothing lost, what is there already stays */
    @Test fun whatAZapWritesHasItsOwnFile() {
        val p = Mem(hashMapOf("last_channel" to "x:1", "last_channel_pl" to 3L, "last_group" to "News", "ap_history_3" to "a|b", "ap_history_4" to "c", "ua_3" to "x"))
        val zap = Mem(hashMapOf("last_group" to "Sport"))
        Prefs.moveZap(p, zap)
        assertEquals(mapOf<String, Any?>("last_channel" to "x:1", "last_channel_pl" to 3L, "last_group" to "Sport", "history_3" to "a|b", "history_4" to "c"), zap.m)
        assertEquals(mapOf<String, Any?>("ua_3" to "x"), p.m)
        Prefs.moveZap(p, zap)
        assertEquals("x:1", zap.getString("last_channel", null))
    }
}
