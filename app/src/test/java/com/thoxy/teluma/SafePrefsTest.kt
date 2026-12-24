package com.thoxy.teluma

import android.content.SharedPreferences
import com.thoxy.teluma.data.SafePrefs
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class SafePrefsTest {
    private val held = mapOf<String, Any>("flag" to "true", "n" to true, "s" to 3, "ok" to 7)
    /** casts what it holds, as Android's does */
    private val store = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, m, a ->
        val v = held[a[0]] ?: return@newProxyInstance a[1]
        val want = when (m.name) { "getBoolean" -> java.lang.Boolean::class.java; "getInt" -> Integer::class.java; "getString" -> String::class.java; else -> error(m.name) }
        want.cast(v)
    } as SharedPreferences

    @Test fun aValueOfAnotherTypeReadsAsTheDefault() {
        val p = SafePrefs(store)
        assertEquals(false, p.getBoolean("flag", false))
        assertEquals(4, p.getInt("n", 4))
        assertEquals("d", p.getString("s", "d"))
        assertEquals(7, p.getInt("ok", 0))
    }
}
