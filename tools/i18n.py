#!/usr/bin/env python3
"""Teluma translations: one JSON file per language in i18n/, the Android resources generated from them.

  i18n/en.json          the reference: every string of the app, grouped in sections
  i18n/<locale>.json    the same sections and keys, translated (<locale> = the res folder suffix: de, pt-rBR, b+sr+Latn…)
  i18n/_keys.json       about the keys, not translated: the strings kept out of translation (app name…), the ones
                        Android must not format, and which keys come from the reference app (5.4)

A value is the text as the app shows it (real quotes, newlines and HTML tags as typed, no Android escapes):
  "key": "text"                          a string
  "key": ["a", "b"]                      a string-array
  "key": {"one": "...", "other": "..."}  plurals, with every CLDR form the language needs
Each file starts with "_meta": {"tag": BCP 47 tag of the picker, "name": the language in itself, "english": its English name}.

  python3 -I tools/i18n.py gen                         write res/values[-<locale>]/strings.xml and res/xml/locales_config.xml
  python3 -I tools/i18n.py check                       same sections and keys everywhere, placeholders, plural forms, no empty text
  python3 -I tools/i18n.py missing <locale>            keys of en.json that <locale>.json lacks (with the English text)
  python3 -I tools/i18n.py fmt                         rewrite every file in en.json's order (sections and keys)
  python3 -I tools/i18n.py import-reference <res> --name <app> [--only de,fi] [--force] [--diff]
                                                       one-off helper: fill the missing keys of the language files with
                                                       the reference app's own translation of the same English text (apktool output)

Adding a string: put it in its section of en.json, run `missing <locale>` for each language, translate it in each
<locale>.json (same section), then `gen`. Never edit res/values*/strings.xml: TranslationsTest compares them with i18n/.
"""
import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
I18N = os.path.join(ROOT, "i18n")
RES = os.path.join(ROOT, "app", "src", "main", "res")
KEYS = os.path.join(I18N, "_keys.json")

FMT = re.compile(r"%(?:(\d+)\$)?([-#+ 0,(]*\d*(?:\.\d+)?)([sdfxXceEgGbhoS])|%%|%n")

# CLDR plural categories Android resolves for each language (integers only: the app formats counts)
PLURALS = {
    "ar": ("zero", "one", "two", "few", "many", "other"),
    "cs": ("one", "few", "many", "other"), "sk": ("one", "few", "many", "other"),
    "pl": ("one", "few", "many", "other"), "ru": ("one", "few", "many", "other"), "uk": ("one", "few", "many", "other"),
    "lt": ("one", "few", "many", "other"),
    "hr": ("one", "few", "other"), "sr": ("one", "few", "other"), "b+sr+Latn": ("one", "few", "other"),
    "ro": ("one", "few", "other"),
    "lv": ("zero", "one", "other"),
    "sl": ("one", "two", "few", "other"),
    "iw": ("one", "two", "many", "other"),  # "many" (20, 30…): CLDR before 42, older Android
    "fr": ("one", "many", "other"), "es": ("one", "many", "other"), "it": ("one", "many", "other"),
    "pt": ("one", "many", "other"), "pt-rBR": ("one", "many", "other"),
    "vi": ("other",), "zh-rCN": ("other",),
}
DEFAULT_PLURALS = ("one", "other")


# ---------------------------------------------------------------- files

def load(loc):
    with open(os.path.join(I18N, loc + ".json"), encoding="utf-8") as f:
        return json.load(f)


def save(loc, data):
    text = json.dumps(data, ensure_ascii=False, indent=2)
    # invisible characters stay visible in the file: a zero-width space lets a title break after a hyphen
    text = text.replace("\u200b", "\\u200b").replace("\u00a0", "\\u00a0")
    with open(os.path.join(I18N, loc + ".json"), "w", encoding="utf-8") as f:
        f.write(text + "\n")


def keys_info():
    with open(KEYS, encoding="utf-8") as f:
        return json.load(f)


def locales():
    """every language file but English, sorted"""
    return sorted(f[:-5] for f in os.listdir(I18N) if f.endswith(".json") and not f.startswith("_") and f != "en.json")


def flat(data):
    """{key: value} of a language file, in its order"""
    out = {}
    for sec, d in data.items():
        if sec.startswith("_"):
            continue
        out.update(d)
    return out


def sections(en):
    """{key: section} of en.json"""
    return {k: sec for sec, d in en.items() if not sec.startswith("_") for k in d}


def ordered(data, en):
    """a language file rewritten in en.json's order; keys en.json does not know go last, in an "_unknown" section"""
    out = {"_meta": data.get("_meta", {})}
    vals = flat(data)
    for sec, d in en.items():
        if sec.startswith("_"):
            continue
        s = {k: vals[k] for k in d if k in vals}
        if s:
            out[sec] = s
    extra = {k: v for k, v in vals.items() if k not in sections(en)}
    if extra:
        out["_unknown"] = extra
    return out


def plural_forms(loc):
    return PLURALS.get(loc, DEFAULT_PLURALS)


# ---------------------------------------------------------------- Android string escapes

def escape(s):
    """shown string -> resource text for strings.xml"""
    e = (s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")
         .replace("'", "\\'").replace('"', '\\"'))
    e = e.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    if e[:1] in ("@", "?"):
        e = "\\" + e
    if "  " in s or s != s.strip(" "):
        e = '"' + e + '"'
    return e


def unescape(s):
    """resource text (as aapt reads it) -> the string the app shows"""
    out, quoted, i = [], False, 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s):
            n = s[i + 1]
            if n == "u" and re.match(r"[0-9a-fA-F]{4}", s[i + 2:i + 6]):
                out.append(chr(int(s[i + 2:i + 6], 16))); i += 6; continue
            out.append({"n": "\n", "t": "\t"}.get(n, n)); i += 2; continue
        if c == '"':
            quoted = not quoted; i += 1; continue
        if not quoted and c in " \t\n\r":
            if not out or out[-1] != " ":
                out.append(" ")
            while i + 1 < len(s) and s[i + 1] in " \t\n\r":
                i += 1
            i += 1; continue
        out.append(c); i += 1
    return "".join(out).strip(" ") if not s.startswith('"') else "".join(out)


def inner(el):
    """element text with any child tags kept as text"""
    s = el.text or ""
    for c in el:
        s += ET.tostring(c, encoding="unicode")
    return s


def read_res(paths, untranslatable=False):
    """{name: str | [items] | {quantity: text}} of resource files, shown (unescaped) texts"""
    res = {}
    for p in paths:
        if not os.path.isfile(p):
            continue
        for el in ET.parse(p).getroot():
            name = el.get("name")
            if name is None or (el.get("translatable") == "false" and not untranslatable):
                continue
            if el.tag == "string":
                res[name] = unescape(inner(el))
            elif el.tag == "string-array":
                res[name] = [unescape(inner(i)) for i in el.findall("item")]
            elif el.tag == "plurals":
                res[name] = {i.get("quantity"): unescape(inner(i)) for i in el.findall("item")}
    return res


# ---------------------------------------------------------------- placeholders

def args(s):
    """{index: spec} of a format string, sequential %s numbered as Java does"""
    res, seq = {}, 0
    for m in FMT.finditer(s):
        if m.group(0) in ("%%", "%n"):
            continue
        if m.group(1):
            idx = int(m.group(1))
        else:
            seq += 1; idx = seq
        res.setdefault(idx, m.group(0))
    return res


def conv(a):
    return {i: v[-1] for i, v in a.items()}


# ---------------------------------------------------------------- gen

def folder(loc):
    return "values" if loc == "en" else "values-" + loc


def write_xml(loc, data, en, info):
    vals = flat(data)
    unformatted = set(info.get("unformatted", []))
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             "<!-- Generated from i18n/%s.json by tools/i18n.py: do not edit, edit the JSON and run tools/i18n.py gen. -->" % loc]
    if loc == "en":
        lines.append("<resources>")
        for k, v in info.get("untranslatable", {}).items():
            lines.append('    <string name="%s" translatable="false">%s</string>' % (k, escape(v)))
    else:
        lines.append('<resources xmlns:tools="http://schemas.android.com/tools" tools:ignore="MissingTranslation,Typos">')
    for sec, d in en.items():
        if sec.startswith("_"):
            continue
        sec_lines = []
        for k in d:
            if k not in vals:
                continue
            v = vals[k]
            if isinstance(v, str):
                fmt = ' formatted="false"' if k in unformatted else ""
                sec_lines.append('    <string name="%s"%s>%s</string>' % (k, fmt, escape(v)))
            elif isinstance(v, list):
                sec_lines.append('    <string-array name="%s">' % k)
                sec_lines += ["        <item>%s</item>" % escape(i) for i in v]
                sec_lines.append("    </string-array>")
            else:
                sec_lines.append('    <plurals name="%s">' % k)
                sec_lines += ['        <item quantity="%s">%s</item>' % (q, escape(t)) for q, t in v.items()]
                sec_lines.append("    </plurals>")
        if sec_lines:
            lines.append("    <!-- %s -->" % sec)
            lines += sec_lines
    lines.append("</resources>")
    d = os.path.join(RES, folder(loc))
    os.makedirs(d, exist_ok=True)
    for f in os.listdir(d):  # one strings.xml per language
        if f.startswith("strings") and f.endswith(".xml") and f != "strings.xml":
            os.remove(os.path.join(d, f))
    with open(os.path.join(d, "strings.xml"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def write_locales_config(metas):
    """en first, then the picker's order (English names)"""
    tags = [metas["en"]["tag"]] + [m["tag"] for l, m in sorted(metas.items(), key=lambda x: x[1]["english"]) if l != "en"]
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             "<!-- Generated from i18n/*.json (_meta.tag) by tools/i18n.py: the languages of Settings > Appearance > Language"
             " (util.Lang.ALL), for Android 13+'s per-app language. -->",
             '<locale-config xmlns:android="http://schemas.android.com/apk/res/android">']
    lines += ['    <locale android:name="%s" />' % t for t in tags]
    lines.append("</locale-config>")
    with open(os.path.join(RES, "xml", "locales_config.xml"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def gen():
    en, info = load("en"), keys_info()
    metas = {"en": en["_meta"]}
    write_xml("en", en, en, info)
    for loc in locales():
        data = load(loc)
        metas[loc] = data["_meta"]
        write_xml(loc, data, en, info)
    write_locales_config(metas)
    print("wrote %d languages" % len(metas))


# ---------------------------------------------------------------- check

def check_locale(loc, data, en, out):
    def bad(msg):
        out.append("%s: %s" % (loc, msg))
    meta = data.get("_meta")
    if not isinstance(meta, dict) or not all(meta.get(k) for k in ("tag", "name", "english")):
        bad("_meta needs tag, name and english")
    secs = sections(en)
    envals = flat(en)
    for sec, d in data.items():
        if sec.startswith("_"):
            if sec != "_meta":
                bad("unknown section %s" % sec)
            continue
        if sec not in en:
            bad("section %s is not in en.json" % sec); continue
        for k, v in d.items():
            if k not in envals:
                bad("%s.%s is not in en.json" % (sec, k)); continue
            if secs[k] != sec:
                bad("%s is in %s, en.json has it in %s" % (k, sec, secs[k]))
            e = envals[k]
            if type(v) is not type(e):
                bad("%s: %s, English %s" % (k, type(v).__name__, type(e).__name__)); continue
            if isinstance(v, str):
                pairs = [(k, e, v)]
            elif isinstance(v, list):
                if len(v) != len(e):
                    bad("%s has %d items, English %d" % (k, len(v), len(e)))
                pairs = [("%s[%d]" % (k, i), a, b) for i, (a, b) in enumerate(zip(e, v))]
            else:
                want = plural_forms(loc)
                if set(v) != set(want):
                    bad("%s plural forms %s, %s needs %s" % (k, sorted(v), loc, list(want)))
                pairs = []
                for q, t in v.items():
                    # a form may spell its number out ("one season") and drop the placeholder
                    if not args(t) and q != "other" and len(args(e.get("other", ""))) <= 1:
                        if not t.strip():
                            bad("%s[%s] is empty" % (k, q))
                        continue
                    pairs.append(("%s[%s]" % (k, q), e.get("other", ""), t))
            for name, a, b in pairs:
                if not isinstance(b, str) or not b.strip():
                    bad("%s is empty" % name); continue
                if conv(args(a)) != conv(args(b)):
                    bad("%s placeholders %s, English %s: %s" % (name, sorted(args(b).values()), sorted(args(a).values()), b))
    # sections in en.json's order
    order = [s for s in en if not s.startswith("_")]
    mine = [s for s in data if not s.startswith("_") and s in en]
    if mine != [s for s in order if s in mine]:
        bad("sections not in en.json's order (run fmt)")


def check():
    en, info = load("en"), keys_info()
    out = []
    check_locale("en", en, en, out)
    seen = {}
    for sec, d in en.items():
        if sec.startswith("_"):
            continue
        for k in d:
            if k in seen:
                out.append("en: %s in %s and %s" % (k, seen[k], sec))
            seen[k] = sec
    for k in info.get("untranslatable", {}):
        if k in seen:
            out.append("_keys: untranslatable %s is also in en.json" % k)
    report = []
    for loc in locales():
        data = load(loc)
        check_locale(loc, data, en, out)
        miss = [k for k in seen if k not in flat(data)]
        report.append("%-10s %4d keys, missing %d" % (loc, len(flat(data)), len(miss)))
    print("\n".join(report))
    print("\n".join(out) if out else "OK")
    return 1 if out else 0


def missing(loc):
    en, data = load("en"), load(loc)
    have = flat(data)
    n = 0
    for sec, d in en.items():
        if sec.startswith("_"):
            continue
        for k, v in d.items():
            if k not in have:
                n += 1
                print("%s.%s: %s" % (sec, k, json.dumps(v, ensure_ascii=False)))
    print("%d missing in %s" % (n, loc), file=sys.stderr)


def fmt():
    en = load("en")
    for loc in locales():
        save(loc, ordered(load(loc), en))
    print("rewrote %d files" % len(locales()))


# ---------------------------------------------------------------- import-reference (one-off helper)

# the reference app's name as it appears in its own strings (given with --name)
REF_NAME = ""

# Teluma folder -> reference folder. The reference ships Norwegian as values-no; devices report nb.
TM_FOLDERS = {"nb": "no"}

# English texts the reference translates differently in different places: the reference's resource whose context is Teluma's.
# "key" or "key[item]" -> reference resource name (apktool's name)
TM_PREFER = {
    "done": "APKTOOL_RENAMED_0x7f130092",
    "minutes": "APKTOOL_RENAMED_0x7f130464", "t_n_min": "APKTOOL_RENAMED_0x7f130464", "v_min": "APKTOOL_RENAMED_0x7f130464",
    "name": "APKTOOL_RENAMED_0x7f130194",
    "password": "APKTOOL_RENAMED_0x7f1301a4", "username": "APKTOOL_RENAMED_0x7f130479",
    "play": "APKTOOL_RENAMED_0x7f13048c", "mv_play": "APKTOOL_RENAMED_0x7f1301c9", "ctl_play": "APKTOOL_RENAMED_0x7f1301c9",
    "ctl_pause": "APKTOOL_RENAMED_0x7f1301c6", "mv_pause": "APKTOOL_RENAMED_0x7f1301c6",
    "search": "ul", "g_search": "ul", "km_a_search": "ul", "v_search": "ul",
    "settings": "APKTOOL_RENAMED_0x7f130247", "km_a_settings": "APKTOOL_RENAMED_0x7f130247",
    "terms_title": "APKTOOL_RENAMED_0x7f130418", "a_terms": "APKTOOL_RENAMED_0x7f130418",
    "wz_next": "APKTOOL_RENAMED_0x7f130197",
    "record": "APKTOOL_RENAMED_0x7f13020b", "g_record": "APKTOOL_RENAMED_0x7f13020b",
    "rec_warning_ok": "APKTOOL_RENAMED_0x7f13020b", "km_k_record": "APKTOOL_RENAMED_0x7f130386",
    "t_none": "none", "buffer_presets[0]": "none", "catchup_types[0]": "none",
    "catchup_types[1]": "auto",
    "text_sizes[0]": "APKTOOL_RENAMED_0x7f1302f1", "text_sizes[1]": "APKTOOL_RENAMED_0x7f1302f0",
    "text_sizes[2]": "ru", "text_sizes[3]": "p4",
    "buffer_presets[1]": "APKTOOL_RENAMED_0x7f130355", "buffer_presets[2]": "APKTOOL_RENAMED_0x7f130354",
    "buffer_presets[3]": "APKTOOL_RENAMED_0x7f130353", "buffer_presets[4]": "APKTOOL_RENAMED_0x7f130356",
    "clock_alpha[1]": "APKTOOL_RENAMED_0x7f1303e7",
    "theme_colors[0]": "APKTOOL_RENAMED_0x7f1302b3", "theme_colors[4]": "APKTOOL_RENAMED_0x7f1302a6",
    "theme_colors[7]": "j2", "theme_colors[9]": "APKTOOL_RENAMED_0x7f1302b7",
    "km_k_red": "APKTOOL_RENAMED_0x7f130387", "km_k_blue": "APKTOOL_RENAMED_0x7f130371",
    "km_k_green": "APKTOOL_RENAMED_0x7f130374", "km_k_yellow": "APKTOOL_RENAMED_0x7f13038e",
    "g_reset": "APKTOOL_RENAMED_0x7f130456",
    "g_previous": "APKTOOL_RENAMED_0x7f130027", "km_k_back": "APKTOOL_RENAMED_0x7f13036f",
    "km_k_ok": "APKTOOL_RENAMED_0x7f130382",
    "km_k_vol_up": "APKTOOL_RENAMED_0x7f13038d", "km_k_vol_down": "APKTOOL_RENAMED_0x7f13038c",
    "km_a_vol_up": "APKTOOL_RENAMED_0x7f13026f", "km_a_vol_down": "APKTOOL_RENAMED_0x7f13026d",
    "km_k_stop": "APKTOOL_RENAMED_0x7f13038a", "v_stop": "stop",
    "km_a_desc": "APKTOOL_RENAMED_0x7f130267",
    "tk_join": "APKTOOL_RENAMED_0x7f1300ba",
    "display_modes[0]": "APKTOOL_RENAMED_0x7f1301bb",
    "rs_restore": "td",
}


def norm(s):
    """matching key: placeholders numbered, punctuation variants folded, whitespace collapsed"""
    seq = [0]

    def rep(m):
        if m.group(0) in ("%%", "%n"):
            return m.group(0)
        if m.group(1):
            return "{%s}" % m.group(1)
        seq[0] += 1
        return "{%d}" % seq[0]
    s = FMT.sub(rep, s)
    s = s.replace("...", "…").replace("’", "'").replace("‘", "'").replace("“", '"').replace("”", '"')
    return re.sub(r"\s+", " ", s).strip()


def adapt(tr, eng):
    """Reference translation -> same placeholders as Teluma's English text (or None if they cannot line up)"""
    want = args(eng)
    seq = [0]
    bad = [False]

    def rep(m):
        if m.group(0) in ("%%", "%n"):
            return m.group(0)
        if m.group(1):
            idx = int(m.group(1))
        else:
            seq[0] += 1; idx = seq[0]
        if idx not in want:
            bad[0] = True
            return m.group(0)
        return want[idx]
    out = FMT.sub(rep, tr)
    if bad[0] or set(args(out)) != set(want):
        return None
    return out


class RefApp:
    """English text -> translation, per locale, from the apktool-decoded reference app"""

    def __init__(self, tm_res):
        self.tm = tm_res
        en = self._load("values")
        self.strings = {}   # norm(en) -> [(key, idx)]
        self.plurals = {}   # (norm(one), norm(other)) -> key
        for k, v in en.items():
            if isinstance(v, str):
                self.strings.setdefault(norm(v), []).append((k, None))
            elif isinstance(v, list):
                for i, it in enumerate(v):
                    self.strings.setdefault(norm(it), []).append((k, i))
            else:
                self.plurals.setdefault((norm(v.get("one", "")), norm(v.get("other", ""))), k)
        self.loc = {}

    def _load(self, f):
        d = os.path.join(self.tm, f)
        return read_res([os.path.join(d, x) for x in ("strings.xml", "arrays.xml", "plurals.xml")])

    def locale(self, f):
        if f not in self.loc:
            self.loc[f] = self._load("values-" + f)
        return self.loc[f]

    def _get(self, loc, k, i):
        v = loc.get(k)
        if isinstance(v, str) and i is None:
            return v
        if isinstance(v, list) and i is not None and i < len(v):
            return v[i]
        return None

    def text(self, eng, f, ref=None):
        """The reference's translation of an English text, placeholders adapted, or None. ref: "key" / "key[i]" for TM_PREFER"""
        n, name = norm(eng), None
        hits = self.strings.get(n)
        if not hits and "Teluma" in n:
            hits, name = self.strings.get(n.replace("Teluma", REF_NAME)), "Teluma"
        if not hits and list(args(eng)) == [1] and "{1}" in n:
            hits, name = self.strings.get(n.replace("{1}", REF_NAME)), args(eng)[1]
        if not hits:
            return None
        loc = self.locale(f)
        pref = TM_PREFER.get(ref)
        if pref and any(k == pref for k, _ in hits):
            hits = [h for h in hits if h[0] == pref]
        seen = []
        for k, i in hits:
            t = self._get(loc, k, i)
            t = adapt(t, eng if not name or name == "Teluma" else "") if t is not None else None
            if t is not None:
                seen.append(t)
        if not seen:
            return None
        t = max(seen, key=seen.count)
        if name:
            # the reference's name (any case) becomes the app's name; a translation that names it twice is not taken
            if not re.search(re.escape(REF_NAME), t, re.I) or len(re.findall(re.escape(REF_NAME), t, re.I)) > 1:
                return None
            t = re.sub(re.escape(REF_NAME), name, t, flags=re.I)
        elif re.search(re.escape(REF_NAME), t, re.I):
            return None
        return t

    def plural(self, eng, f, forms):
        k = self.plurals.get((norm(eng.get("one", "")), norm(eng.get("other", ""))))
        v = self.locale(f).get(k) if k else None
        if not isinstance(v, dict):
            return None
        out = {}
        for q, t in v.items():
            a = adapt(t, eng.get("other", ""))
            if a is None:
                a = t if q in ("one", "zero", "two") and not args(t) else None
            if a is None:
                return None
            out[q] = a
        if "many" in forms and "many" not in out and "other" in out:
            out["many"] = out["other"]  # 1000000 de jours: the reference's "other" (Android picks "many" for it)
        return {q: out[q] for q in forms if q in out} if set(forms) <= set(out) else None


def import_reference(tm_res, only, force, diff=False):
    tm = RefApp(tm_res)
    en = load("en")
    for loc in (only or locales()):
        data = load(loc)
        have = flat(data)
        f = TM_FOLDERS.get(loc, loc)
        n = 0
        for sec, d in en.items():
            if sec.startswith("_"):
                continue
            for k, v in d.items():
                if k in have and not force:
                    continue
                if isinstance(v, str):
                    t = tm.text(v, f, k)
                elif isinstance(v, list):
                    items = [tm.text(it, f, "%s[%d]" % (k, i)) for i, it in enumerate(v)]
                    t = items if None not in items else None
                else:
                    t = tm.plural(v, f, plural_forms(loc))
                if t is not None and have.get(k) != t:
                    if diff:
                        print("%s %s.%s\n   en: %s\n   tm: %s\n   us: %s" % (loc, sec, k, json.dumps(v, ensure_ascii=False),
                              json.dumps(t, ensure_ascii=False), json.dumps(have.get(k), ensure_ascii=False)))
                    data.setdefault(sec, {})[k] = t; n += 1
        if not diff:
            save(loc, ordered(data, en))
        print("%-10s %d from the reference" % (loc, n))


def main():
    global REF_NAME
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("gen")
    sub.add_parser("check")
    sub.add_parser("fmt")
    m = sub.add_parser("missing"); m.add_argument("locale")
    t = sub.add_parser("import-reference"); t.add_argument("res"); t.add_argument("--name", required=True, help="the reference app's name in its strings")
    t.add_argument("--only", help="comma-separated locales")
    t.add_argument("--force", action="store_true", help="also replace keys already translated")
    t.add_argument("--diff", action="store_true", help="only print where the reference's text differs (with --force: all keys)")
    a = ap.parse_args()
    if a.cmd == "gen":
        gen()
    elif a.cmd == "check":
        sys.exit(check())
    elif a.cmd == "fmt":
        fmt()
    elif a.cmd == "missing":
        missing(a.locale)
    else:
        REF_NAME = a.name
        import_reference(a.res, a.only.split(",") if a.only else None, a.force, a.diff)


if __name__ == "__main__":
    main()
