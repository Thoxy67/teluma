package com.thoxy.teluma.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.Board
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportPrefs
import com.thoxy.teluma.feature.SportProg
import com.thoxy.teluma.feature.SportScores
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.visible

/**
 * Sport of the touch interface: the categories of the TV section as a button and its page, a pane on tablets held
 * sideways (All, My teams, the scores of yesterday,
 * today and tomorrow, each sport), its rows as lists under their headings. Tap watches a game on now or reminds of
 * one to come; long press opens its sheet (other channels, follow a team).
 */
class MobileSportScreen(act: MainActivity) : MobilePage(act, act.getString(R.string.sport), Section.SPORT) {
    private val catSource = object : CategorySource {
        override fun categories() = cats.map { Category(it.label, tag = it) }
        override fun isSelected(c: Category) = (c.tag as? Cat)?.id == current?.id
        override fun pick(c: Category) { (c.tag as? Cat)?.let { select(it) } }
    }
    private val catButton = CategoryButton(act) { act.push(CategoryPicker(act, catSource, Section.SPORT)) }
    private val catPane = CategoryList(act, catSource)
    private val list = MobileRows(act)
    private class Cat(val kind: Int, val label: String, val sport: String? = null, val day: Int = 0) { val id get() = "$kind|$sport|$day" }
    private var cats: List<Cat> = emptyList()
    private var current: Cat? = null
    private var guide: List<SportProg>? = null
    private val boards = HashMap<Int, Board?>()
    private var gen = 0
    private val tick = object : Runnable { override fun run() { reload(); App.main.postDelayed(this, 60_000) } }

    init {
        action(R.drawable.ic_settings, act.getString(R.string.settings)) { SportSettings(act).open() }
        addChips(catButton)
        val body = FrameLayout(act)
        body.addView(list, FrameLayout.LayoutParams(-1, -1))
        body.addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        val split = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        split.addView(catPane, LinearLayout.LayoutParams(dp(260), -1))
        split.addView(body, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        layoutPanes()
        list.onRow = { r -> r.tag?.let { open(it) } }
        list.onRowLong = { r -> r.tag?.let { sheet(it) } }
        empty.text = act.getString(R.string.sp_loading)
        empty.visible(true)
        buildCats()
    }

    override fun onShow() { App.main.removeCallbacks(tick); tick.run() }
    override fun onHide() { App.main.removeCallbacks(tick) }
    override fun onDestroy() { App.main.removeCallbacks(tick) }

    private fun reload() {
        val g = ++gen
        SportGuide.find { l -> if (g == gen || guide == null) { guide = l; buildCats(); show() } }
        if (!SportPrefs.scores) { boards.clear(); return }
        val c = current
        val days = listOfNotNull(0, c?.takeIf { it.kind == DAY }?.day, (-1).takeIf { c?.kind == MINE }, 1.takeIf { c?.kind == MINE }).distinct()
        for (d in days) SportScores.board(d) { b -> boards[d] = b; show() }
    }

    private fun buildCats() {
        val l = ArrayList<Cat>()
        l += Cat(ALL, act.getString(R.string.sp_all))
        if (SportPrefs.teams.isNotEmpty()) l += Cat(MINE, act.getString(R.string.sp_my_teams))
        if (SportPrefs.scores) {
            l += Cat(DAY, act.getString(R.string.sp_scores_yesterday), day = -1)
            l += Cat(DAY, act.getString(R.string.sp_scores_today), day = 0)
            l += Cat(DAY, act.getString(R.string.sp_scores_tomorrow), day = 1)
        }
        val present = guide.orEmpty().map { it.sport }.toSet()
        for (s in SportDetect.SPORTS) if (s in present) l += Cat(SPORT, sportName(act, s), sport = s)
        val keep = current?.id
        cats = l
        val i = l.indexOfFirst { it.id == keep }.takeIf { it >= 0 } ?: 0
        if (current?.id != l[i].id) current = l[i]
        catButton.set(l[i].label)
        layoutPanes()
    }

    private fun select(c: Cat) { current = c; catButton.set(c.label); catPane.mark(); show(); if (c.kind == DAY || c.kind == MINE) reload() }

    private fun layoutPanes() {
        // a single category (All sports): nothing to choose
        val many = cats.size > 1
        val pane = act.isTablet && act.landscape
        catPane.visible(pane && many); catButton.visible(!pane && many)
        if (pane && many) catPane.refresh(center = false)
    }

    override fun onConfig() { super.onConfig(); layoutPanes() }

    private fun show() {
        val c = current ?: return
        val now = Time.now()
        val g = guide
        val progs = g.orEmpty().filter { it.p.stop > now }
        rowsOf = ArrayList()
        fun section(label: Int, items: List<Any>) = section(act.getString(label), items)
        var emptyText = R.string.sp_empty
        when (c.kind) {
            ALL -> {
                section(R.string.sp_my_teams, progs.filter { it.mine })
                section(R.string.sp_live, progs.filter { it.p.isNow(now) })
                section(R.string.sp_later, progs.filter { it.p.start > now })
            }
            MINE -> {
                emptyText = R.string.sp_empty_mine
                section(R.string.sp_in_guide, progs.filter { it.mine })
                (boards[0] ?: boards.values.firstNotNullOfOrNull { it })?.let { b -> section(R.string.sp_scores, b.mine.sortedWith(compareBy({ if (it.game.live) 0 else if (it.game.state == Game.PRE) 1 else 2 }, { it.game.start }))) }
            }
            DAY -> {
                emptyText = if (!boards.containsKey(c.day)) R.string.sp_loading else R.string.sp_empty_scores
                boards[c.day]?.let { b ->
                    section(R.string.sp_my_teams, b.mine.filter { it.day == c.day })
                    for ((l, games) in b.leagues) section(leagueName(act, l), games)
                    if (b.failed && b.leagues.isEmpty()) emptyText = R.string.sp_scores_failed
                }
            }
            SPORT -> progs.filter { it.sport == c.sport }.groupBy { it.league }.entries.sortedBy { e -> e.value.minOf { it.p.start } }.forEach { (l, items) ->
                section(l?.let { leagueName(act, it) } ?: sportName(act, c.sport!!), items.sortedWith(compareBy({ !it.mine }, { !it.p.isNow(now) }, { it.p.start })))
            }
        }
        if (g == null && c.kind != DAY) emptyText = R.string.sp_loading
        list.rows = rowsOf
        empty.text = act.getString(emptyText)
        empty.visible(list.rows.isEmpty())
    }

    private var rowsOf = ArrayList<MobileRows.Row>()

    private fun section(label: String, items: List<Any>) {
        if (items.isEmpty()) return
        val now = Time.now()
        rowsOf += MobileRows.Row(label, header = true)
        for (it in items) rowsOf += when (it) {
            is SportProg -> MobileRows.Row(it.p.title,
                listOfNotNull(if (it.p.isNow(now)) act.getString(R.string.sp_live) else (if (Time.startOfDay(it.p.start) != Time.startOfDay(now)) Time.day(it.p.start) + " " else "") + Time.hm(it.p.start),
                    it.channels.take(2).joinToString(", ") { c -> c.name }, it.league?.let { l -> leagueName(act, l) }).joinToString("  ·  "),
                it.channel.logo, wideImg = true, progress = if (it.p.isNow(now)) it.p.progress(now) else -1f, mark = if (it.mine) R.drawable.ic_star else 0, tag = it)
            is BoardGame -> {
                val g = it.game
                val time = if (g.state == Game.PRE) (if (g.timeValid && !g.allDay) Time.day(g.start) + " " + Time.hm(g.start) else Time.day(g.start)) else g.status ?: ""
                val sure = it.channels.filter { ch -> ch.seen == GameMatch.SURE }.map { ch -> ch.channel.name }
                MobileRows.Row(gameTitle(it), listOfNotNull(time, leagueName(act, it.league), sure.take(2).joinToString(", ").ifEmpty { null }).joinToString("  ·  "),
                    it.channels.firstOrNull()?.channel?.logo, icon = R.drawable.ic_sport_outline, wideImg = true, mark = if (g.live) R.drawable.ic_live else 0, dim = g.state == Game.POST, tag = it)
            }
            else -> continue
        }
    }

    private fun open(item: Any) {
        val now = Time.now()
        when (item) {
            is SportProg -> if (item.p.isNow(now)) watch(item.channel) else if (item.p.start > now) act.toggleReminder(item.channel, item.p) else act.programSheet(item.channel, item.p, Repo.groupOf(item.channel))
            is BoardGame -> {
                val best = item.channels.firstOrNull()
                when {
                    best == null -> act.toast(act.getString(R.string.sp_no_channel_long))
                    best.prog != null && best.prog.start > now -> act.toggleReminder(best.channel, best.prog)
                    else -> watch(best.channel)
                }
            }
        }
    }

    private fun watch(c: Channel) = act.watchChannel(c, Repo.groupOf(c))

    private fun sheet(item: Any) {
        val now = Time.now()
        when (item) {
            is SportProg -> {
                if (item.channels.size < 2 || !item.p.isNow(now)) { act.programSheet(item.channel, item.p, Repo.groupOf(item.channel)); return }
                SidePanel(act, item.p.title, item.channels.map { o -> MenuItem(act.getString(R.string.sp_watch_on, o.name), icon = R.drawable.ic_play_arrow) { watch(o) } }).show()
            }
            is BoardGame -> {
                val l = ArrayList<MenuItem>()
                item.channels.firstOrNull { it.prog != null && it.prog.start > now }?.let { c -> l += MenuItem(act.getString(R.string.g_remind), icon = R.drawable.ic_bell) { act.toggleReminder(c.channel, c.prog!!) } }
                for (c in item.channels) l += MenuItem(act.getString(R.string.sp_watch_on, c.channel.name), icon = R.drawable.ic_play_arrow) { watch(c.channel) }
                val ss = sides(item)?.toList() ?: listOfNotNull(item.game.home, item.game.away)
                if (ss.isNotEmpty()) l += MenuItem(act.getString(R.string.sp_my_teams), enabled = false, header = true)
                for (s in ss) {
                    val on = SportPrefs.follows(item.game.league, s)
                    l += MenuItem(act.getString(if (on) R.string.sp_unfollow else R.string.sp_follow, s.name), icon = if (on) R.drawable.ic_star else R.drawable.ic_star_border) {
                        val now2 = SportPrefs.toggleFollow(item.game.league, s)
                        act.toast(act.getString(if (now2) R.string.sp_followed else R.string.sp_unfollowed, s.name))
                        SportGuide.clear(); buildCats(); reload()
                    }
                }
                SidePanel(act, gameTitle(item), l).show()
            }
        }
    }

    companion object {
        const val ALL = 0
        const val MINE = 1
        const val DAY = 2
        const val SPORT = 3
    }
}
