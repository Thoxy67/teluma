package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.data.VodFilter

private fun span(act: MainActivity, y: IntRange) = when {
    y.last == y.first -> y.first.toString()
    y.first == 0 -> act.getString(R.string.v_filter_before, (y.last + 1).toString())
    else -> "${y.first} – ${y.last}"
}

/** "Drama  •  2010 – 2019  •  7+" */
internal fun filterWords(act: MainActivity, f: VodFilter): String =
    listOfNotNull(f.genre.ifEmpty { null }, if (f.to > 0) span(act, f.years) else null, if (f.rating > 0) "${f.rating}+" else null).joinToString("  •  ")

/**
 * Genre, year and rating of the wall of [kind] in playlist [pl] (TV and touch). [all]: its titles before the filter,
 * which say what can be chosen. [changed]: the wall shows the new choice at once, under the panel.
 */
internal fun filterPanel(act: MainActivity, pl: Long, kind: Int, all: List<Vod>, changed: () -> Unit, closed: () -> Unit = {}) {
    App.io.execute {
        val facets = VodFilter.facets(all, java.util.Calendar.getInstance().get(java.util.Calendar.YEAR))
        App.main.post {
            fun set(f: VodFilter) { VodFilter.keep(pl, kind, f); changed() }
            val rows = {
                val f = VodFilter.of(pl, kind)
                val any = act.getString(R.string.all)
                listOfNotNull(
                    // a choice made before stays there to be undone, even when this category does not offer it
                    if (facets.genres.isEmpty() && f.genre.isEmpty()) null else choiceItem(act, act.getString(R.string.v_filter_genre), (listOf("", f.genre) + facets.genres).distinctBy { VodFilter.genreKey(it) }, f.genre, { it.ifEmpty { any } }) { set(f.with(genre = it)) },
                    if (facets.years.isEmpty() && f.to == 0) null else choiceItem(act, act.getString(R.string.v_filter_year), (listOf(0..0) + facets.years + listOf(f.years)).distinct(), f.years, { if (it.last == 0) any else span(act, it) }) { set(f.with(years = it)) },
                    if (facets.ratings.isEmpty() && f.rating == 0) null else choiceItem(act, act.getString(R.string.v_filter_rating), (listOf(0) + facets.ratings + f.rating).distinct(), f.rating, { if (it == 0) any else "$it+" }) { set(f.with(rating = it)) },
                    if (f.on) MenuItem(act.getString(R.string.v_filter_clear), icon = R.drawable.ic_cancel) { set(VodFilter.NONE) } else null,
                ).ifEmpty { listOf(MenuItem(act.getString(R.string.v_filter_none), enabled = false)) }
            }
            SidePanel(act, act.getString(R.string.v_filter), rows(), builder = rows).apply { onClose = closed }.show()
        }
    }
}
