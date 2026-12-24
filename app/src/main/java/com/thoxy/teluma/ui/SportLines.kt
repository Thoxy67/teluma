package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Espn
import com.thoxy.teluma.data.EspnTable
import com.thoxy.teluma.data.Game
import com.thoxy.teluma.data.GameEvent
import com.thoxy.teluma.data.GameMatch
import com.thoxy.teluma.data.GamePlayer
import com.thoxy.teluma.data.GameStat
import com.thoxy.teluma.data.LineUp
import com.thoxy.teluma.data.TableGroup
import com.thoxy.teluma.data.TableRow
import com.thoxy.teluma.feature.BoardGame
import com.thoxy.teluma.feature.GameChannel
import com.thoxy.teluma.util.DrawnView
import com.thoxy.teluma.util.T
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.dp
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.drawUpright
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.picture
import com.thoxy.teluma.util.round
import com.thoxy.teluma.util.textAt
import com.thoxy.teluma.util.textRight
import com.thoxy.teluma.util.tp
import com.thoxy.teluma.util.upright

/** A line of the pages of Sport (a game, a team, the tables), drawn by [SportList]. */
sealed class SportLine {
    class Head(val text: String) : SportLine()
    /** a sentence, on as many lines as it takes */
    class Note(val text: String) : SportLine()
    /** what the page is about, at the top of the touch one ([drawGame]) */
    class Score(val card: BoardGame) : SportLine()
    class Watch(val on: GameChannel, val reason: String, val usual: Boolean) : SportLine()
    class Act(val label: String, val icon: Int, val go: () -> Unit) : SportLine()
    /** a part of the page, shown beside (TV) */
    class Part(val id: String, val label: String) : SportLine()
    class Moment(val e: GameEvent, val what: String) : SportLine()
    /** by half or period: home then away under their numbers */
    class Periods(val home: String, val away: String, val scores: List<Pair<String, String>>, val total: Pair<String, String>) : SportLine()
    class Pitch(val of: LineUp, val team: String, val marks: Boolean) : SportLine()
    /** one player of each side */
    class Players(val home: GamePlayer?, val away: GamePlayer?, val marks: Boolean) : SportLine()
    class Stat(val s: GameStat, val label: String) : SportLine()
    /** the best player of each side at something */
    class Best(val label: String, val home: String, val away: String) : SportLine()
    class Columns(val g: TableGroup) : SportLine()
    class Place(val g: TableGroup, val row: TableRow, val marked: Boolean) : SportLine()
    class Fact(val label: String, val value: String) : SportLine()
    class Card(val card: BoardGame, val status: String) : SportLine()
}

/** The badge of a team in a square of [s]: its picture once there, a disc with its first letter meanwhile. */
class Badges(private val host: View) {
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val disc = fill(0xFF3A3F45.toInt())
    private val letter = tp(12f, Tm.WHITE, true)
    private val dst = RectF()
    fun draw(c: Canvas, logo: String?, name: String, x: Float, y: Float, s: Float) {
        // two sizes only: the same picture serves the cards, the tables and the lists
        val px = if (s > dpf(36f)) 160 else 72
        val b = App.images.get(Espn.small(logo, px), px, px, host)
        if (b != null) {
            val k = minOf(s / b.width, s / b.height)
            val w = b.width * k; val h = b.height * k
            dst.set(x + (s - w) / 2, y + (s - h) / 2, x + (s + w) / 2, y + (s + h) / 2)
            c.picture(b, null, dst, bmp)
        } else {
            c.drawCircle(x + s / 2, y + s / 2, s / 2, disc)
            // no word for a screen reader: the name is written beside
            if (c !is com.thoxy.teluma.util.SpokenCanvas) name.firstOrNull { it.isLetterOrDigit() }?.uppercase()?.let {
                letter.textSize = s * 0.5f
                val w = letter.measureText(it)
                c.textAt(it, x + (s - w) / 2, y + s / 2, letter, w + 1f)
            }
        }
    }
}

/** When a game starts, or how far it is; without what tells its result while it is [BoardGame.secret]. */
fun gameStatus(act: MainActivity, item: BoardGame): String {
    val g = item.game
    fun dayTime(t: Long) = (if (Time.startOfDay(t) != Time.startOfDay(Time.now())) Time.day(t) + " " else "") + Time.hm(t)
    return when {
        g.state == Game.PRE -> if (g.timeValid && !g.allDay) dayTime(g.start) else g.status ?: Time.day(g.start)
        // "FT-Pens", "AET" say a part of it
        g.status == null || item.secret -> act.getString(if (g.state == Game.POST) R.string.sp_final else R.string.sp_live)
        else -> g.status
    }
}

/** The top of a game's page: both badges and names, the score between them, the competition, the state and the ground. */
class GameHead(private val act: MainActivity, host: View) {
    private val badges = Badges(host)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tName = tp(17f, Tm.WHITE).apply { typeface = medium }
    private val tScore = tp(34f, Tm.WHITE).apply { typeface = medium }
    private val tTime = tp(24f, Tm.WHITE).apply { typeface = medium }
    private val tSub = tp(13f, Tm.GREY)
    private val tLive = tp(13f, SportRows.LIVE).apply { typeface = medium }

    private fun mid(c: Canvas, s: String, cx: Float, cy: Float, p: TextPaint, max: Float) {
        val w = minOf(p.measureText(s), max)
        c.textAt(s, cx - w / 2, cy, p, max)
    }

    fun draw(c: Canvas, item: BoardGame, l: Float, t: Float, w: Float) {
        val g = item.game
        val cx = l + w / 2
        val top = listOfNotNull(leagueName(act, item.league).ifEmpty { null }, g.venue).joinToString("  ·  ")
        mid(c, top, cx, t + dpf(14f), tSub, w)
        val s = sides(item)
        if (s == null) {
            mid(c, g.title.substringBefore(" · "), cx, t + dpf(58f), tTime, w)
            mid(c, listOfNotNull(g.title.substringAfter(" · ", "").ifEmpty { null }, gameStatus(act, item)).joinToString("  ·  "), cx, t + dpf(92f), if (g.live) tLive else tSub, w)
            return
        }
        // the score keeps its room, the names share the rest
        val score = if (item.secret) "?  –  ?" else "${s.first.score ?: "0"} – ${s.second.score ?: "0"}"
        val room = maxOf(dpf(150f), tScore.measureText(score) + dpf(8f)).coerceAtMost(w * 0.44f)
        val side = (w - room) / 2
        val size = dpf(64f)
        for ((k, x) in listOf(s.first, s.second).withIndex()) {
            val mx = if (k == 0) l + side / 2 else l + w - side / 2
            badges.draw(c, x.logo, x.name, mx - size / 2, t + dpf(30f), size)
            mid(c, if (tName.measureText(x.name) > side - dpf(8f)) x.short else x.name, mx, t + dpf(112f), tName, side - dpf(8f))
        }
        when {
            g.state == Game.PRE -> {
                mid(c, if (g.timeValid && !g.allDay) Time.hm(g.start) else "–", cx, t + dpf(58f), tTime, room)
                mid(c, Time.day(g.start), cx, t + dpf(88f), tSub, room)
            }
            else -> {
                mid(c, score, cx, t + dpf(58f), tScore, room)
                mid(c, gameStatus(act, item), cx, t + dpf(92f), if (g.live) tLive else tSub, room)
            }
        }
    }

    companion object { val HEIGHT get() = dp(132) }
}

/** [GameHead] as a view of its own, above the two panes of the TV page. */
@SuppressLint("ViewConstructor")
class GameHeadView(private val act: MainActivity) : DrawnView(act) {
    private val head = GameHead(act, this)
    var card: BoardGame? = null
        set(v) { field = v; contentDescription = v?.let { spoken(gameTitle(it), leagueName(act, it.league), gameStatus(act, it), it.game.venue) }; invalidate() }
    override fun onDraw(c: Canvas) { card?.let { head.draw(c, it, 0f, 0f, width.toFloat()) } }
}

/**
 * The lines of a page of Sport. [quiet]: what the focus stands on is only read (the pane beside the menu of the TV
 * page): a veil says where one is instead of the light pill.
 */
@SuppressLint("ViewConstructor")
class SportList(private val act: MainActivity, private val quiet: Boolean) : ListPane(act) {
    var lines: List<SportLine> = emptyList()
        set(v) {
            field = v; notes.clear(); count = v.size; relayoutRows()
            // the remote: off a line that became a title; the finger: the list stays where it was scrolled to
            if (!touch) setFocus(focus)
        }

    private val touch = !act.isTv
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val badges = Badges(this)
    private val head by lazy { GameHead(act, this) }
    private val tT = tp(15f, Tm.WHITE); private val tTF = tp(15f, Tm.BLACK)
    private val tB = tp(15f, Tm.WHITE).apply { typeface = medium }
    private val tS = tp(12.5f, Tm.GREY); private val tSF = tp(12.5f, 0xFF3A3D40.toInt())
    private val tH = tp(13f, T.ACCENT_LIGHT).apply { typeface = medium }
    private val tDim = tp(15f, Tm.DIM)
    private val tLive = tp(12.5f, SportRows.LIVE)
    private val tNum = tp(13.5f, Tm.WHITE); private val tNumB = tp(13.5f, Tm.WHITE).apply { typeface = medium }
    private val tCol = tp(11.5f, Tm.LABEL)
    private val tShirt = tp(12f, 0xFF16301F.toInt()).apply { typeface = medium }
    private val tPlayer = tp(11.5f, Tm.WHITE)
    private val veil = fill(0x1FFFFFFF); private val mark = fill(0x332196F3)
    private val yellow = fill(0xFFF2C230.toInt()); private val red = fill(T.RED); private val green = fill(0xFF4CAF50.toInt())
    private val barA = fill(T.ACCENT); private val barB = fill(0xFF8A9099.toInt())
    private val grass = fill(0xFF1D3B2A.toInt()); private val shirt = fill(0xFFE4E8E5.toInt())
    private val chalk = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(1f); color = 0x40FFFFFF }
    private val dot = fill(0)
    private val path = Path()
    private val icons = HashMap<Int, Drawable?>()
    private val logoBg = fill(M.RAISED); private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = android.graphics.Rect(); private val box = RectF()
    private val cols by lazy { act.getString(R.string.sp_columns).split('|') + "%" }
    private val notes = HashMap<SportLine, StaticLayout>()

    var onLine: ((SportLine) -> Unit)? = null
    var onLineLong: ((SportLine) -> Unit)? = null

    init {
        gap = 0; padH = dp(if (touch) 8 else 0); padV = dp(4); radius = dpf(8f)
        rowH = dp(if (touch) 52 else 44)
        pageKeys = false
        focusPillColor = if (quiet) 0x1FFFFFFF else Tm.FOCUS
        heightOf = { i -> lines.getOrNull(i)?.let { height(it) } ?: rowH }
        // on the pane that is read, every line takes the focus: that is how it scrolls
        focusable = { i -> lines.getOrNull(i)?.let { it !is SportLine.Head && it !is SportLine.Columns && (quiet || active(it)) } ?: false }
        headingOf = { i -> lines.getOrNull(i) is SportLine.Head }
        labelOf = { i -> spokenLine(lines.getOrNull(i)) }
        binder = { c, i, r, f -> lines.getOrNull(i)?.let { draw(c, it, r, f && !quiet) } }
        onClick = { i -> lines.getOrNull(i)?.let { if (active(it)) onLine?.invoke(it) } }
        onLongClick = { i -> lines.getOrNull(i)?.let { onLineLong?.invoke(it) } }
    }

    /** a line that does something */
    private fun active(l: SportLine) = l is SportLine.Watch || l is SportLine.Act || l is SportLine.Part || l is SportLine.Card || (l is SportLine.Place && l.row.id != null)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { if (w != ow) { notes.clear(); relayoutRows() }; super.onSizeChanged(w, h, ow, oh) }

    /** room kept at both sides (a tablet) */
    fun inset(px: Int) { if (padH == px) return; padH = px; notes.clear(); relayoutRows() }

    private fun inner() = (width - 2 * padH - dp(24)).coerceAtLeast(dp(80))

    private fun note(l: SportLine, text: String, p: TextPaint, w: Int) = notes.getOrPut(l) { StaticLayout.Builder.obtain(text, 0, text.length, p, w).setAlignment(Layout.Alignment.ALIGN_NORMAL).build() }

    private fun height(l: SportLine): Int = when (l) {
        is SportLine.Head -> dp(40)
        is SportLine.Note -> note(l, l.text, tS, inner()).height + dp(20)
        is SportLine.Score -> GameHead.HEIGHT + dp(8)
        is SportLine.Watch -> dp(if (touch) 64 else 56)
        is SportLine.Act, is SportLine.Part -> rowH
        is SportLine.Moment -> if (l.e.kind == GameEvent.Kind.SCORE) maxOf(note(l, l.e.who, tT, sentenceW()).height + dp(16), dp(44)) else dp(48)
        is SportLine.Periods -> dp(84)
        is SportLine.Pitch -> if (l.of.rows.isEmpty()) 0 else if (touch) (width - 2 * padH).coerceIn(dp(300), dp(460)) else dp(350)
        is SportLine.Players -> dp(34)
        is SportLine.Stat -> dp(50)
        is SportLine.Best -> dp(50)
        is SportLine.Columns -> dp(30)
        is SportLine.Place -> dp(if (touch) 46 else 40)
        is SportLine.Fact -> dp(40)
        is SportLine.Card -> dp(68)
    }

    private fun sentenceW() = (inner() - dp(76)).coerceAtLeast(dp(80))

    private fun icon(id: Int) = icons.getOrPut(id) { act.getDrawable(id)?.mutate() }

    /** [textRight] for a text that may be too long */
    private fun end(c: Canvas, s: String?, right: Float, cy: Float, p: TextPaint, max: Float) {
        if (s.isNullOrEmpty() || max <= 0) return
        c.textRight(TextUtils.ellipsize(s, p, max, TextUtils.TruncateAt.END).toString(), right, cy, p)
    }

    private fun mid(c: Canvas, s: String?, cx: Float, cy: Float, p: TextPaint, max: Float) {
        if (s.isNullOrEmpty()) return
        val w = minOf(p.measureText(s), max)
        c.textAt(s, cx - w / 2, cy, p, max)
    }

    private fun draw(c: Canvas, l: SportLine, r: RectF, f: Boolean) {
        val x = r.left + dpf(12f); val e = r.right - dpf(12f); val cy = r.centerY()
        val main = if (f) tTF else tT; val sub = if (f) tSF else tS
        when (l) {
            is SportLine.Head -> c.textAt(l.text, x, r.bottom - dpf(13f), tH, e - x)
            is SportLine.Note -> layout(c, note(l, l.text, tS, inner()), x, r.top + dpf(10f))
            is SportLine.Score -> head.draw(c, l.card, r.left, r.top + dpf(4f), r.width())
            is SportLine.Watch -> {
                val h = dpf(40f); val w = dpf(56f)
                c.channelLogo(l.on.channel.logo, r.left + dpf(8f), cy - h / 2, w, h, this, logoBg, bmp, dst, box)
                val tx = r.left + dpf(8f) + w + dpf(12f)
                val star = l.usual
                val tw = e - tx - if (star) dpf(28f) else 0f
                c.textAt(l.on.channel.name, tx, cy - dpf(10f), main, tw)
                c.textAt(l.reason, tx, cy + dpf(11f), if (!f && l.on.seen == GameMatch.SURE) tLive else sub, tw)
                if (star) c.drawIcon(icon(R.drawable.ic_check_circle), e - dpf(20f), cy - dpf(10f), dpf(20f), if (f) Tm.BLACK else T.ACCENT_LIGHT)
            }
            is SportLine.Act -> {
                c.drawIcon(icon(l.icon), x, cy - dpf(11f), dpf(22f), if (f) Tm.BLACK else Tm.ICON)
                c.textAt(l.label, x + dpf(36f), cy, main, e - x - dpf(36f))
            }
            is SportLine.Part -> {
                c.textAt(l.label, x, cy, main, e - x - dpf(28f))
                c.drawIcon(icon(R.drawable.ic_chevron_right), e - dpf(20f), cy - dpf(10f), dpf(20f), if (f) Tm.BLACK else Tm.DIM)
            }
            is SportLine.Moment -> moment(c, l, r)
            is SportLine.Periods -> periods(c, l, r)
            is SportLine.Pitch -> if (l.of.rows.isNotEmpty()) pitch(c, l, r)
            is SportLine.Players -> {
                l.home?.let { player(c, it, x, e - (r.width() / 2), cy, l.marks) }
                l.away?.let { player(c, it, r.centerX() + dpf(12f), e, cy, l.marks) }
            }
            is SportLine.Stat -> {
                val hw = r.width() / 4
                c.textAt(l.s.home, x, r.top + dpf(18f), tNumB, hw)
                mid(c, l.label, r.centerX(), r.top + dpf(18f), tS, r.width() / 2)
                end(c, l.s.away, e, r.top + dpf(18f), tNumB, hw)
                val y = r.bottom - dpf(14f); val h = dpf(3f); val gapW = dpf(3f)
                val cut = x + (e - x) * l.s.share.coerceIn(0.02f, 0.98f)
                c.round(x, y - h, cut - gapW / 2, y + h, h, barA)
                c.round(cut + gapW / 2, y - h, e, y + h, h, barB)
            }
            is SportLine.Best -> {
                val half = r.width() / 2 - dpf(20f)
                mid(c, l.label, r.centerX(), r.top + dpf(14f), tS, r.width() / 2)
                c.textAt(l.home, x, r.top + dpf(35f), tT, half)
                end(c, l.away, e, r.top + dpf(35f), tT, half)
            }
            is SportLine.Columns -> {
                c.textAt(l.g.name, x, cy, tH, tableName(l.g, r) + dpf(50f))
                var cx = e
                for (i in shown(l.g, r).reversed()) { c.textRight(cols.getOrNull(l.g.columns[i].ordinal), cx, cy, tCol); cx -= colW() }
            }
            is SportLine.Place -> place(c, l, r)
            is SportLine.Fact -> {
                val lw = minOf(tS.measureText(l.label), r.width() * 0.4f)
                c.textAt(l.label, x, cy, tS, lw + 1f)
                c.textAt(l.value, x + lw + dpf(16f), cy, tT, e - x - lw - dpf(16f))
            }
            is SportLine.Card -> card(c, l, r)
        }
    }

    private fun layout(c: Canvas, s: StaticLayout, x: Float, y: Float) { c.save(); c.translate(x, y); s.drawUpright(c); c.restore() }

    // ---- what happened

    private fun moment(c: Canvas, l: SportLine.Moment, r: RectF) {
        val ev = l.e
        val score = ev.score?.let { "${it.first} – ${it.second}" }
        val x = r.left + dpf(12f)
        if (ev.kind == GameEvent.Kind.SCORE) {
            // the feed's own sentence: the score, then the words
            mid(c, score, x + dpf(30f), r.centerY() - if (ev.clock != null) dpf(8f) else 0f, tNumB, dpf(64f))
            ev.clock?.let { mid(c, it, x + dpf(30f), r.centerY() + dpf(10f), tCol, dpf(64f)) }
            val s = note(l, ev.who, tT, sentenceW())
            layout(c, s, x + dpf(76f), r.centerY() - s.height / 2f)
            return
        }
        val cx = r.centerX()
        mid(c, ev.clock, cx, if (score != null) r.centerY() - dpf(9f) else r.centerY(), tS, dpf(56f))
        mid(c, score, cx, r.centerY() + dpf(9f), tNumB, dpf(56f))
        val half = r.width() / 2 - dpf(32f) - dpf(26f) - dpf(12f)
        val left = ev.home != false
        val ix = if (left) cx - dpf(32f) - dpf(16f) else cx + dpf(32f)
        sign(c, ev.kind, ix, r.centerY() - dpf(8f), dpf(16f))
        val second = if (ev.other != null) l.what + "  ·  " + ev.other else l.what
        if (left) {
            end(c, ev.who, ix - dpf(10f), r.centerY() - dpf(9f), tT, half)
            end(c, second, ix - dpf(10f), r.centerY() + dpf(10f), tS, half)
        } else {
            c.textAt(ev.who, ix + dpf(26f), r.centerY() - dpf(9f), tT, half)
            c.textAt(second, ix + dpf(26f), r.centerY() + dpf(10f), tS, half)
        }
    }

    private fun arrow(c: Canvas, up: Boolean, x: Float, y: Float, s: Float) {
        path.rewind()
        if (up) { path.moveTo(x, y + s); path.lineTo(x + s, y + s); path.lineTo(x + s / 2, y) } else { path.moveTo(x, y); path.lineTo(x + s, y); path.lineTo(x + s / 2, y + s) }
        path.close()
        c.drawPath(path, if (up) green else red)
    }

    private fun sign(c: Canvas, k: GameEvent.Kind, x: Float, y: Float, s: Float) {
        when (k) {
            GameEvent.Kind.YELLOW -> c.round(x + s * 0.18f, y, x + s * 0.82f, y + s, dpf(2f), yellow)
            GameEvent.Kind.RED -> c.round(x + s * 0.18f, y, x + s * 0.82f, y + s, dpf(2f), red)
            GameEvent.Kind.SUB -> { arrow(c, true, x, y + s * 0.2f, s * 0.45f); arrow(c, false, x + s * 0.55f, y + s * 0.35f, s * 0.45f) }
            else -> c.drawIcon(icon(R.drawable.ic_sport_outline), x, y, s, if (k == GameEvent.Kind.MISSED || k == GameEvent.Kind.OWN_GOAL) T.RED else Tm.WHITE)
        }
    }

    private fun periods(c: Canvas, l: SportLine.Periods, r: RectF) {
        val x = r.left + dpf(12f); val e = r.right - dpf(12f)
        // extra innings: the last ones, the total says the rest
        val name = r.width() * 0.34f
        val n = minOf(l.scores.size, ((e - x - name) / dpf(26f)).toInt() - 1).coerceAtLeast(0)
        val from = l.scores.size - n
        val ys = floatArrayOf(r.top + dpf(14f), r.top + dpf(38f), r.top + dpf(64f))
        c.textAt(l.home, x, ys[1], tT, name); c.textAt(l.away, x, ys[2], tT, name)
        c.textRight(l.total.first, e, ys[1], tNumB); c.textRight(l.total.second, e, ys[2], tNumB)
        for (i in 0 until n) {
            val px = e - (n - i) * dpf(26f)
            c.textRight((from + i + 1).toString(), px, ys[0], tCol)
            c.textRight(l.scores[from + i].first, px, ys[1], tNum); c.textRight(l.scores[from + i].second, px, ys[2], tNum)
        }
    }

    // ---- the line-ups

    private fun player(c: Canvas, p: GamePlayer, x: Float, right: Float, cy: Float, marks: Boolean) {
        c.textAt(p.number, x, cy, tS, dpf(24f))
        val moved = marks && (p.left || p.entered)
        val name = p.name + if (p.captain) " (C)" else ""
        val max = right - x - dpf(30f) - if (moved) dpf(16f) else 0f
        c.textAt(name, x + dpf(30f), cy, tT, max)
        if (moved) arrow(c, p.entered && !p.left, x + dpf(34f) + minOf(tT.measureText(name), max), cy - dpf(5f), dpf(10f))
    }

    /** Eleven players as their formation places them, the goalkeeper at the bottom. A pitch has its left on the left in every language. */
    private fun pitch(c: Canvas, l: SportLine.Pitch, r: RectF) = c.upright(r.left, r.right) {
        val t = r.top + dpf(4f); val b = r.bottom - dpf(4f); val lft = r.left + dpf(8f); val rgt = r.right - dpf(8f)
        c.round(lft, t, rgt, b, dpf(10f), grass)
        val cx = r.centerX(); val w = rgt - lft
        c.drawLine(lft, t + dpf(1f), rgt, t + dpf(1f), chalk)
        c.drawArc(cx - w * 0.12f, t - w * 0.12f, cx + w * 0.12f, t + w * 0.12f, 0f, 180f, false, chalk)
        c.drawRect(cx - w * 0.22f, b - (b - t) * 0.17f, cx + w * 0.22f, b, chalk)
        c.drawRect(cx - w * 0.1f, b - (b - t) * 0.07f, cx + w * 0.1f, b, chalk)
        val rows = l.of.rows
        val step = (b - t) / rows.size
        val rad = minOf(dpf(13f), step * 0.26f)
        for ((i, row) in rows.withIndex()) {
            val y = b - step * (i + 0.5f) - dpf(7f)
            val cw = w / row.size
            for ((j, p) in row.withIndex()) {
                val px = lft + cw * (j + 0.5f)
                c.drawCircle(px, y, rad, shirt)
                mid(c, p.number, px, y, tShirt, rad * 2)
                // "K. Mbappé": the name alone when the line is full
                val name = p.name.let { n -> if (tPlayer.measureText(n) > cw - dpf(4f)) n.substringAfter(". ") else n } + if (p.captain) " (C)" else ""
                mid(c, name, px, y + rad + dpf(9f), tPlayer, cw - dpf(2f))
                if (l.marks && p.left) arrow(c, false, px + rad * 0.7f, y - rad, dpf(9f))
            }
        }
    }

    // ---- the tables

    private fun colW() = dpf(if (touch) 33f else 40f)
    /** the columns there is room for: a name needs some, and on a phone the wins and losses give it theirs */
    private fun shown(g: TableGroup, r: RectF): List<Int> {
        val all = g.columns.indices.toList()
        if (r.width() - dpf(24f) - dpf(60f) - all.size * colW() >= dpf(120f)) return all
        val less = setOf(EspnTable.Col.WON, EspnTable.Col.DRAWN, EspnTable.Col.LOST, EspnTable.Col.OVERTIME)
        return all.filter { g.columns[it] !in less }.ifEmpty { all }
    }
    private fun tableName(g: TableGroup, r: RectF) = r.width() - dpf(24f) - dpf(60f) - shown(g, r).size * colW()

    private fun place(c: Canvas, l: SportLine.Place, r: RectF) {
        val x = r.left + dpf(12f); val e = r.right - dpf(12f); val cy = r.centerY()
        if (l.marked) c.round(r.left, r.top + dpf(1f), r.right, r.bottom - dpf(1f), radius, mark)
        l.row.color?.let { dot.color = it; c.round(r.left + dpf(3f), r.top + dpf(9f), r.left + dpf(6f), r.bottom - dpf(9f), dpf(2f), dot) }
        c.textAt(l.row.rank, x, cy, tS, dpf(24f))
        var nx = x + dpf(28f)
        if (l.row.id != null) { badges.draw(c, l.row.logo, l.row.name, nx, cy - dpf(11f), dpf(22f)); nx += dpf(32f) }
        c.textAt(l.row.name, nx, cy, if (l.marked) tB else tT, x + dpf(60f) + tableName(l.g, r) - nx - dpf(6f))
        var cx = e
        for (i in shown(l.g, r).reversed()) {
            val col = l.g.columns[i]
            c.textRight(l.row.cells[i], cx, cy, if (col == EspnTable.Col.POINTS || col == EspnTable.Col.PCT) tNumB else tNum)
            cx -= colW()
        }
    }

    // ---- a game among others

    private fun card(c: Canvas, l: SportLine.Card, r: RectF) {
        val it = l.card; val g = it.game
        val x = r.left + dpf(12f); val e = r.right - dpf(12f)
        val w = dpf(104f)
        c.textAt(l.status, x, r.centerY() - dpf(11f), if (g.live) tLive else tS, w - dpf(8f))
        c.textAt(leagueName(act, it.league), x, r.centerY() + dpf(11f), tCol, w - dpf(8f))
        val s = sides(it) ?: run { c.textAt(g.title, x + w, r.centerY(), tT, e - x - w); return }
        val scored = g.state != Game.PRE && !it.secret
        for ((k, side) in listOf(s.first, s.second).withIndex()) {
            val y = r.centerY() + if (k == 0) -dpf(14f) else dpf(14f)
            badges.draw(c, side.logo, side.name, x + w, y - dpf(10f), dpf(20f))
            c.textAt(side.name, x + w + dpf(30f), y, if (scored && side.winner) tB else tT, e - x - w - dpf(66f))
            if (scored) c.textRight(side.score ?: "", e, y, if (side.winner) tNumB else tNum)
        }
    }

    /** For a screen reader, what the drawn words alone would leave unclear; null: the words. */
    private fun spokenLine(l: SportLine?): String? = when (l) {
        is SportLine.Score -> spoken(gameTitle(l.card), leagueName(act, l.card.league), gameStatus(act, l.card), l.card.game.venue)
        is SportLine.Moment -> spoken(l.e.clock, l.what, l.e.who, l.e.other, l.e.score?.let { "${it.first} – ${it.second}" })
        is SportLine.Pitch -> l.team + " " + (l.of.formation ?: "") + ": " + l.of.starters.joinToString(", ") { listOfNotNull(it.number, it.name).joinToString(" ") }
        is SportLine.Card -> spoken(gameTitle(l.card), leagueName(act, l.card.league), l.status)
        is SportLine.Place -> spoken(l.row.rank, l.row.name, l.g.columns.indices.joinToString(", ") { i -> (cols.getOrNull(l.g.columns[i].ordinal) ?: "") + " " + l.row.cells[i] })
        else -> null
    }
}
