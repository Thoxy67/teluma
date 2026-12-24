package com.thoxy.teluma.ui

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Epg
import com.thoxy.teluma.data.Group
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.data.Vod
import com.thoxy.teluma.util.Time
import com.thoxy.teluma.util.drawIcon
import com.thoxy.teluma.util.dpf
import com.thoxy.teluma.util.fill
import com.thoxy.teluma.util.style
import com.thoxy.teluma.util.visible

/** [scope]: null = everything, else [Vod.MOVIE] or [Vod.SERIES] (the search button of those sections). */
fun SearchScreen(act: MainActivity, scope: Int? = null): Screen = if (!act.isTv) MobileSearchScreen(act, scope) else TvSearchScreen(act, scope)

/** The round microphone of the search bar: light, 62 dp while focused, 52 dp otherwise. */
@SuppressLint("ViewConstructor")
private class Orb(act: MainActivity, private val click: () -> Unit) : View(act) {
    private val mic = act.getDrawable(R.drawable.ic_mic)!!.mutate()
    private val on = fill(0xFFDADADA.toInt())
    private val off = fill(0xFFCCCCCC.toInt())
    private val blue = fill(0xFF2196F3.toInt())
    var onDir: ((Int) -> Unit)? = null
    /** listening: blue disc, white microphone, full size */
    var listening = false
        set(v) { field = v; invalidate() }

    init { isFocusable = true; defaultFocusHighlightEnabled = false }

    override fun onDraw(c: Canvas) {
        val f = isFocused
        val r = if (f || listening) width / 2f else width * 52f / 124f
        c.drawCircle(width / 2f, height / 2f, r, if (listening) blue else if (f) on else off)
        val s = r * 2 * 0.47f
        c.drawIcon(mic, (width - s) / 2f, (height - s) / 2f, s, if (listening) Tm.WHITE else 0xFF4D4D4D.toInt())
    }

    override fun onFocusChanged(gain: Boolean, direction: Int, r: android.graphics.Rect?) { super.onFocusChanged(gain, direction, r); invalidate() }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean = when (k) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { onDir?.invoke(k); true }
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (e.repeatCount == 0) click(); true }
        else -> super.onKeyDown(k, e)
    }
}

/**
 * Search: microphone, text field and settings wheel on one line; the field is light while the line has the focus.
 * Under them the search history (chips) with its bin, or the results once something is typed: channels,
 * programmes (channels, their programmes and the description), movies and series. With "voice search" on, the
 * microphone listens as soon as the screen opens.
 */
class TvSearchScreen(act: MainActivity, private val scope: Int?) : Screen(act) {
    private val root = FrameLayout(act)
    override val view: View get() = root
    private val orb = Orb(act) { voice() }
    private val input = EditText(act)
    /** the keyboard of the system is up over the screen */
    private fun keyboardShown() = android.os.Build.VERSION.SDK_INT >= 30 && input.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
    private val field = FrameLayout(act)
    private val fieldBg = GradientDrawable().apply { cornerRadius = rpf(12f) }
    private val gear = IconButton(act, R.drawable.ic_settings) { settings() }
    private val histTitle = TextView(act).apply { style(14f, Tm.DIM); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); maxLines = 1; gravity = Gravity.CENTER_VERTICAL }
    private val bin = IconButton(act, R.drawable.ic_delete) { clearHistory() }
    private var past: List<String> = emptyList()
    private val chips = SearchChips(act)
    private val histEmpty = emptyText(act)
    private val results = SearchResults(act)
    private val none = emptyText(act)
    private var gen = 0
    /** the search running on App.io: cancelled by the next one and when the screen goes, so its scan of the guide stops */
    private var signal: android.os.CancellationSignal? = null
    private var query = ""
    private var inResults = false
    private var listened = false
    /** the focus comes back to the field from the results: the reference leaves the keyboard down then */
    private var quietFocus = false
    /** channels of the results, as their cards */
    private var shownChannels: List<Channel> = emptyList()
    /** long OK or Menu on a channel: Add to favourites / Open in external player under the card (reference) */
    private val chMenu = OptionsMenu(act)
    private val run = Runnable { search(input.text.toString().trim()) }

    init {
        root.setBackgroundColor(Tm.BG)
        root.addView(orb, at(102, 46, 124, 124))
        field.background = fieldBg
        input.apply {
            setSingleLine(); style(18f, Tm.BLACK)
            background = null; setPadding(rp(48), 0, rp(48), 0); gravity = Gravity.CENTER_VERTICAL
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            defaultFocusHighlightEnabled = false
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { App.main.removeCallbacks(run); App.main.postDelayed(run, 350) }
            })
            setOnEditorActionListener { _, _, _ -> remember(text.toString().trim()); below(); true }
            setOnKeyListener { _, k, e ->
                if (e.action != KeyEvent.ACTION_DOWN) false else when (k) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (selectionStart <= 0) { orb.requestFocus(); true } else false
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (selectionEnd >= length()) { gear.requestFocus(); true } else false
                    KeyEvent.KEYCODE_DPAD_DOWN -> { below(); true }
                    // reference: Up from the field goes to the microphone, and does nothing while the keyboard shows
                    KeyEvent.KEYCODE_DPAD_UP -> { if (!keyboardShown()) orb.requestFocus(); true }
                    else -> false
                }
            }
        }
        // the reference opens the keyboard as soon as the field gets the focus
        input.setOnFocusChangeListener { v, f ->
            if (f && !quietFocus) v.post { act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(v, 0) }
            quietFocus = false
        }
        field.addView(input, FrameLayout.LayoutParams(-1, -1))
        root.addView(field, at(356, 52, 1200, 112))
        root.addView(gear, at(1792, 64, 80, 80))
        root.addView(histTitle, at(384, 248, -2, 38))
        root.addView(bin, at(1472, 227, 80, 80))
        root.addView(chips, at(0, 302, -1, 778))
        root.addView(histEmpty, at(0, 662, -1, 43))
        root.addView(results, FrameLayout.LayoutParams(-1, -1).apply { topMargin = rp(164) })
        root.addView(none, at(0, 519, -1, 43))
        histTitle.text = act.getString(R.string.v_search_history)
        histEmpty.text = act.getString(R.string.v_no_history); histEmpty.setTextColor(Tm.FAINT)
        none.text = act.getString(R.string.v_no_results)

        chips.onClick = { i -> past.getOrNull(i)?.let { q -> input.setText(q); input.setSelection(q.length); App.main.removeCallbacks(run); search(q, focus = true) } }
        chips.onUp = { bin.requestFocus() }

        orb.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_RIGHT -> input.requestFocus(); KeyEvent.KEYCODE_DPAD_DOWN -> below() } }
        gear.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_LEFT -> input.requestFocus(); KeyEvent.KEYCODE_DPAD_DOWN -> below() } }
        bin.onDir = { d -> when (d) { KeyEvent.KEYCODE_DPAD_UP -> orb.requestFocus(); KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> if (past.isNotEmpty()) chips.requestFocus() } }
        results.onUp = { inResults = false; quietFocus = true; input.requestFocus() }
        root.addView(chMenu, FrameLayout.LayoutParams(rp(396), rp(176)))
        chMenu.onClose = { closeChMenu() }
        chMenu.onPick = { i -> val a = menuActions.getOrNull(i); closeChMenu(); a?.invoke() }
        results.channels.onMenu = { openChMenu() }
        results.programs.onMenu = { openProgMenu() }
        results.vod.onMenu = { r, i -> openVodMenu(r.cards.getOrNull(i)) }
        results.vod.cardsTop = 82.5f
        results.vod.onClick = { r, i -> @Suppress("UNCHECKED_CAST") (r.cards[i].tag as? (() -> Unit))?.let { remember(query); inResults = true; it() } }
        results.programs.onPlay = { c, p -> remember(query); inResults = true; if (p == null) openChannel(c, allGroup()) else openProgram(c, p, allGroup()) }
        results.programs.onFocusChange = { showProgram() }
        // the focus moving between the pieces of the screen changes the bar and the history
        // listening stops once the focus leaves the microphone (reference)
        // (taken off with the screen: the window would keep it, and every search screen opened, for the whole session)
        val onFocus = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> if (!orb.isFocused && orb.listening) stopListening(); paint() }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnGlobalFocusChangeListener(onFocus)
            override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnGlobalFocusChangeListener(onFocus)
        })
        hint()
        showHistory()
        paint()
    }

    private fun allGroup() = Repo.groups.firstOrNull { it.special == Group.ALL }

    /** Light bar while the microphone or the field has the focus; the history lit while it has it. */
    private fun paint() {
        val bar = orb.isFocused || input.isFocused
        fieldBg.setColor(if (bar) 0xFFB9BABA.toInt() else 0xFF414446.toInt())
        input.setTextColor(if (bar) Tm.BLACK else Tm.GREY)
        input.setHintTextColor(if (bar) 0xFF7D7E7E.toInt() else 0xFF8A8C8D.toInt())
        hint()
        val hist = chips.isFocused || bin.isFocused
        chips.active = hist
        histTitle.setTextColor(if (hist) Tm.WHITE else Tm.DIM)
        bin.tint = if (hist) Tm.ICON else Tm.FAINT
        // reference: the programmes (and their description) at 40 % while the focus is elsewhere
        val progs = results.programs.isFocused || results.programs.looksFocused || results.desc.hasFocus()
        results.programs.alpha = if (progs) 1f else 0.4f; results.desc.alpha = if (progs) 1f else 0.4f
        results.invalidate()
    }

    private fun hint() {
        // "say your search" only while the microphone has the focus
        val voice = App.prefs.searchVoice && orb.isFocused
        val where = when (scope) { Vod.MOVIE -> act.getString(R.string.movies); Vod.SERIES -> act.getString(R.string.series); else -> null }
        val h = if (where != null) act.getString(if (voice) R.string.v_search_speak_in else R.string.v_search_in, where)
        else act.getString(if (voice) R.string.v_search_speak else R.string.v_search)
        if (input.hint?.toString() != h) input.hint = h
    }

    /** What Down reaches from the search bar: the results, else the history, else its bin. */
    private fun below() {
        when {
            results.visibility == View.VISIBLE && !results.isEmpty -> { inResults = true; results.focusCurrent() }
            chips.visibility == View.VISIBLE && past.isNotEmpty() -> chips.requestFocus()
            bin.visibility == View.VISIBLE -> bin.requestFocus()
        }
    }

    private fun showHistory() {
        val typed = query.isNotEmpty()
        val on = !typed && App.prefs.searchHistory
        past = if (on) App.prefs.searchPast else emptyList()
        chips.items = past
        histTitle.visible(on); bin.visible(on); chips.visible(on); histEmpty.visible(on && past.isEmpty())
        results.visible(typed)
        if (!typed) none.visible(false)
    }

    private fun remember(q: String) {
        if (q.length < 2) return
        App.prefs.searchPast = listOf(q) + App.prefs.searchPast.filter { !it.equals(q, ignoreCase = true) }
    }

    private fun clearHistory() {
        if (past.isEmpty()) return
        act.confirm2(act.getString(R.string.v_clear_history_q), null, act.getString(R.string.p_clear), act.getString(R.string.v_cancel)) {
            App.prefs.searchPast = emptyList(); showHistory(); orb.requestFocus()
        }
    }

    private var recognizer: android.speech.SpeechRecognizer? = null

    private fun heard(said: String) { input.setText(said); input.setSelection(said.length); App.main.removeCallbacks(run); search(said, focus = true) }

    /** The reference listens in the app (blue microphone); without a recognition service the system screen is used. */
    private fun voice() {
        if (orb.listening) { stopListening(); return }
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(act)) { act.voiceSearch(input.hint.toString()) { heard(it) }; return }
        act.withPermission(android.Manifest.permission.RECORD_AUDIO) { ok -> if (ok) listen() }
    }

    private fun listen() {
        val r = recognizer ?: android.speech.SpeechRecognizer.createSpeechRecognizer(act).also { recognizer = it }
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) { orb.listening = false }
            override fun onResults(results: android.os.Bundle?) {
                orb.listening = false
                results?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { heard(it) }
            }
            override fun onPartialResults(partialResults: android.os.Bundle?) {
                partialResults?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { input.setText(it) }
            }
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
        })
        orb.listening = true
        try {
            r.startListening(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        } catch (_: Throwable) { orb.listening = false }
    }

    private fun stopListening() { orb.listening = false; try { recognizer?.cancel() } catch (_: Throwable) {} }

    private fun settings() {
        val p = App.prefs
        fun sw(label: Int, get: () -> Boolean, set: (Boolean) -> Unit) = MenuItem(act.getString(label), keepOpen = true, switch = get()) { set(!get()) }
        fun items() = listOf(
            sw(R.string.v_search_voice, { p.searchVoice }) { p.searchVoice = it; hint() },
            sw(R.string.v_search_show_history, { p.searchHistory }) { p.searchHistory = it; showHistory() },
            sw(R.string.v_search_fav_first, { p.searchFavFirst }) { p.searchFavFirst = it },
            sw(R.string.v_search_past, { p.searchPastNoCatchup }) { p.searchPastNoCatchup = it },
            sw(R.string.v_search_stay, { p.searchStay }) { p.searchStay = it },
        )
        inResults = false
        SidePanel(act, act.getString(R.string.v_search), items(), builder = ::items).show()
    }

    private fun showProgram() {
        val c = results.programs.focusedChannel; val p = results.programs.focusedProgram
        val d = results.desc
        if (c == null || p == null) { d.hide(); return }
        val now = Time.now()
        val airing = p.isNow(now)
        fun show(text: String?) {
            if (results.programs.focusedProgram !== p) return
            d.show(p.title, results.programs.when_(p), if (airing) p.progress(now) else -1f,
                if (airing) act.getString(R.string.minutes, Time.minutes(p.stop - now)) else "", text, focus = false,
                archive = c.hasCatchup && p.stop <= now && p.stop > now - c.catchupDays * 86_400_000L)
        }
        show(null)
        Epg.description(c, p) { show(it) }
    }

    private fun search(q: String, focus: Boolean = false) {
        val pl = Repo.playlist ?: return
        query = if (q.length < 2) "" else q
        val g = ++gen
        signal?.cancel(); signal = null
        if (query.isEmpty()) { results.set(false, false, false); showHistory(); return }
        val sig = android.os.CancellationSignal().also { signal = it }
        val chans = Repo.channels
        val all = allGroup()
        App.io.execute { try {
            // the reference's matching: each word of the query begins a word of the name (SearchMatch)
            val terms = com.thoxy.teluma.data.SearchMatch.words(q)
            val now = Time.now()
            var chItems: List<CardStrip.Item> = emptyList()
            var shownCh: List<Channel> = emptyList()
            var blocks: List<ProgramsBlock.Entry> = emptyList()
            if (scope == null) {
                // the reference lists the channels found by name (the favourites first when the setting asks)
                val matches = chans.filter { com.thoxy.teluma.data.SearchMatch.matches(it.name, terms) }.sortedBy { it.name.lowercase() }
                val shown = (if (App.prefs.searchFavFirst) matches.sortedByDescending { it.fav } else matches).take(60)
                shownCh = shown
                // the programmes on air straight from the guide store: the cache only holds the channels seen so far
                val guide = App.db.programs(pl.id, shown.map { it.epg }.filter { it.isNotEmpty() }.distinct())
                chItems = shown.map { c ->
                    val shift = c.epgOffset * 60_000L
                    val p = guide[c.epg]?.let { l -> Epg.find(l, now - shift) }?.let { Program(it.start + shift, it.stop + shift, it.title) }
                    CardStrip.Item(logo = c.logo, name = c.name, sub = p?.title ?: act.getString(R.string.g_no_info), progress = p?.progress(now) ?: -1f) { openChannel(c, all) }
                }
                val byEpg = chans.groupBy { it.epg }
                val found = LinkedHashMap<Channel, ArrayList<Program>>()
                val ms = Epg.maxShift(chans)
                for ((key, raw) in App.db.searchProgramsWords(pl.id, terms, now - 7 * 86_400_000L - ms, now, limit = 3000, signal = sig)) {
                    val c = Epg.ownerOf(byEpg[key]) ?: continue
                    // the times the guide shows, and the hour the archive is asked for
                    val p = Epg.shifted(raw, c)
                    if (p.stop <= now && !c.hasCatchup && !App.prefs.searchPastNoCatchup) continue
                    // a catch-up channel: past programmes that started inside its archive only
                    if (p.stop <= now && c.hasCatchup && p.start < now - c.catchupDays * 86_400_000L) continue
                    found.getOrPut(c) { ArrayList() } += p
                }
                blocks = found.entries.sortedBy { it.key.name.lowercase() }.map { ProgramsBlock.Entry(it.key, it.value.sortedBy { p -> p.start }) }
            }
            // Teluma addition: the Jellyfin accounts that are on are searched too
            val vods = (listOf(pl) + Repo.activePlaylists().filter { it.isJellyfin && it.id != pl.id }).flatMap { p -> App.db.searchVodWords(p.id, terms, limit = 1000, signal = sig) }
            val byCard = java.util.IdentityHashMap<Card, Vod>()
            fun cards(l: List<Vod>) = l.map { v -> Card(if (v.kind == Vod.EPISODE) v.series ?: v.name else v.name, v.img, VodHeader.rating(v.rating),
                { act.push(if (v.kind == Vod.MOVIE) MovieScreen(act, v) else SeriesScreen(act, v)) }).also { byCard[it] = v } }
            val rows = ArrayList<CardRows.Row>()
            val movies = vods.filter { it.kind == Vod.MOVIE }; val series = vods.filter { it.kind != Vod.MOVIE }
            if (scope != Vod.SERIES && movies.isNotEmpty()) rows += CardRows.Row(act.getString(R.string.v_movies), cards(movies), poster = true)
            if (scope != Vod.MOVIE && series.isNotEmpty()) rows += CardRows.Row(act.getString(R.string.v_series), cards(series), poster = true)
            App.main.post {
                if (g != gen) return@post
                results.channels.items = chItems; results.channels.focus = 0; shownChannels = shownCh; cardVods = byCard
                results.programs.entries = blocks
                results.vod.rows = rows; results.vod.focusRow(0)
                results.set(chItems.isNotEmpty(), blocks.isNotEmpty(), rows.isNotEmpty())
                showProgram()
                showHistory()
                none.visible(results.isEmpty)
                if (focus && !results.isEmpty) { inResults = true; results.focusCurrent() }
            }
        } catch (_: android.os.OperationCanceledException) {
            // a later search (or the screen closing) cancelled this one: nothing to show
        } }
    }

    /** multi-view > Search and add: the channel chosen goes to a new screen instead of playing */
    var pickChannel: ((Channel) -> Unit)? = null

    private fun openChannel(c: Channel, g: Group?) {
        pickChannel?.let { pick -> act.pop(); pick(c); return }
        act.playChannel(c, g)
        // unless Settings say to stay here, Back from the channel goes to the guide
        if (App.prefs.searchStay) act.push(act.player()) else act.replace(act.player())
    }

    private fun openProgram(c: Channel, p: Program, g: Group?) {
        val now = Time.now()
        if (pickChannel != null) { openChannel(c, g); return }
        if (p.stop <= now) { if (act.playCatchup(c, p, g)) act.push(act.player()) }
        else if (p.start <= now) openChannel(c, g)
        else act.toggleReminder(c, p)
    }

    private fun openChMenu() {
        val c = shownChannels.getOrNull(results.channels.focus) ?: return
        chMenu.labels = listOf(act.getString(if (c.fav) R.string.g_fav_remove else R.string.g_fav_add), act.getString(R.string.g_external))
        menuActions = listOf({ Repo.toggleFav(c) }, { act.openExternalGated(Repo.liveUrl(c), c.name, Repo.playlistOf(c)) })
        val loc = IntArray(2); val base = IntArray(2)
        results.channels.getLocationOnScreen(loc); root.getLocationOnScreen(base)
        // measured on the reference: 7 px right of the focused card, its top 22 px over the card's bottom
        val lp = chMenu.layoutParams as FrameLayout.LayoutParams
        lp.width = rp(396); lp.height = rp(176)
        lp.leftMargin = (loc[0] - base[0] + results.channels.focusedLeft() + rpf(7f)).toInt()
        lp.topMargin = (loc[1] - base[1] + dpf(8f) + dpf(45f) * (1f + 1.127f) - rpf(22f)).toInt()
        chMenu.layoutParams = lp
        results.channels.looksFocused = true
        chMenu.open()
    }

    private var menuActions: List<() -> Unit> = emptyList()

    /**
     * Long OK or Menu on a programme: its menu under it (reference, measured at 1920 x 1080: 382 px wide, rows of 80 px,
     * 8 px right of the programme's pill and 2 px under it): Record, Custom recording, Add to My list for one on air.
     */
    private fun openProgMenu() {
        val pr = results.programs
        val c = pr.focusedChannel ?: return
        val p = pr.focusedProgram ?: return
        val entries = programEntries(act, c, p, allGroup(), short = true, describe = {}, played = { act.push(act.player()) },
            customRec = (act.rootScreen as? GuideScreen)?.let { g -> { g.customRecording(c, p) } })
            .filter { it.label != act.getString(R.string.g_prog_desc) }
        chMenu.labels = entries.map { it.label }
        menuActions = entries.map { e -> { e.action?.invoke(); Unit } }
        val loc = IntArray(2); val base = IntArray(2)
        pr.getLocationOnScreen(loc); root.getLocationOnScreen(base)
        val lp = chMenu.layoutParams as FrameLayout.LayoutParams
        lp.width = rp(382); lp.height = rp(16) + rp(80) * entries.size
        lp.leftMargin = loc[0] - base[0] + rp(344)
        lp.topMargin = (loc[1] - base[1] + pr.focusedBottom() + rpf(2f)).toInt()
        chMenu.layoutParams = lp
        pr.looksFocused = true
        menuFrom = pr
        chMenu.open()
    }

    private var menuFrom: View? = null
    /** the movie or series of each card of the results */
    private var cardVods: Map<Card, Vod> = emptyMap()

    /** Long OK or Menu on a movie or a series: Add to My list under its card (reference: 376 x 96 px, 4 px right of the card, 2 px under it). */
    private fun openVodMenu(card: Card?) {
        val v = cardVods[card ?: return] ?: return
        val e = com.thoxy.teluma.feature.MyList.entryOf(v)
        chMenu.labels = listOf(act.getString(R.string.v_add_mylist))
        menuActions = listOf({ act.toggleMyList(e) })
        val vr = results.vod
        val loc = IntArray(2); val base = IntArray(2)
        vr.getLocationOnScreen(loc); root.getLocationOnScreen(base)
        val lp = chMenu.layoutParams as FrameLayout.LayoutParams
        lp.width = rp(376); lp.height = rp(96)
        lp.leftMargin = (loc[0] - base[0] + vr.focusedLeft() + rpf(4f)).toInt()
        lp.topMargin = (loc[1] - base[1] + vr.focusedBottom() + rpf(2f)).toInt()
        chMenu.layoutParams = lp
        vr.looksFocused = true
        menuFrom = vr
        chMenu.open()
    }

    private fun closeChMenu() {
        if (!chMenu.isOpen) return
        chMenu.close(); results.channels.looksFocused = false; results.programs.looksFocused = false; results.vod.looksFocused = false
        (menuFrom ?: results.channels).requestFocus(); menuFrom = null
    }

    override fun onBack(): Boolean { if (chMenu.isOpen) { closeChMenu(); return true }; return super.onBack() }

    override fun onKey(e: KeyEvent): Boolean {
        if (chMenu.isOpen) return false
        // the channel cards: Up goes back to the field, Down to the next section
        if (results.channels.isFocused) when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { inResults = false; quietFocus = true; input.requestFocus(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { results.down(); return true }
        }
        return false
    }

    override fun onShow() {
        if (inResults && !results.isEmpty) results.focusCurrent()
        else if (App.prefs.searchVoice || query.isEmpty()) orb.requestFocus() else input.requestFocus()
        paint()
        // the reference listens at once when voice search is preferred
        if (!listened && App.prefs.searchVoice && query.isEmpty()) { listened = true; App.main.post { voice() } }
    }

    override fun onHide() { App.main.removeCallbacks(run); stopListening() }

    override fun onDestroy() { signal?.cancel(); signal = null; try { recognizer?.destroy() } catch (_: Throwable) {}; recognizer = null }
}
