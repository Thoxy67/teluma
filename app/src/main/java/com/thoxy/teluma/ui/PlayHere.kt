package com.thoxy.teluma.ui

import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.FilmMatch
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.feature.OnlineMeta
import com.thoxy.teluma.feature.link.Party
import com.thoxy.teluma.player.Playback
import com.thoxy.teluma.player.Playing
import com.thoxy.teluma.player.VodRef

/** lengths asked for at most: each is a request to a provider's list (never a stream) */
private const val MAX_LENGTHS = 6

/**
 * The film or episode another device played, from this device's own playlists: the very one when it has the same account
 * ([key] in the playlist [pl]), else the episode of the same number, else the film of the same title and year, then of the same length ([lengthMs],
 * 0: not known). Several left: the viewer says which. [then] is not called when there is none, or none is picked.
 */
internal fun MainActivity.findHere(key: String?, pl: Long?, title: String, ref: VodRef?, lengthMs: Long, then: (Playing) -> Unit) {
    fun of(v: Vod) = Playing(Playing.VOD, v.name, v.url!!, resumeKey = v.key, img = v.img, subtitle = v.year, vod = VodRef(null, v.name, v.year), pl = v.pl)
    App.net.execute {
        val known = runCatching {
            Playback.ownCopy(key, pl, title)
                ?: ref?.series?.let { Party.find(mapOf("k" to "ep", "title" to title, "ser" to it, "se" to ref.season, "e" to ref.episode)) }
        }.getOrNull()
        val films = if (known != null || ref?.series != null || key?.startsWith("e:") == true) emptyList() else runCatching {
            val name = ref?.name ?: title
            val words = OnlineMeta.cleanTitle(name).first
            val found = FilmMatch.byTitle(name, FilmMatch.year(name, ref?.year), Repo.active.values.flatMap { App.db.searchVod(it.id, words, 60) })
            val asked = found.take(MAX_LENGTHS)
            FilmMatch.byLength((lengthMs / 1000).toInt(), asked) { v -> runCatching { Repo.vodInfo(v)?.durationSec }.getOrNull() ?: 0 }
        }.getOrDefault(emptyList())
        App.main.post {
            val one = known ?: FilmMatch.sure(films)?.let(::of)
            when {
                one != null -> then(one)
                films.isEmpty() -> toast(getString(R.string.party_not_found, title))
                else -> SidePanel(this, getString(R.string.ph_which), films.map { v ->
                    MenuItem(v.name, listOfNotNull(v.year, Repo.active[v.pl]?.name, v.group.ifBlank { null }).joinToString("  ·  ")) { then(of(v)) }
                }).show()
            }
        }
    }
}
