#!/usr/bin/env python3
"""Builds the inventory of every stored option from the code (no hand list):
app/src/debug/assets/bridge/options.json, read by the bridge's options.* commands.

For each key: its store, type, default, scope (global / per playlist / per channel or group), the Settings section and
label where the UI shows it when that can be told from the code, and allowed values when the UI lists them literally.
Run it after adding a pref; OptionsDriftTest fails when a key used in the code is missing from the inventory.

  python3 tools/teluma-mcp/gen_options.py [--check]
"""
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SRC = os.path.join(ROOT, "app/src/main/java/com/thoxy/teluma")
OUT = os.path.join(ROOT, "app/src/debug/assets/bridge/options.json")
STRINGS = os.path.join(ROOT, "app/src/main/res/values/strings.xml")

T = {"int": "int", "bool": "bool", "str": "string", "i": "int", "b": "bool", "sv": "string", "getInt": "int", "getBoolean": "bool",
     "getString": "string", "getLong": "long", "getFloat": "float", "plInt": "int", "plBool": "bool", "plStr": "string"}


def sources():
    for d, _, fs in os.walk(SRC):
        for f in fs:
            if f.endswith(".kt"):
                p = os.path.join(d, f)
                with open(p, encoding="utf-8") as h:
                    yield os.path.relpath(p, ROOT), h.read()


def strings():
    s = {}
    with open(STRINGS, encoding="utf-8") as h:
        for m in re.finditer(r'<string name="([^"]+)"[^>]*>(.*?)</string>', h.read(), re.S):
            s[m.group(1)] = re.sub(r"\\(.)", r"\1", m.group(2)).strip()
    return s


def lit(v):
    v = v.strip()
    if v in ("true", "false"):
        return v == "true"
    if re.fullmatch(r"-?[\d_]+L?", v):
        return int(v.replace("_", "").rstrip("L"))
    if re.fullmatch(r'"[^"]*"', v):
        return v[1:-1]
    return None if not v else v  # an expression: kept as text


def scan():
    """(key, store, type, default, scope, file:line, accessor name) for every pref the code reads or writes"""
    out = {}

    def add(key, store, typ, default, scope, where, prop=None):
        e = out.setdefault((store, key), {"key": key, "store": store, "scope": scope})
        if typ and "type" not in e:
            e["type"] = typ
        if default is not None and "default" not in e:
            e["default"] = default
        if prop:
            e.setdefault("prop", prop)
        e.setdefault("src", where)

    for path, text in sources():
        lines = text.split("\n")
        for n, line in enumerate(lines, 1):
            where = f"{path}:{n}"
            if path.endswith("data/Prefs.kt"):
                m = re.search(r'var (\w+)(?:: \w+)?\s+get\(\) = (int|bool|str|i)\("([\w]+)"(?:, ([^)]*))?\)', line)
                if m:
                    prop, fn, key, d = m.groups()
                    add(("ap_" + key) if fn == "i" else key, "teluma", T[fn], lit(d) if d else ("" if fn == "str" else None), "global", where, prop)
                    continue
                m = re.search(r'\b(int|bool|str)\("(\w+)"(?:, ([^)]*))?\)', line)
                if m and "fun " not in line:
                    fn, key, d = m.groups()
                    prop = None
                    for back in range(n, max(0, n - 4), -1):
                        pm = re.search(r"var (\w+)", lines[back - 1])
                        if pm:
                            prop = pm.group(1)
                            break
                    add(key, "teluma", T[fn], lit(d) if d else ("" if fn == "str" else None), "global", where, prop)
                    continue
                m = re.search(r'(?:p\.(?:get\w+|put\w+)|edit\(\)\.put\w+)\("(\w+_)" \+', line) or re.search(r'val k = "(\w+_)" \+', line)
                if m:
                    add(m.group(1) + "<hash>", "teluma", None, None, "source" if m.group(1).startswith("src_") else "cache", where)
                    continue
                m = re.search(r'p\.(getInt|getBoolean|getString|getLong|getFloat)\("([\w]+)", ([^)]*)\)', line)
                if m and "${" not in line:
                    fn, key, d = m.groups()
                    prop = None
                    for back in range(n - 1, max(0, n - 4), -1):
                        pm = re.search(r"var (\w+)", lines[back - 1])
                        if pm:
                            prop = pm.group(1)
                            break
                    add(key, "teluma_zap" if "zap." in line else "teluma", T[fn], lit(d), "global", where, prop)
            # generic appearance flags: prefs.b("x", d) -> ap_x
            for m in re.finditer(r'(?:\bp|prefs|App\.prefs)\.(b|i|sv|setB|setI|setSv)\("([\w]+)"(?:, ([^,)]+))?', line):
                fn, key, d = m.groups()
                typ = {"b": "bool", "setB": "bool", "i": "int", "setI": "int", "sv": "string", "setSv": "string"}[fn]
                add("ap_" + key, "teluma", typ, lit(d) if d and fn in ("b", "i") else None, "global", where)
            for m in re.finditer(r'\bpl(Int|Bool|Str|Put)\([\w.]+, "([\w]+)"(?:, ([^)]+))?\)', line):
                fn, key, d = m.groups()
                typ = {"Int": "int", "Bool": "bool", "Str": "string", "Put": None}[fn]
                add(key + "_<playlist>", "teluma", typ, lit(d) if d and fn != "Put" else None, "playlist", where)
            for m in re.finditer(r'\.(text|setText)\("([\w]+)"', line):
                if "prefs" in line or path.endswith("Link.kt") or path.endswith("Party.kt") or re.search(r"\bp\.(text|setText)", line):
                    add(m.group(2), "teluma", "string", None, "global", where)
            if path.endswith("data/Custom.kt"):
                for m in re.finditer(r'(str|int|bool|list)\(pl, "(\w+):\$\w+"(?:, ([^)]+))?\)', line):
                    fn, pre, d = m.groups()
                    add(pre + ":<item>", "teluma_custom", {"str": "string", "int": "int", "bool": "bool", "list": "list"}[fn], lit(d) if d else None, "item", where)
                for m in re.finditer(r'(str|int|bool|list)\(pl, "(\w+)"(?:, ([^)]+))?\)', line):
                    fn, key, d = m.groups()
                    add(key, "teluma_custom", {"str": "string", "int": "int", "bool": "bool", "list": "list"}[fn], lit(d) if d else None, "playlist", where)
            m = re.search(r'getSharedPreferences\("(teluma_\w+)"', line)
            if m and m.group(1) not in ("teluma_custom",):
                # the small stores of a feature (updater, network storage): their keys in that file
                store = m.group(1)
                for mm in re.finditer(r'(?:prefs\(\w*\)|prefs|\bp)\.(?:edit\(\)\.)?(?:getString|getBoolean|getInt|getLong|putString|putBoolean|putInt|putLong)\("(\w+)"', text):
                    add(mm.group(1), store, None, None, "global", where)
    return out


def labels(entries, s):
    """the Settings rows: a key (or its Prefs property) on a line with R.string.x; the section from the enclosing panel"""
    by_prop = {e["prop"]: e for e in entries if e.get("prop")}
    by_ap = {e["key"][3:]: e for e in entries if e["key"].startswith("ap_")}
    by_pl = {e["key"][:-len("_<playlist>")]: e for e in entries if e["key"].endswith("_<playlist>")}
    for path, text in sources():
        if "/ui/" not in path:
            continue
        section = None
        for n, line in enumerate(text.split("\n"), 1):
            m = re.search(r'(?:private )?fun (\w+)\([^)]*\)\s*=\s*(?:guarded\([^)]*\)\s*\{\s*)?panel\(s\(R\.string\.(\w+)\)', line)
            if m:
                section = s.get(m.group(2), m.group(2))
            m = re.search(r'R\.string\.(\w+)', line)
            if not m:
                continue
            label = s.get(m.group(1), m.group(1))
            hits = []
            for pm in re.finditer(r'\b(?:p|prefs|App\.prefs)\.(\w+)\b', line):
                if pm.group(1) in by_prop:
                    hits.append(by_prop[pm.group(1)])
            for am in re.finditer(r'\.(?:b|i|sv|setB|setI|setSv)\("(\w+)"', line):
                if am.group(1) in by_ap:
                    hits.append(by_ap[am.group(1)])
            for qm in re.finditer(r'pl(?:Int|Bool|Str|Put)\([\w.]+, "(\w+)"', line):
                if qm.group(1) in by_pl:
                    hits.append(by_pl[qm.group(1)])
            for e in hits:
                if "label" in e:
                    continue
                e["label"] = label
                if section:
                    e["section"] = section
                e["ui"] = f"{path}:{n}"
                v = re.search(r'choice\(R\.string\.\w+, (listOf\(([^()]*)\)|\((-?\d+)\.\.(\d+)\))', line)
                if v:
                    if v.group(2) is not None:
                        vals = [lit(x) for x in v.group(2).split(",") if x.strip()]
                        if all(not isinstance(x, str) or x.startswith('"') is False for x in vals):
                            e["values"] = vals
                    else:
                        e["range"] = [int(v.group(3)), int(v.group(4))]
                if re.search(r'\bsw\(R\.string', line) or "switch =" in line:
                    e.setdefault("type", "bool")


# Settings rows whose code the patterns above cannot tie to their key (a helper property, a value set through a
# function): key -> (section string, label string, values)
BY_HAND = {
    "conn_user_<playlist>": ("playlists_menu", "link_max_conn", None),
    "ap_remote_on_launch": ("link_title", "remote_launch", [0, 1, 2]),
    "link_relays": ("link_title", "link_relay_list", None),
    "link_nostr": ("link_title", None, ["", "off"]),
    "link_iroh_way": ("link_title", None, ["", "off"]),
    "link_name": ("link_title", "link_this_name", None),
}


def by_hand(entries, s):
    for e in entries:
        h = BY_HAND.get(e["key"])
        if not h or "label" in e:
            continue
        sec, lab, vals = h
        if sec:
            e["section"] = s.get(sec, sec)
        if lab:
            e["label"] = s.get(lab, lab)
        if vals is not None:
            e["values"] = vals


def build():
    s = strings()
    entries = sorted(scan().values(), key=lambda e: (e["store"], e["scope"], e["key"]))
    labels(entries, s)
    by_hand(entries, s)
    for e in entries:
        e.setdefault("type", "string")
        if isinstance(e.get("default"), str) and not re.fullmatch(r"[\w .:/-]*", e["default"]):
            e["defaultExpr"] = e.pop("default")
    return entries


def main():
    entries = build()
    text = json.dumps({"generated_by": "tools/teluma-mcp/gen_options.py", "count": len(entries), "options": entries}, indent=1, ensure_ascii=False, sort_keys=False) + "\n"
    if "--check" in sys.argv:
        old = open(OUT, encoding="utf-8").read() if os.path.exists(OUT) else ""
        if old != text:
            print("options.json is stale: run tools/teluma-mcp/gen_options.py", file=sys.stderr)
            sys.exit(1)
        print("options.json up to date (%d options)" % len(entries))
        return
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as h:
        h.write(text)
    labelled = sum(1 for e in entries if "label" in e)
    print(f"{len(entries)} options ({labelled} with a Settings label) -> {os.path.relpath(OUT, ROOT)}")


if __name__ == "__main__":
    main()
