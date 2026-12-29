#!/usr/bin/env python3
"""The page of https://teluma.thoxy.xyz: python3 -I site/build.py [OUT] writes it (French at /, English at /en/).

The words are in text.json, the page in page.html ({{key}}: a text, escaped; {{!key}}: made here), the rest in static/.
Fails when a word is missing in a language or a file the page names is not there: nothing broken is put online.
"""
import html, json, os, re, shutil, sys, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = "https://git.thoxy.xyz/thoxy/teluma"
APKS = ("universal", "arm64", "armv7")


def release():
    """the links of the latest release; without network, the page of the releases (site.js puts the current ones in too)"""
    try:
        r = json.load(urllib.request.urlopen(REPO.replace("/thoxy/", "/api/v1/repos/thoxy/") + "/releases/latest", timeout=10))
        tag = re.fullmatch(r"v(\d+(?:\.\d+)+)", r["tag_name"])[1]
        there = {a["name"] for a in r["assets"]}
        if all(f"Teluma-{tag}-{a}.apk" in there for a in APKS):
            return tag, {a: f"{REPO}/releases/download/v{tag}/Teluma-{tag}-{a}.apk" for a in APKS}
    except (OSError, ValueError, KeyError, TypeError) as e:
        print("latest release not read:", e, file=sys.stderr)
    return "", {a: REPO + "/releases/latest" for a in APKS}


def page(lang, t, tpl, rel):
    posters = lambda l: "".join(f'<img src="/img/poster-{p}.webp" alt="" width="280" height="420" loading="lazy">' for p in l)
    made = {
        "specs": "".join(f"<div><dt>{html.escape(k)}</dt><dd>{html.escape(v)}</dd></div>" for k, v in t["specs"]),
        "steps": "".join(f"<li><h3>{html.escape(k)}</h3><p>{html.escape(v)}</p></li>" for k, v in t["steps"]),
        "wall_1": posters([f"m{i}" for i in range(11)]),
        "wall_2": posters([f"s{i}" for i in range(7)] + ["m11", "m12", "m13", "m7"]),
    }
    flat = {**{k: v for k, v in t.items() if isinstance(v, str)}, "lang": lang, "tag": rel[0], **{"url_" + k: v for k, v in rel[1].items()}}
    s = re.sub(r"\{\{!(\w+)\}\}", lambda m: made[m[1]], tpl)
    return re.sub(r"\{\{(\w+)\}\}", lambda m: html.escape(flat[m[1]], quote=True), s)


def shape(v):
    return {k: shape(x) for k, x in v.items() if k not in ("title", "text", "alt", "name")} if isinstance(v, dict) else [shape(x) for x in v] if isinstance(v, list) else type(v).__name__


def french(s):
    """the apostrophe of print, and no line that starts with a colon or ends with an opening quote"""
    return re.sub(r"« ?(.*?) ?»", "«\u00a0\\1\u00a0»", re.sub(r" ([:?!;])", "\u00a0\\1", s.replace("'", "’")))


def each(v, f):
    return {k: each(x, f) for k, x in v.items()} if isinstance(v, dict) else [each(x, f) for x in v] if isinstance(v, list) else f(v) if isinstance(v, str) else v


def main(out):
    text = json.load(open(os.path.join(HERE, "text.json"), encoding="utf-8"))
    text["fr"] = each(text["fr"], french)
    if shape(text["fr"]) != shape(text["en"]):
        sys.exit("text.json: the two languages do not have the same words")
    rel = release()
    tpl = open(os.path.join(HERE, "page.html"), encoding="utf-8").read()
    shutil.copytree(os.path.join(HERE, "static"), out, dirs_exist_ok=True)
    for lang, where in (("fr", ""), ("en", "en")):
        s = page(lang, text[lang], tpl, rel)
        for ref in re.findall(r'(?:src|href)="(/[^"#]*)"', s):
            p = os.path.join(out, ref.strip("/"))
            if not (os.path.isfile(p) or ref in ("/", "/en/")):
                sys.exit(f"{lang}: {ref} is not there")
        os.makedirs(os.path.join(out, where), exist_ok=True)
        open(os.path.join(out, where, "index.html"), "w", encoding="utf-8").write(s)
    print(f"written to {out}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "dist"))
