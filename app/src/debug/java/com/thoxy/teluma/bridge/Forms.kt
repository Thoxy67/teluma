package com.thoxy.teluma.bridge

import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import com.thoxy.teluma.bridge.Bridge.arg
import com.thoxy.teluma.ui.ListPane
import com.thoxy.teluma.ui.MainActivity
import com.thoxy.teluma.ui.WizardScreen

/**
 * Forms as an agent fills them, through the real interface (the same code a user's keys and taps run):
 * the TV wizard (its two lists of rows and its inline editor), the touch forms (EditTexts, check rows, buttons), the
 * settings panels (rows with switches and choices). `form` tells the fields and buttons, sets some, presses one and
 * gives the next step; `wizard.run` chains steps from a list of answers.
 */
object Forms {
    private fun act() = MainActivity.current ?: throw Bridge.Fail("no_activity", "the app has no screen")

    private val ROW_KIND = mapOf(0 to "text", 1 to "check", 2 to "action", 3 to "header", 4 to "radio")

    private fun wizardOf(a: MainActivity): WizardScreen? = a.top as? WizardScreen

    @Suppress("UNCHECKED_CAST")
    private fun wRows(w: WizardScreen, f: String) = (Ui.fieldOf(w, f) as? List<Any>) ?: emptyList()
    private fun rf(row: Any, f: String) = Ui.fieldOf(row, f)

    /** The form on screen (main thread). */
    fun describe(reveal: Boolean): Map<String, Any?> {
        val a = act()
        val w = wizardOf(a)
        if (w != null && a.isTv) {
            val texts = listOf("title", "subtitle").mapNotNull { (Ui.fieldOf(w, it) as? TextView)?.text?.toString()?.ifBlank { null } }
            val fields = wRows(w, "rows").mapIndexed { i, r ->
                val pw = rf(r, "password") == true
                linkedMapOf("id" to "f$i", "label" to rf(r, "label"), "kind" to ROW_KIND[rf(r, "kind") as Int],
                    "v" to (rf(r, "value") as String).let { v -> if (pw && !reveal) Mask.hide(v) else v }?.ifEmpty { null },
                    "on" to (rf(r, "checked") as Boolean).takeIf { rf(r, "kind") == 1 || rf(r, "kind") == 4 },
                    "err" to (rf(r, "error") as String).ifEmpty { null }, "off" to (rf(r, "enabled") == false).takeIf { it })
            }.filter { it["kind"] != "header" || it["label"] != "" }
            val buttons = wRows(w, "acts").mapIndexed { i, r -> linkedMapOf("id" to "a$i", "label" to rf(r, "label"), "desc" to (rf(r, "value") as String).ifEmpty { null }, "off" to (rf(r, "enabled") == false).takeIf { it }) }
            val editing = Ui.fieldOf(w, "editing")?.let { rf(it, "label") }
            return linkedMapOf("form" to "wizard", "step" to Ui.fieldOf(w, "step"), "title" to texts, "fields" to fields, "buttons" to buttons, "editing" to editing)
        }
        // generic: what the windows hold
        val fields = ArrayList<Map<String, Any?>>(); val buttons = ArrayList<Map<String, Any?>>()
        val menus = Ui.panels(a).mapNotNull { p -> Ui.panelList(p)?.let { it to Ui.panelItems(p) } }.toMap()
        Ui.walk { id, v, _ ->
            if (v.width == 0 || v.height == 0) return@walk false
            when {
                v is EditText -> { fields += linkedMapOf("id" to id, "label" to labelOf(v), "kind" to "text", "v" to v.text.toString().let { if (isPassword(v) && !reveal) Mask.hide(it) else it }?.ifEmpty { null }, "err" to v.error?.toString()); false }
                v is CompoundButton -> { fields += linkedMapOf("id" to id, "label" to (v.text?.toString()?.ifEmpty { null } ?: labelOf(v)), "kind" to "check", "on" to v.isChecked); false }
                v is ListPane -> {
                    val items = menus[v]
                    for (i in 0 until v.count.coerceAtMost(200)) {
                        val mi = items?.getOrNull(i)
                        if (mi != null && (mi.header || mi.info)) continue
                        val m = Ui.row(v, i, mi) as MutableMap<String, Any?>
                        m["id"] = "$id#$i"; m.remove("i")
                        if (mi?.switch != null) { m["kind"] = "switch"; fields += m } else buttons += m
                    }
                    false
                }
                (v.isClickable || v.isFocusable) && v !is ViewGroup || (v.isClickable && v is ViewGroup) -> {
                    Ui.label(v)?.let { buttons += linkedMapOf("id" to id, "label" to it, "off" to (!v.isEnabled).takeIf { b -> b }) }
                    v !is ViewGroup
                }
                else -> true
            }
        }
        return linkedMapOf("form" to (a.top?.javaClass?.simpleName ?: "?"), "panels" to Ui.panels(a).filter { it.owner === a.top }.map { Ui.panelTitle(it) }.ifEmpty { null },
            "fields" to fields, "buttons" to buttons.take(60))
    }

    private fun isPassword(e: EditText) = (e.inputType and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0 || (e.inputType and android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD) != 0

    /** an input's label: its hint, else the text beside it in its parent */
    private fun labelOf(v: View): String? {
        (v as? EditText)?.hint?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        var p = v.parent as? ViewGroup
        repeat(2) {
            val g = p ?: return null
            for (i in 0 until g.childCount) { val c = g.getChildAt(i); if (c !== v && c is TextView && c !is EditText && c.text.isNotBlank()) return c.text.toString() }
            p = g.parent as? ViewGroup
        }
        return null
    }

    private fun match(label: Any?, want: String) = label?.toString()?.let { it.equals(want, true) || it.contains(want, true) } == true

    /** Sets one field (main thread): by id (f3, w0.1.2) or label. */
    fun setField(key: String, value: Any?) {
        val a = act()
        val w = wizardOf(a)
        if (w != null && a.isTv) {
            val rows = wRows(w, "rows")
            val i = key.removePrefix("f").toIntOrNull()?.takeIf { key.startsWith("f") } ?: rows.indexOfFirst { match(rf(it, "label"), key) }.takeIf { it >= 0 }
                ?: throw Bridge.Fail("not_found", "no wizard field '$key'", "form lists them")
            val r = rows[i]
            val fields = Ui.fieldOf(w, "fields") as ListPane
            when (rf(r, "kind")) {
                0 -> {
                    fields.requestFocus(); fields.setFocus(i); fields.onClick?.invoke(i)
                    val ed = Ui.fieldOf(w, "editor") as EditText
                    if (Ui.fieldOf(w, "editing") == null) throw Bridge.Fail("not_editable", "field '$key' did not open its editor")
                    ed.setText(value?.toString() ?: ""); ed.onEditorAction(EditorInfo.IME_ACTION_NEXT)
                }
                1, 4 -> { val want = value == true || value == "true" || value == "on"; if ((rf(r, "checked") == true) != want || rf(r, "kind") == 4) { fields.setFocus(i); fields.onClick?.invoke(i) } }
                else -> { fields.setFocus(i); fields.onClick?.invoke(i) }
            }
            return
        }
        val n = if (Regex("^w\\d").containsMatchIn(key)) Ui.find(key) else run {
            var hit: Ui.Node? = null
            Ui.walk { id, v, _ ->
                if (hit == null && (v is EditText || v is CompoundButton) && v.isShown && (match(labelOf(v), key) || (v is CompoundButton && match(v.text, key)))) hit = Ui.Node(id, v)
                hit == null
            }
            hit ?: Ui.find(key)
        }
        when (val v = n.view) {
            is EditText -> { v.requestFocus(); v.setText(value?.toString() ?: ""); v.setSelection(v.text.length) }
            is CompoundButton -> if (v.isChecked != (value == true || value == "true" || value == "on")) Ui.click(n)
            is ListPane -> {
                val mi = Ui.panels(a).firstOrNull { Ui.panelList(it) === v }?.let { Ui.panelItems(it).getOrNull(n.row) }
                if (mi?.switch == null || mi.switch != (value == true || value == "true" || value == "on")) Ui.click(n)
            }
            else -> Ui.click(n)
        }
    }

    /** Presses a button (main thread): wizard action rows by id (a1) or label, else any element by text / id. */
    fun press(key: String) {
        val a = act()
        val w = wizardOf(a)
        if (w != null && a.isTv) {
            val acts = wRows(w, "acts")
            val i = key.removePrefix("a").toIntOrNull()?.takeIf { key.startsWith("a") } ?: acts.indexOfFirst { match(rf(it, "label"), key) }.takeIf { it >= 0 }
            if (i != null) {
                if (rf(acts[i], "enabled") == false) throw Bridge.Fail("disabled", "'${rf(acts[i], "label")}' is disabled", "form: a field may be missing")
                val l = Ui.fieldOf(w, "actions") as ListPane
                l.requestFocus(); l.setFocus(i); l.onClick?.invoke(i); return
            }
        }
        Ui.click(Ui.find(key))
    }

    /** one step: sets, presses, settles; the form after it */
    fun step(set: Map<String, Any?>?, press: String?, r: Bridge.Req): Map<String, Any?> {
        val t0 = System.nanoTime()
        set?.forEach { (k, v) -> Ui.main { setField(k, v) }; Ui.settle(1500, 80) }
        press?.let { p -> Ui.main { press(p) } }
        val settle = Ui.settle(r.long("maxMs") ?: 3000, 150)
        val form = Ui.main { describe(r.reveal) }
        val errs = (form["fields"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let { f -> f["err"]?.let { e -> "${f["label"]}: $e" } } }
        return linkedMapOf("ms" to Bridge.ms(t0), "settleMs" to settle, "errors" to errs?.ifEmpty { null }, "form" to form)
    }

    fun register() {
        Bridge.command("form", "the form on screen (the TV wizard, touch forms, settings panels): fields with ids/labels/values/errors and buttons; " +
            "set fields and press a button through the real UI, then the next step comes back",
            arg("set", "object", "{field id or label: value} (text, true/false for checks and switches)"), arg("press", "string", "a button's id or label (Next, Add, OK...)"),
            arg("reveal", "bool", "passwords in clear (adb only)"), arg("maxMs", "ms", "settle at most (default 3000)")) { r ->
            if (!r.has("set") && !r.has("press")) Ui.main { describe(r.reveal) } else step(r.map("set"), r.str("press"), r)
        }
        Bridge.command("wizard", "opens the add-playlist wizard (if not on it) and gives its step; same args as form", arg("set", "object", ""), arg("press", "string", ""), arg("open", "bool", "open it (default: when not on it)")) { r ->
            val on = Ui.main { act().top is WizardScreen || act().top is com.thoxy.teluma.ui.WelcomeScreen }
            if (!on || r.bool("open") == true) { Ui.main { act().push(WizardScreen(act(), first = false)) }; Ui.settle(2000, 150) }
            if (!r.has("set") && !r.has("press")) Ui.main { describe(r.reveal) } else step(r.map("set"), r.str("press"), r)
        }
        Bridge.command("wizard.run", "fills the wizard (or any form chain) from a list of steps [{set:{..}, press:'..', expect:'text on the next step'}]; stops at the first error",
            arg("steps", "list", "the answers", true), arg("open", "bool", "open the wizard first (default true)")) { r ->
            if (r.bool("open") != false) { Ui.main { act().push(WizardScreen(act(), first = false)) }; Ui.settle(2000, 150) }
            @Suppress("UNCHECKED_CAST") val steps = r.args["steps"] as? List<Map<String, Any?>> ?: throw Bridge.Fail("bad_args", "steps is a list")
            val out = ArrayList<Any?>()
            for ((i, s) in steps.withIndex()) {
                @Suppress("UNCHECKED_CAST")
                val res = try { step(s["set"] as? Map<String, Any?>, s["press"]?.toString(), r) } catch (f: Throwable) { val e = Bridge.asFail(f); out += linkedMapOf("step" to i, "error" to linkedMapOf("code" to e.code, "message" to e.message)); break }
                val form = res["form"] as Map<*, *>
                out += linkedMapOf("step" to i, "ms" to res["ms"], "errors" to res["errors"], "now" to (form["title"] ?: form["form"]))
                s["expect"]?.toString()?.let { x -> if (!Json.write(form).contains(x, true)) { out += linkedMapOf("step" to i, "error" to "expected '$x' not on the next step", "form" to form); return@command out } }
                if (res["errors"] != null) break
            }
            linkedMapOf("steps" to out, "final" to Bridge.snapshot(listOf("screen", "sync"), r))
        }
    }
}
