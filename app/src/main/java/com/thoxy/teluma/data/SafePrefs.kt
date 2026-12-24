package com.thoxy.teluma.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings that never stop the app: a value of another type than the one asked for (a damaged or hand-edited backup)
 * reads as the default. Android throws there, and as most settings are read while the app starts, it would never open
 * again. The next change of the setting puts the right type back.
 */
class SafePrefs(private val p: SharedPreferences) : SharedPreferences by p {
    private inline fun <T> read(d: T, get: () -> T): T = try { get() } catch (_: ClassCastException) { d }
    override fun getString(key: String?, defValue: String?): String? = read(defValue) { p.getString(key, defValue) }
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = read(defValues) { p.getStringSet(key, defValues) }
    override fun getInt(key: String?, defValue: Int): Int = read(defValue) { p.getInt(key, defValue) }
    override fun getLong(key: String?, defValue: Long): Long = read(defValue) { p.getLong(key, defValue) }
    override fun getFloat(key: String?, defValue: Float): Float = read(defValue) { p.getFloat(key, defValue) }
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = read(defValue) { p.getBoolean(key, defValue) }
}

fun Context.settings(name: String): SharedPreferences = SafePrefs(getSharedPreferences(name, Context.MODE_PRIVATE))
