package com.thoxy.teluma.data

import java.util.Calendar
import java.util.TimeZone

/**
 * The state of a provider account, read from the account line an update keeps ([Playlist.info]): Xtream's
 * "Active · ⏱ 2027-01-01 · ⇄ 2" (status, exp_date, max_connections), a Stalker portal's "Name · ⏱ 2027-01-01"
 * (end_date and its other names). Nothing is asked of the server here.
 */
object Account {
    const val OK = 0
    /** the account ends within [SOON_DAYS] days */
    const val SOON = 1
    const val EXPIRED = 2
    /** a status other than Active (Banned, Disabled...) */
    const val INACTIVE = 3

    const val SOON_DAYS = 3

    /** [expiry]: the end date as yyyy-MM-dd (null when none is known), [status]: the panel's word for a bad state. */
    class State(val kind: Int, val expiry: String?, val status: String?)

    private val DATE = Regex("⏱\\s*(\\d{4})-(\\d{2})-(\\d{2})")

    /** [xtream]: the line starts with the panel's status (a Stalker line starts with the subscriber's name). */
    fun of(info: String, xtream: Boolean, now: Long, zone: TimeZone = TimeZone.getDefault()): State {
        val m = DATE.find(info)
        val exp = m?.value?.substringAfter('⏱')?.trim()
        val status = if (xtream) info.split(" · ").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("⏱") && !it.startsWith("⇄") } else null
        if (status != null && !status.equals("Active", true)) {
            return State(if (status.equals("Expired", true)) EXPIRED else INACTIVE, exp, status)
        }
        if (m == null) return State(OK, null, null)
        val (y, mo, d) = m.destructured
        // the last moment of the end day, in the device's zone (the day was written in it)
        val end = Calendar.getInstance(zone).apply { clear(); set(y.toInt(), mo.toInt() - 1, d.toInt(), 23, 59, 59) }.timeInMillis
        return when {
            end < now -> State(EXPIRED, exp, null)
            end - now <= SOON_DAYS * 86_400_000L -> State(SOON, exp, null)
            else -> State(OK, exp, null)
        }
    }

    /** yyyy-MM-dd as the settings show dates (dd/MM/yyyy). */
    fun shown(day: String): String = day.split('-').let { if (it.size == 3) "${it[2]}/${it[1]}/${it[0]}" else day }
}
