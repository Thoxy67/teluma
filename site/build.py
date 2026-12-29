#!/usr/bin/env python3
"""The page of https://teluma.thoxy.xyz: python3 -I site/build.py [OUT] writes it (French at /, English at /en/).

The words are in text.json, the page in page.html ({{key}}: a text, escaped; {{!key}}: made here), the rest in static/.
Fails when a word is missing in a language or a file the page names is not there: nothing broken is put online.
"""
import hashlib, html, json, os, re, shutil, sys, urllib.request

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


def icon(name):
    """an icon of Lucide (site/icons), drawn in the page"""
    s = open(os.path.join(HERE, "icons", name + ".svg"), encoding="utf-8").read()
    return re.sub(r"\s+", " ", re.sub(r'<!--.*?-->|\sclass="[^"]*"', "", s, flags=re.S)).replace("<svg", '<svg class="i" aria-hidden="true"', 1).strip()


def page(lang, t, tpl, rel):
    films = [f"m{i}" for i in range(14)] + [f"s{i}" for i in range(7)]
    # each row twice: long enough for an ultrawide screen
    wall = lambda l: "".join(f'<img src="/img/poster-{p}.webp" alt="" width="280" height="420" fetchpriority="low">' for p in l * 2)
    esc = html.escape
    points = lambda l: "".join(f"<li>{icon(i)}<div><h3>{esc(k)}</h3><p>{esc(v)}</p></div></li>" for i, k, v in l)
    made = {
        **{k: points(t[k]) for k in ("tv_points", "qr_points", "films_points", "more", "specs", "steps")},
        "linked_points": "".join(f"<li>{icon(i)}<p>{esc(v)}</p></li>" for i, v in t["linked_points"]),
        "wall_1": wall(films[1::2] + films[::2]), "wall_2": wall(films[14:] + films[:14]),
    }
    flat = {**{k: v for k, v in t.items() if isinstance(v, str)}, "lang": lang, "tag": rel[0], **{"url_" + k: v for k, v in rel[1].items()}}
    s = re.sub(r"\{\{!(\w+)\}\}", lambda m: icon(m[1][2:].replace("_", "-")) if m[1].startswith("i_") else made[m[1]], tpl)
    return re.sub(r"\{\{(\w+)\}\}", lambda m: html.escape(flat[m[1]], quote=True), s)


def shape(v):
    return {k: shape(x) for k, x in v.items() if k not in ("title", "text", "alt", "name")} if isinstance(v, dict) else [shape(x) for x in v] if isinstance(v, list) else type(v).__name__


def french(s):
    """the apostrophe of print, and no line that starts with a colon or ends with an opening quote"""
    return re.sub(r"« ?(.*?) ?»", "«\u00a0\\1\u00a0»", re.sub(r" ([:?!;])", "\u00a0\\1", s.replace("'", "’")))


def each(v, f):
    return {k: each(x, f) for k, x in v.items()} if isinstance(v, dict) else [each(x, f) for x in v] if isinstance(v, list) else f(v) if isinstance(v, str) else v


def stamp(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()[:10]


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
        # the address of a file follows its content: a new page never meets the old style or pictures of a browser's cache
        s = re.sub(r'((?:src|href)=")(/[^"#?]*\.(?:css|js|webp|svg))"', lambda m: f'{m[1]}{m[2]}?{stamp(os.path.join(out, m[2][1:]))}"', s)
        os.makedirs(os.path.join(out, where), exist_ok=True)
        open(os.path.join(out, where, "index.html"), "w", encoding="utf-8").write(s)
    print(f"written to {out}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "dist"))
