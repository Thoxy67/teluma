package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.League
import com.thoxy.teluma.data.Leagues
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Side
import com.thoxy.teluma.data.SportDetect
import com.thoxy.teluma.feature.Board
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.EventChannels
import com.thoxy.teluma.feature.SportAlerts
import com.thoxy.teluma.feature.SportEvent
import com.thoxy.teluma.feature.SportGuide
import com.thoxy.teluma.feature.SportPrefs
import com.thoxy.teluma.feature.SportProg
import com.thoxy.teluma.feature.SportScores
import com.thoxy.teluma.feature.Team
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.visible

/** Sport: the TV section, or the touch one on phones and tablets. */
fun SportScreen(act: MainActivity): Screen = if (act.isTv) TvSportScreen(act) else MobileSportScreen(act)

/** The name of a sport ([SportDetect.SPORTS]) as shown. */
fun sportName(ctx: Context, sport: String): String = ctx.getString(when (sport) {
    SportDetect.FOOTBALL -> R.string.sp_football; SportDetect.RUGBY -> R.string.sp_rugby; SportDetect.TENNIS -> R.string.sp_tennis
    SportDetect.MOTOR -> R.string.sp_motor; SportDetect.BASKETBALL -> R.string.sp_basketball; SportDetect.HOCKEY -> R.string.sp_hockey
    SportDetect.AMERICAN_FOOTBALL -> R.string.sp_american_football; SportDetect.BASEBALL -> R.string.sp_baseball
    SportDetect.CYCLING -> R.string.sp_cycling; SportDetect.GOLF -> R.string.sp_golf; SportDetect.COMBAT -> R.string.sp_combat
    SportDetect.HANDBALL -> R.string.sp_handball; SportDetect.VOLLEYBALL -> R.string.sp_volleyball; SportDetect.ATHLETICS -> R.string.sp_athletics
    SportDetect.WINTER -> R.string.sp_winter; else -> R.string.sp_other
})

/** A league's name as shown: proper nouns as they are, the others translated. */
fun leagueName(ctx: Context, l: League): String = when (l.id) {
    "racing/f1" -> ctx.getString(R.string.sp_l_f1)
    "rugby/289234" -> ctx.getString(R.string.sp_l_tests)
    "rugby/164205" -> ctx.getString(R.string.sp_l_rwc)
    "soccer/fifa.world" -> ctx.getString(R.string.sp_l_world)
    "soccer/fifa.worldq.uefa" -> ctx.getString(R.string.sp_l_worldq)
    "soccer/fifa.friendly" -> ctx.getString(R.string.sp_l_friendly)
    "soccer/uefa.wchampions" -> ctx.getString(R.string.sp_l_wchampions)
    "soccer/fifa.cwc" -> ctx.getString(R.string.sp_l_clubs)
    else -> l.name
}

/** The name of a day of the scores: yesterday, today, tomorrow, then "Mon 28 Dec". */
internal fun dayName(ctx: Context, day: Int): String = when (day) {
    -1 -> ctx.getString(R.string.sp_scores_yesterday); 0 -> ctx.getString(R.string.sp_scores_today); 1 -> ctx.getString(R.string.sp_scores_tomorrow)
    // noon: the day the clocks change has 23 or 25 hours
    else -> Time.day(Time.startOfDay(Time.now()) + (day * 24 + 12) * 3_600_000L)
}

/** The games of a day as shown: what is on now in every competition, then the followed teams', then each competition's. */
internal fun dayRows(act: MainActivity, b: Board, day: Int): List<Pair<String, List<BoardGame>>> {
    val mine = b.mine.filter { it.day == day }
    val live = (mine + b.leagues.flatMap { it.second }).filter { it.game.live }.distinctBy { it.game.id }
    return (listOf(act.getString(R.string.sp_live) to live, act.getString(R.string.sp_my_teams) to mine.filter { !it.game.live }) +
        b.leagues.map { (l, games) -> leagueName(act, l) to games.filter { !it.game.live } }).filter { it.second.isNotEmpty() }
}

/** The competitions that have a table, the viewer's own, by sport. */
internal fun tableLeagues(): List<Pair<String, List<League>>> {
    val on = SportPrefs.leagues
    return Leagues.withScores.filter { it.table && it.id in on }.groupBy { it.sport }.entries.sortedBy { SportDetect.SPORTS.indexOf(it.key) }.map { it.key to it.value }
}

/** "Chelsea 2 – 1 Crystal Palace", "Celtics @ Lakers" before the start in US sports or while the score is hidden, the event's name for a race. */
internal fun gameTitle(g: BoardGame): String {
    val s = sides(g) ?: return g.game.title
    val sep = if (g.homeFirst) " – " else " @ "
    return if (g.game.state == Game.PRE || g.secret) s.first.name + sep + s.second.name
    else "${s.first.name}  ${s.first.score ?: ""} – ${s.second.score ?: ""}  ${s.second.name}"
}

/** The two sides in the order shown, or null for a race / a tournament. */
internal fun sides(g: BoardGame): Pair<Side, Side>? {
    val h = g.game.home ?: return null; val a = g.game.away ?: return null
    return if (g.homeFirst) h to a else a to h
}

/**
 * Rows of cards under their heading, as [CardRows] draws the thumbnails of the series and search results (400 x 225
 * reference px, the focused row first, its focused card first, "3 / 12" on its heading). A card is a guide programme
 * (the channel's logo, the start time or Live, the competition at the top) or an ESPN game (the competition and the
 * time or score status, the two sides with their badges and scores, the channels that show it in the name strip), a
 * followed team (its badge) or a competition (its table).
 */
@SuppressLint("ViewConstructor")
class SportRows(private val act: MainActivity) : com.thoxy.teluma.util.DrawnView(act) {
    class Row(val label: String, val items: List<Any>) { var focus = 0 }

    var rows: List<Row> = emptyList()
        set(v) { field = v; cards.clear(); row = row.coerceIn(0, (v.size - 1).coerceAtLeast(0)); invalidate() }
    var row = 0; private set
    var onClick: ((Any) -> Unit)? = null
    var onLongClick: ((Any) -> Unit)? = null
    var onLeft: (() -> Unit)? = null
    var onUp: (() -> Unit)? = null
    var onFocusChange: (() -> Unit)? = null
    /** today's scores: the badge of a guide programme that shows a game becomes its score */
    var board: Board? = null
        set(v) { field = v; cards.clear(); invalidate() }

    private val painter = CardPainter(this)
    private val cards = HashMap<Any, Card>()
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tH = tp(16f, Tm.WHITE).apply { typeface = medium }
    private val tHD = tp(16f, Tm.DIM).apply { typeface = medium }
    private val tN = tp(16f, Tm.WHITE)
    private val tOf = tp(16f, Tm.GREY)
    private val tND = tp(16f, Tm.DIM)
    private val tOfD = tp(16f, Tm.FAINT)
    private val tLeague = tp(13f, Tm.GREY)
    private val tLive = tp(13f, LIVE)
    private val tSide = tp(16f, Tm.WHITE)
    private val tWin = tp(16f, Tm.WHITE).apply { typeface = medium }
    private val tLogoName = tp(15f, Tm.GREY)
    private val icStar = act.getDrawable(R.drawable.ic_star)?.mutate()
    private val icTable = act.getDrawable(R.drawable.ic_view_list)?.mutate()
    private val badges = Badges(this)

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    private val imgH get() = rpf(225f)
    private val cardW get() = rpf(400f)
    private val pitch get() = rpf(416f)
    private val rowH get() = imgH + rpf(122f)

    fun focusRow(i: Int) { if (rows.isNotEmpty()) { row = i.coerceIn(0, rows.size - 1); invalidate(); onFocusChange?.invoke() } }
    val focused: Any? get() = rows.getOrNull(row)?.let { it.items.getOrNull(it.focus) }

    /** Puts the focus back on [key] ([keyOf]) after the rows were set again; false when it is gone. */
    fun refocus(rowLabel: String?, key: String?): Boolean {
        val r = rows.indexOfFirst { it.label == rowLabel }.takeIf { it >= 0 } ?: return false
        val i = rows[r].items.indexOfFirst { keyOf(it) == key }
        row = r
        if (i >= 0) rows[r].focus = i
        invalidate()
        return i >= 0
    }

    private fun card(item: Any): Card = cards.getOrPut(item) {
        when (item) {
            is SportProg -> {
                val now = Time.now()
                val live = item.p.isNow(now)
                val score = board?.byProgramme?.get("${item.channel.key}|${item.p.start}")?.scoreLine()
                // live: "Live" goes with the competition at the top, the badge would cover the progress bar
                Card(item.p.title, item.channel.logo, score ?: if (live) null else Time.hm(item.p.start), item, fit = true,
                    progress = if (live) item.p.progress(now) else -1f)
            }
            is BoardGame -> Card(strip(item), null, tag = item)
            is SportEvent -> Card(item.title, item.channel.logo, null, item, fit = true)
            is Team -> Card(item.name, null, tag = item)
            is League -> Card(leagueName(act, item), null, tag = item)
            else -> Card("", null)
        }
    }

    /** The name strip of a game: SHOWING IT / MAYBE and the best channel (+ how many more), or that none was found. */
    private fun strip(g: BoardGame): String {
        val c = g.channels.firstOrNull() ?: return act.getString(R.string.sp_no_channel)
        val more = if (g.channels.size > 1) " " + act.getString(R.string.sp_more_channels, g.channels.size - 1) else ""
        return act.getString(if (c.seen == GameMatch.SURE) R.string.sp_showing else R.string.sp_maybe) + " · " + c.channel.name + more
    }

    override fun onDraw(c: Canvas) {
        val f = isFocused
        var y = rpf(1f)
        for (i in row until rows.size) {
            if (y > height) break
            val r = rows[i]
            val cur = i == row
            c.textAt(r.label, rpf(56f), y + rpf(22.5f), if (cur && f) tH else tHD, width - rpf(300f))
            if (cur && r.items.isNotEmpty()) {
                val of = (if (mirrored) "\u200F" else "") + " / " + r.items.size // as CardRows
                val right = width - rpf(56f)
                c.textRight(of, right, y + rpf(22.5f), if (f) tOf else tOfD)
                c.textRight((r.focus + 1).toString(), right - tOf.measureText(of), y + rpf(22.5f), if (f) tN else tND)
            }
            val top = y + rpf(55f)
            var x = rpf(52f)
            var j = r.focus
            val dimmed = !f || !cur
            if (dimmed) c.saveLayerAlpha(0f, top - rpf(4f), width.toFloat(), top + imgH + rpf(56f), if (f) 51 else 102)
            while (j < r.items.size && x < width) {
                val item = r.items[j]
                val focusedCard = f && cur && j == r.focus
                painter.draw(c, card(item), x, top, cardW, imgH, focusedCard)
                drawOver(c, item, x, top)
                x += pitch; j++
            }
            if (dimmed) c.restore()
            y += rowH
        }
        nodes.drawn()
    }

    /** For a screen reader: the heading of each row on screen, then its cards. An id is the row and the card in it. */
    private val nodes = DrawnNodes(this, object : DrawnItems {
        private val slots = 10_000
        private val tmp = RectF()
        /** null for a heading (the first of its row) */
        private fun item(id: Int) = if (id % slots == 0) null else rows.getOrNull(id / slots)?.items?.getOrNull(id % slots - 1)
        override fun ids() = (row until rows.size).flatMap { r ->
            (listOf(r * slots) + (rows[r].focus until rows[r].items.size).map { r * slots + 1 + it }.takeWhile { box(it, tmp) }).filter { box(it, tmp) }
        }
        override fun box(id: Int, out: RectF): Boolean {
            val r = rows.getOrNull(id / slots) ?: return false
            val y = rpf(1f) + (id / slots - row) * rowH
            if (id % slots == 0) out.set(rpf(56f), y, width - rpf(56f), y + rpf(45f))
            else {
                val j = id % slots - 1
                if (j !in r.focus until r.items.size) return false
                val x = rpf(52f) + (j - r.focus) * pitch
                out.set(x, y + rpf(55f), x + cardW, y + rpf(55f) + imgH + rpf(56f))
            }
            return id / slots >= row && out.top < height && out.left < width
        }
        override fun label(id: Int) = if (id % slots == 0) rows.getOrNull(id / slots)?.label ?: "" else when (val it = item(id)) {
            is SportProg -> spoken(it.p.title, it.league?.let { l -> leagueName(act, l) } ?: sportName(act, it.sport), it.channel.name, Time.range(it.p.start, it.p.stop))
            is BoardGame -> spoken(gameTitle(it), leagueName(act, it.league), gameStatus(act, it), strip(it))
            is SportEvent -> spoken(it.title, it.channel.name)
            is Team -> spoken(it.name, act.getString(R.string.sp_my_teams))
            is League -> spoken(leagueName(act, it), act.getString(R.string.sp_table))
            else -> ""
        }
        override fun state(id: Int): String? = when (val it = item(id)) {
            is SportProg -> spoken(if (it.p.isNow(Time.now())) act.getString(R.string.sp_live) else null,
                board?.byProgramme?.get("${it.channel.key}|${it.p.start}")?.scoreLine()).ifEmpty { null }
            is BoardGame -> spoken(if (it.game.live) act.getString(R.string.sp_live) else null, if (it.followed.isNotEmpty()) act.getString(R.string.g_favorites) else null).ifEmpty { null }
            else -> null
        }
        override fun heading(id: Int) = id % slots == 0
        override fun canClick(id: Int) = item(id) != null
        override fun canLongClick(id: Int) = onLongClick != null
        override val current get() = rows.getOrNull(row)?.takeIf { it.items.isNotEmpty() }?.let { row * slots + 1 + it.focus } ?: -1
        override fun click(id: Int, long: Boolean) {
            val it = item(id) ?: return
            row = id / slots; rows[row].focus = id % slots - 1
            invalidate(); onFocusChange?.invoke()
            if (long) onLongClick?.invoke(it) else onClick?.invoke(it)
        }
        override fun scroll(dir: Int): Boolean { val was = row; focusRow(row + dir); return row != was }
    })

    /** What the picture of a card carries besides the logo: the competition, or the whole scoreboard of a game. */
    private fun drawOver(c: Canvas, item: Any, x: Float, top: Float) {
        val l = x + rpf(24f); val w = cardW - rpf(48f)
        when (item) {
            is SportProg -> {
                val live = item.p.isNow(Time.now())
                val what = item.league?.let { leagueName(act, it) } ?: sportName(act, item.sport)
                c.textAt(if (live) what + " · " + act.getString(R.string.sp_live) else what, l, top + rpf(30f), if (live) tLive else tLeague,
                    // clear of the start time or the score at the right
                    if (card(item).badge != null) w - rpf(110f) else w)
                if (item.channel.logo == null) c.textAt(item.channel.name, l, top + imgH / 2f, tLogoName, w)
            }
            is SportEvent -> {
                c.textAt(item.league?.let { leagueName(act, it) } ?: sportName(act, item.sport), l, top + rpf(30f), tLeague, w)
                if (item.channel.logo == null) c.textAt(item.channel.name, l, top + imgH / 2f, tLogoName, w)
            }
            is BoardGame -> {
                val g = item.game
                c.textAt(leagueName(act, item.league) + " · " + gameStatus(act, item), l, top + rpf(40f), if (g.live) tLive else tLeague, w)
                val s = sides(item)
                if (s == null) {
                    c.textAt(g.title.substringBefore(" · "), l, top + rpf(110f), tSide, w)
                    g.title.substringAfter(" · ", "").takeIf { it.isNotEmpty() }?.let { c.textAt(it, l, top + rpf(165f), tLeague, w) }
                } else for ((k, side) in listOf(s.first, s.second).withIndex()) {
                    val ly = top + rpf(if (k == 0) 110f else 165f)
                    badges.draw(c, side.logo, side.name, l, ly - rpf(20f), rpf(40f))
                    var nx = l + rpf(54f)
                    if (item.followed.any { it === side }) { c.drawIcon(icStar, nx, ly - rpf(14f), rpf(28f), Tm.GREY); nx += rpf(38f) }
                    val scored = g.state != Game.PRE && !item.secret
                    val p = if (scored && side.winner) tWin else tSide
                    if (scored) c.textRight(side.score ?: "", x + cardW - rpf(24f), ly, p)
                    c.textAt(side.name, nx, ly, p, x + cardW - rpf(84f) - nx)
                }
            }
            is Team -> { val s = rpf(120f); badges.draw(c, SportScores.logoOf(item), item.name, x + (cardW - s) / 2, top + (imgH - s) / 2, s) }
            is League -> { val s = rpf(72f); c.drawIcon(icTable, x + (cardW - s) / 2, top + (imgH - s) / 2, s, Tm.GREY) }
        }
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: Rect?) { super.onFocusChanged(gain, direction, r); painter.marquee.reset(); invalidate() }

    private var pressed = false
    private var longFired = false

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        val r = rows.getOrNull(row)
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (r == null || r.focus == 0) onLeft?.invoke() else { r.focus--; invalidate(); onFocusChange?.invoke() }; return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (r != null && r.focus < r.items.size - 1) { r.focus++; invalidate(); onFocusChange?.invoke() }; return true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (row == 0) onUp?.invoke() else focusRow(row - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (row < rows.size - 1) focusRow(row + 1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) { pressed = true; longFired = false }
                else if (pressed && !longFired && ListPane.heldLong(e)) { longFired = true; focused?.let { onLongClick?.invoke(it) } }
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    override fun onKeyUp(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val item = focused
            if (pressed && !longFired && item != null && !e.isCanceled) {
                if (ListPane.heldLong(e)) onLongClick?.invoke(item) else onClick?.invoke(item)
            }
            pressed = false; longFired = false
            return true
        }
        return super.onKeyUp(k, e)
    }

    companion object {
        /** the light blue of what is on now (the guide's airing titles) */
        const val LIVE = 0xFF90CAF9.toInt()

        fun keyOf(item: Any?): String? = when (item) {
            is SportProg -> "p:${item.channel.key}|${item.p.start}"
            is BoardGame -> "g:${item.game.id}"
            is SportEvent -> "e:${item.channel.pl}/${item.channel.key}"
            is Team -> "t:${item.stored}"
            is League -> "l:${item.id}"
            else -> null
        }
    }
}

/**
 * Sport (a Teluma addition, not in the reference): the sport of the TV guide, on now and later today, and the scores
 * and fixtures of ESPN when Settings > Sport turns them on. Laid out like Movies and Series: the main menu, the
 * categories (All sports, My teams, the tables, the scores of yesterday, today and the coming week, one per sport
 * found), and the content: the details of the focused card at the top, rows of cards under it.
 * OK plays a programme on now (or sets the reminder of a coming one) and a game some channel surely shows now; for any
 * other game, and with Info, it opens the game's page ([openGame]). Long OK / Menu opens the guide's programme
 * menu; the other keys of Settings > Remote control > TV guide do what they do there when it makes sense.
 */
class TvSportScreen(act: MainActivity) : BrowseScreen(act, MenuRail.SPORT) {
    private val header = VodHeader(act, 516)
    private val rows = SportRows(act)
    private val empty = emptyText(act)
    private val gear = IconButton(act, R.drawable.ic_settings, rest = REST_DISC) { SportSettings(act).open() }
    private val popup = GuidePopup(act)
    private val descCard = GuideDescCard(act)
    private var last: View = rows

    /** A category: [kind] ALL / MINE / TABLES / DAY (scores of [day]) / SPORT ([sport]). */
    private class Cat(val kind: Int, val label: String, val sport: String? = null, val day: Int = 0) {
        val id get() = "$kind|$sport|$day"
    }
    private var catList: List<Cat> = emptyList()
    private var current: Cat? = null
    private var guide: List<SportProg>? = null
    private val boards = HashMap<Int, Board?>()
    private var gen = 0

    init {
        pane.addView(header, at(56, 40, 1464, -2))
        pane.addView(gear, at(48, 40, 80, 80, Gravity.TOP or Gravity.END))
        pane.addView(rows, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(531) })
        pane.addView(empty, at(0, 680, -1, 43))
        pane.addView(descCard, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = rp(48); marginEnd = rp(48) })
        pane.addView(popup.view, FrameLayout.LayoutParams(rp(GuidePopup.W * 2), -1, Gravity.END).apply { setMargins(rp(32), rp(32), rp(32), rp(32)) })
        descCard.visibility = View.GONE
        empty.text = act.getString(R.string.sp_loading)
        empty.visible(true)
        cats.onFocusChange = { i -> catList.getOrNull(i)?.let { if (it.id != current?.id) select(it) } }
        rows.onLeft = { setState(CATS) }
        rows.onUp = { last = gear; gear.requestFocus() }
        rows.onFocusChange = { details() }
        rows.onClick = { open(it) }
        rows.onLongClick = { openMenu(it) }
        gear.onDir = { d ->
            when (d) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (rows.rows.isNotEmpty()) { last = rows; rows.requestFocus() }
                KeyEvent.KEYCODE_DPAD_LEFT -> setState(CATS)
            }
        }
        popup.onClose = { closeMenu() }
        buildCats()
    }

    // ---- data

    private val tick = object : Runnable {
        override fun run() { reload(); App.main.postDelayed(this, 60_000) }
    }

    override fun onShow() {
        super.onShow()
        App.main.removeCallbacks(tick)
        tick.run()
    }

    override fun onHide() { App.main.removeCallbacks(tick) }

    override fun onDestroy() { App.main.removeCallbacks(tick) }

    /** The guide's sport and, with scores on, today's board (the badges) and the board of the category on screen. */
    private fun reload() {
        val g = ++gen
        SportGuide.find { l -> if (g == gen || guide == null) { guide = l; buildCats(); show() } }
        EventChannels.find { buildCats(); show() }
        if (!SportPrefs.scores) { boards.clear(); rows.board = null; return }
        val days = listOfNotNull(0, current?.takeIf { it.kind == DAY }?.day, (-1).takeIf { current?.kind == MINE }, 1.takeIf { current?.kind == MINE }).distinct()
        for (d in days) SportScores.board(d) { b ->
            boards[d] = b
            if (d == 0) rows.board = b
            if (current?.kind == DAY && current?.day == d || current?.kind == MINE || current?.kind == ALL && d == 0) show()
        }
    }

    private fun buildCats() {
        val l = ArrayList<Cat>()
        l += Cat(ALL, act.getString(R.string.sp_all))
        if (SportPrefs.teams.isNotEmpty()) l += Cat(MINE, act.getString(R.string.sp_my_teams))
        if (SportPrefs.scores) {
            for (d in listOf(0) + SportScores.DAYS.filter { it != 0 }) l += Cat(DAY, dayName(act, d), day = d)
            if (tableLeagues().isNotEmpty()) l += Cat(TABLES, act.getString(R.string.sp_tables))
        }
        val present = guide.orEmpty().map { it.sport }.toSet() + EventChannels.list.map { it.sport }
        for (s in SportDetect.SPORTS) if (s in present) l += Cat(SPORT, sportName(act, s), sport = s)
        val keep = current?.id
        catList = l
        catLabels = l.map { it.label }
        cats.relayoutRows()
        val i = l.indexOfFirst { it.id == keep }.takeIf { it >= 0 } ?: 0
        cats.checked = -1
        if (cats.focus != i) cats.setFocus(i)
        if (current?.id != l[i].id) { current = l[i]; show() }
    }

    private fun select(c: Cat) {
        current = c
        rows.focusRow(0)
        show()
        if (c.kind == DAY || c.kind == MINE) reload()
    }

    /** The rows of the category on screen, the focus kept on the same card when it is still there. */
    private fun show() {
        val c = current ?: return
        val keepRow = rows.rows.getOrNull(rows.row)?.label
        val keepKey = SportRows.keyOf(rows.focused)
        val now = Time.now()
        val g = guide
        val list = g.orEmpty().filter { it.p.stop > now }
        val r = ArrayList<SportRows.Row>()
        fun row(label: Int, items: List<Any>) { if (items.isNotEmpty()) r += SportRows.Row(act.getString(label), items) }
        var emptyText = R.string.sp_empty
        when (c.kind) {
            ALL -> {
                row(R.string.sp_my_teams, list.filter { it.mine })
                row(R.string.sp_live, list.filter { it.p.isNow(now) })
                row(R.string.sp_later, list.filter { it.p.start > now })
                row(R.string.sp_events, EventChannels.list)
            }
            MINE -> {
                emptyText = R.string.sp_empty_mine
                row(R.string.sp_in_guide, list.filter { it.mine })
                row(R.string.sp_events, EventChannels.list.filter { it.mine })
                boards.values.firstNotNullOfOrNull { it }?.let { b ->
                    val all = (boards[0] ?: b).mine
                    // on now, then the coming games by start, then the results, the latest first
                    row(R.string.sp_scores, all.sortedWith(compareBy({ if (it.game.live) 0 else if (it.game.state == Game.PRE) 1 else 2 },
                        { if (it.game.state == Game.POST) -it.game.start else it.game.start })))
                }
                if (SportPrefs.scores) row(R.string.sp_team_pages, SportPrefs.teams.filter { it.id.isNotEmpty() })
            }
            DAY -> {
                emptyText = R.string.sp_empty_scores
                val b = boards[c.day]
                if (b == null && !boards.containsKey(c.day)) emptyText = R.string.sp_loading
                if (b != null) {
                    for ((label, games) in dayRows(act, b, c.day)) r += SportRows.Row(label, games)
                    if (b.failed && r.isEmpty()) emptyText = R.string.sp_scores_failed
                }
            }
            TABLES -> for ((sport, l) in tableLeagues()) r += SportRows.Row(sportName(act, sport), l)
            SPORT -> {
                val of = list.filter { it.sport == c.sport }
                val byLeague = of.groupBy { it.league }
                val named = byLeague.keys.filterNotNull()
                val order = compareBy<SportProg>({ !it.mine }, { !it.p.isNow(now) }, { it.p.start })
                val groups = byLeague.entries.sortedWith(compareBy({ it.key == null }, { e -> e.value.none { it.mine } }, { e -> e.value.minOf { it.p.start } }))
                for ((l, items) in groups) r += SportRows.Row(l?.let { leagueName(act, it) } ?: if (named.isEmpty()) sportName(act, c.sport!!) else act.getString(R.string.sp_others),
                    items.sortedWith(order))
                row(R.string.sp_events, EventChannels.list.filter { it.sport == c.sport })
            }
        }
        if (g == null && c.kind != DAY && c.kind != TABLES) emptyText = R.string.sp_loading
        rows.rows = r
        if (!rows.refocus(keepRow, keepKey)) rows.focusRow(rows.row)
        empty.text = act.getString(emptyText)
        empty.visible(r.isEmpty())
        rows.visible(r.isNotEmpty())
        if (r.isEmpty() && state == CONTENT && (rows.isFocused || last === rows)) { last = gear; gear.requestFocus(); waiting = true }
        // Right was pressed before the cards were there: they take the focus the wheel kept for them
        else if (r.isNotEmpty() && waiting) { waiting = false; if (state == CONTENT && gear.isFocused) { last = rows; rows.requestFocus() } }
        details()
    }

    // ---- the details at the top

    private var descGen = 0

    private fun details() {
        val item = rows.focused
        descGen++
        when (item) {
            is SportProg -> {
                val p = item.p; val c = item.channel
                val now = Time.now()
                val time = (if (Time.startOfDay(p.start) != Time.startOfDay(now)) Time.day(p.start) + "  " else "") + Time.hm(p.start) + " — " + Time.hm(p.stop) +
                    (if (p.isNow(now)) "  (" + act.getString(R.string.minutes, Time.minutes(p.stop - now)) + ")" else "")
                val names = item.channels.take(3).joinToString(", ") { it.name } + if (item.channels.size > 3) " " + act.getString(R.string.sp_more_channels, item.channels.size - 3) else ""
                val meta = VodHeader.meta(item.league?.let { leagueName(act, it) } ?: sportName(act, item.sport), time, names)
                header.show(p.title, null, meta, null, null, null)
                val g = descGen
                Epg.description(c, p) { d -> if (g == descGen) header.show(p.title, null, meta, null, null, d) }
            }
            is BoardGame -> {
                val g = item.game
                val s = sides(item)
                val title = gameTitle(item)
                val time = if (g.timeValid && !g.allDay) Time.day(g.start) + "  " + Time.hm(g.start) else Time.day(g.start)
                val meta = VodHeader.meta(leagueName(act, item.league), gameStatus(act, item).takeIf { g.state != Game.PRE }, time, g.venue)
                val sure = item.channels.filter { it.seen == GameMatch.SURE }.map { it.channel.name }
                val maybe = item.channels.filter { it.seen != GameMatch.SURE }.map { it.channel.name }
                val text = listOfNotNull(
                    sure.takeIf { it.isNotEmpty() }?.let { act.getString(R.string.sp_showing_on, it.joinToString(", ")) },
                    maybe.takeIf { it.isNotEmpty() }?.let { act.getString(R.string.sp_maybe_on, it.joinToString(", ")) },
                ).joinToString("\n").ifEmpty { act.getString(R.string.sp_no_channel_long) }
                header.show(title, null, meta, null, null, text)
            }
            is SportEvent -> header.show(item.title, null, VodHeader.meta(item.league?.let { leagueName(act, it) } ?: sportName(act, item.sport)), null, null,
                act.getString(R.string.sp_showing_on, item.channels.joinToString(", ") { it.name }))
            is Team -> header.show(item.name, null, act.getString(R.string.sp_my_teams), null, null, act.getString(R.string.sp_team_hint))
            is League -> header.show(leagueName(act, item), null, sportName(act, item.sport), null, null, null)
            else -> header.show(null, null, null, null, null, null)
        }
    }

    // ---- actions

    /**
     * OK: a programme on now plays full screen, a coming one gets (or loses) its reminder; a game plays when a channel
     * surely shows it now, else its page opens.
     */
    private fun open(item: Any) {
        val now = Time.now()
        when (item) {
            is SportProg -> if (item.p.isNow(now)) watch(item.channel) else if (item.p.start > now) act.toggleReminder(item.channel, item.p)
            is SportEvent -> watch(item.channel)
            is BoardGame -> if (surelyOn(item, now)) watch(item.channels.first().channel) else act.openGame(item)
            is Team -> act.openTeam(item)
            is League -> act.openTables(item)
        }
    }

    private fun watch(c: Channel) {
        act.playChannel(c, Repo.groupOf(c))
        act.push(act.player())
    }

    /** Long OK / Menu: the guide's programme menu (and the channels that show the game, following its teams). */
    private fun openMenu(item: Any?) {
        val now = Time.now()
        val items = ArrayList<GuidePopup.Entry>()
        fun e(label: String, a: () -> Unit) = GuidePopup.Entry(label, action = a)
        when (item) {
            is SportProg -> {
                val c = item.channel
                items += GuidePopup.Entry(item.p.title, header = true)
                items += programEntries(act, c, item.p, Repo.groupOf(c), short = false, describe = { toggleDesc() }, played = { act.push(act.player()) })
                items += GuidePopup.Entry(c.name, header = true)
                items += e(act.getString(if (c.fav) R.string.g_fav_remove else R.string.g_fav_add)) { fav(c) }
                if (item.channels.size > 1 && item.p.isNow(now)) {
                    items += GuidePopup.Entry(act.getString(R.string.sp_channels), header = true)
                    for (o in item.channels.drop(1)) items += e(act.getString(R.string.sp_watch_on, o.name)) { watch(o) }
                }
            }
            is BoardGame -> {
                items += GuidePopup.Entry(gameTitle(item), header = true)
                items += e(act.getString(R.string.sp_game_page)) { act.openGame(item) }
                if (item.secret) items += e(act.getString(R.string.sp_show_score)) { BoardGame.shown += item.game.id; show() }
                val coming = item.channels.firstOrNull { it.prog != null && it.prog.start > now }
                if (coming != null) items += e(act.getString(R.string.g_remind)) { act.toggleReminder(coming.channel, coming.prog!!) }
                for (c in item.channels) items += e(act.getString(R.string.sp_watch_on, c.channel.name)) { act.watchFor(item, c) }
                val sides = sides(item)?.toList() ?: listOfNotNull(item.game.home, item.game.away)
                if (sides.isNotEmpty()) items += GuidePopup.Entry(act.getString(R.string.sp_my_teams), header = true)
                for (s in sides) {
                    val on = SportPrefs.follows(item.game.league, s)
                    items += e(act.getString(if (on) R.string.sp_unfollow else R.string.sp_follow, s.name)) {
                        val now2 = SportPrefs.toggleFollow(item.game.league, s)
                        act.toast(act.getString(if (now2) R.string.sp_followed else R.string.sp_unfollowed, s.name))
                        SportGuide.clear(); SportAlerts.changed(); buildCats(); reload()
                    }
                    if (on && s.id != null) items += e(act.getString(R.string.sp_team_page, s.name)) { act.openTeam(Team(Leagues.family(item.game.league), s.id, s.name, item.game.league), s.logo) }
                }
            }
            is Team -> { act.openTeam(item); return }
            is League -> { act.openTables(item); return }
            is SportEvent -> {
                items += GuidePopup.Entry(item.title, header = true)
                for (c in item.channels) items += e(act.getString(R.string.sp_watch_on, c.name)) { watch(c) }
                val c = item.channel
                items += GuidePopup.Entry(c.name, header = true)
                items += e(act.getString(if (c.fav) R.string.g_fav_remove else R.string.g_fav_add)) { fav(c) }
            }
            else -> return
        }
        popup.open(items)
    }

    private fun closeMenu() {
        if (!popup.isOpen) return
        popup.close()
        rows.requestFocus()
    }

    private fun fav(c: Channel) {
        Repo.toggleFav(c)
        act.toast(act.getString(if (c.fav) R.string.g_fav_added else R.string.g_fav_removed))
    }

    /** Info / Play (the guide's keys): the description card of the focused programme, the page of a game. */
    private fun toggleDesc() {
        if (descCard.isOpen) { closeDesc(); return }
        (rows.focused as? BoardGame)?.let { act.openGame(it); return }
        val item = rows.focused as? SportProg ?: return
        val p = item.p; val now = Time.now()
        val airing = p.isNow(now)
        fun show(d: String?) {
            descCard.show(p.title, Time.hm(p.start) + " — " + Time.hm(p.stop), if (airing) p.progress(now) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(p.stop - now)) else "", d)
        }
        Epg.description(item.channel, p) { show(it) }
    }

    private fun closeDesc() { descCard.hide(); rows.requestFocus() }

    // ---- keys

    private val keys = Keymap.Presser(Keymap.guide) { a, _ -> perform(a) }
    /** the keys of Settings > Remote control > TV guide that Sport follows (the arrows, OK and Back are its own) */
    private val mapped = setOf(Keymap.Key.MENU, Keymap.Key.PLAY, Keymap.Key.INFO, Keymap.Key.STOP, Keymap.Key.RECORD, Keymap.Key.RED,
        Keymap.Key.GREEN, Keymap.Key.YELLOW, Keymap.Key.BLUE, Keymap.Key.BACKSPACE)

    override fun onKey(e: KeyEvent): Boolean {
        if (popup.isOpen) return false
        if (descCard.isOpen) {
            val key = Keymap.guide.keyOf(e.keyCode)
            return key != null && Keymap.guide[key] == Keymap.Act.DESC
        }
        if (state != CONTENT || !rows.isFocused) return false
        val key = Keymap.guide.keyOf(e.keyCode)?.takeIf { it in mapped } ?: return false
        return keys.down(key, e)
    }

    override fun onKeyUp(e: KeyEvent): Boolean {
        if (popup.isOpen || descCard.isOpen || state != CONTENT) return false
        val key = Keymap.guide.keyOf(e.keyCode)?.takeIf { it in mapped } ?: return false
        return keys.up(key, e)
    }

    private fun perform(a: Keymap.Act) {
        val item = rows.focused
        val ch = (item as? SportProg)?.channel ?: (item as? BoardGame)?.channels?.firstOrNull()?.channel
        when (a) {
            Keymap.Act.WATCH -> item?.let { open(it) }
            Keymap.Act.WATCH_START -> (item as? SportProg)?.let { sp ->
                if (sp.p.isNow(Time.now()) && sp.channel.hasCatchup && act.playCatchup(sp.channel, sp.p, Repo.groupOf(sp.channel))) act.push(act.player()) else open(sp)
            } ?: item?.let { open(it) }
            Keymap.Act.EXTERNAL -> ch?.let { c -> act.openExternalGated(Repo.liveUrl(c), c.name, Repo.playlistOf(c), channel = c) }
            Keymap.Act.MENU -> openMenu(item)
            Keymap.Act.DESC -> toggleDesc()
            Keymap.Act.FAV -> ch?.let { fav(it) }
            Keymap.Act.SEARCH -> act.push(SearchScreen(act))
            Keymap.Act.SETTINGS -> SettingsMenu(act).open()
            Keymap.Act.MOVIES -> MenuRail.open(act, MenuRail.MOVIES)
            Keymap.Act.SERIES -> MenuRail.open(act, MenuRail.SERIES)
            Keymap.Act.RECORDINGS -> MenuRail.open(act, MenuRail.RECORDINGS)
            Keymap.Act.MYLIST -> MenuRail.open(act, MenuRail.MYLIST)
            Keymap.Act.TO_PLAYER -> if (act.playing != null) act.push(act.player())
            Keymap.Act.GROUPS -> setState(CATS)
            Keymap.Act.BACK -> onBack()
            Keymap.Act.EXIT -> act.finish()
            else -> {}
        }
    }

    override fun onBack(): Boolean {
        if (popup.isOpen) { closeMenu(); return true }
        if (descCard.isOpen) { closeDesc(); return true }
        return super.onBack()
    }

    /** the wheel has the focus only because there are no cards yet */
    private var waiting = false

    override fun focusContent() {
        waiting = rows.rows.isEmpty()
        val v = if (rows.rows.isEmpty()) gear else last.takeIf { it.visibility == View.VISIBLE } ?: rows
        last = v; v.requestFocus()
    }

    override fun onState() { if (state != CONTENT) last = rows }

    companion object {
        const val ALL = 0
        const val MINE = 1
        const val DAY = 2
        const val SPORT = 3
        const val TABLES = 4
    }
}
