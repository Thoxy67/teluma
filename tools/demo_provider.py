#!/usr/bin/env python3
"""The made-up provider of the README's pictures: an Xtream Codes account with invented channels, films and series.

Usage: python3 -I tools/demo_provider.py WORK_DIR [PORT [fr]]      (needs ffmpeg, rsvg-convert and ImageMagick)

The logos and posters are made here, from free photos fetched once (Unsplash licence through picsum.photos, CC0 from
StockSnap): no real channel, film or club. WORK_DIR keeps them. fr: programmes, genres and stories in French. Then, on the device: adb reverse tcp:PORT tcp:PORT, and an Xtream playlist http://127.0.0.1:PORT, demo / demo.
"""
import base64, http.server, json, os, random, re, subprocess, sys, time, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor

WORK = os.path.abspath(sys.argv[1]); PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 8097
FR = int("fr" in sys.argv[3:])
BASE = f"http://127.0.0.1:{PORT}"
os.makedirs(WORK, exist_ok=True)

CHANNELS = [  # name, group, colours, mark (drawn in a 100 x 100 box)
    ("Aurora One", "General", "#ff7a59", "#7b2ff7", '<path d="M10 78A40 40 0 0 1 90 78Z"/><path d="M50 8v18M14 24l12 13M86 24 74 37" stroke-width="9"/>'),
    ("Northlight", "General", "#12305c", "#0b1c38", '<path d="M50 4 61 39 96 50 61 61 50 96 39 61 4 50 39 39Z"/>'),
    ("Meridian", "General", "#0fb5ae", "#0a6c74", '<g fill="none" stroke-width="9"><circle cx="50" cy="50" r="40"/><ellipse cx="50" cy="50" rx="17" ry="40"/><path d="M10 50h80"/></g>'),
    ("Canal Lumen", "General", "#ffcf3f", "#f39a1d", '<g fill="#1d1a12"><circle cx="50" cy="50" r="24"/><path d="M46 2h8v16h-8zM46 82h8v16h-8zM2 46h16v8H2zM82 46h16v8H82z"/></g>'),
    ("Atlas Sport 1", "Sport", "#e4002b", "#9c001d", '<text x="50" y="86" font-size="104" font-weight="900" font-style="italic" text-anchor="middle">1</text>'),
    ("Atlas Sport 2", "Sport", "#0057e0", "#00318a", '<text x="50" y="86" font-size="104" font-weight="900" font-style="italic" text-anchor="middle">2</text>'),
    ("Stadium+", "Sport", "#0a8f4d", "#04512b", '<path d="M38 8h24v30h30v24H62v30H38V62H8V38h30z"/>'),
    ("Velocity", "Sport", "#1b1c22", "#08080b", '<path d="M8 20h30l14 42 22-42h20L58 88H42z" fill="#ff4d2e"/>'),
    ("Cinema Nova", "Films", "#5b1fb8", "#220a55", '<path d="m50 4 13 31 33 3-25 22 8 33-29-18-29 18 8-33L4 38l33-3z"/>'),
    ("Silver Reel", "Films", "#c9ced6", "#7f8794", '<g fill="#14161a"><path fill-rule="evenodd" d="M50 6a44 44 0 1 0 0 88 44 44 0 0 0 0-88zm0 12a11 11 0 1 1 0 22 11 11 0 0 1 0-22zM29 39a11 11 0 1 1 0 22 11 11 0 0 1 0-22zm42 0a11 11 0 1 1 0 22 11 11 0 0 1 0-22zM50 60a11 11 0 1 1 0 22 11 11 0 0 1 0-22z"/></g>'),
    ("Polar 24", "News", "#e8f4ff", "#a9d2f5", '<text x="50" y="80" font-size="84" font-weight="900" text-anchor="middle" fill="#0b3a75" letter-spacing="-5">24</text>'),
    ("World Desk", "News", "#c1121f", "#780000", '<path d="M8 22h84v12H8zM8 45h84v12H8zM8 68h54v12H8z"/>'),
    ("Terra Wild", "Discovery", "#2f6b2f", "#143a1b", '<path d="M50 6C84 30 88 66 50 94 12 66 16 30 50 6z"/><path d="M50 30v64" stroke="#1d4a22" stroke-width="7"/>'),
    ("Orbit Science", "Discovery", "#111a3d", "#05081a", '<circle cx="50" cy="50" r="17" fill="#7fd4ff"/><ellipse cx="50" cy="50" rx="46" ry="17" fill="none" stroke-width="7" transform="rotate(-28 50 50)"/>'),
    ("Little Comet", "Kids", "#ff9ecb", "#ff5fa2", '<circle cx="68" cy="68" r="24"/><path d="M8 10 56 50M8 38l38 28M36 8l26 34" stroke-width="10"/>'),
    ("Pixel Box", "Kids", "#ffd400", "#ffad00", '<g fill="#d6336c"><path d="M10 10h36v36H10z"/><path d="M54 54h36v36H54z"/></g><g fill="#1c7ed6"><path d="M54 10h36v36H54z"/><path d="M10 54h36v36H10z"/></g>')]
SHOWS = {
    "General": [("Morning Edition", "Le Grand Matin"), ("Kitchen Stories", "Histoires de cuisine"), ("City Lights", "Lumières de la ville"), ("House Hunters", "La Maison idéale"), ("The Long Weekend", "Le Grand Week-end"), ("Late Talk", "On refait la soirée"), ("Quiz Hour", "L'Heure du quiz")],
    "Sport": [("Football: Northport - Westhaven", "Football : Port-Nord - Valmer"), ("Football: Port Ellis - Marlow", "Football : Hautecombe - Rivemont"), ("Football: Alta - Rivermouth", "Football : Saint-Brac - Clairval"),
              ("Football: Kingsbay - Orrin", "Football : Montfer - Orvanne"), ("Sports Tonight", "Le Journal des sports")],
    "Films": [("The Clockmaker", "The Clockmaker"), ("Paper Moons", "Paper Moons"), ("Northern Road", "Northern Road"), ("Silver Tide", "Silver Tide"), ("Wild Atlas", "Wild Atlas"), ("A Quiet Harbour", "A Quiet Harbour")],
    "News": [("World News", "Le Journal"), ("Business Report", "Le Point éco"), ("The Interview", "Le Grand Entretien"), ("Weather & Travel", "Météo et voyages"), ("Evening News", "L'Édition du soir")],
    "Discovery": [("Rivers of Ice", "Fleuves de glace"), ("Night Sky", "Le Ciel la nuit"), ("Big Cats of the Plain", "Les Grands Félins de la plaine"), ("Deep Blue", "Le Grand Bleu profond"), ("The Last Glacier", "Le Dernier Glacier")],
    "Kids": [("Captain Comet", "Capitaine Comète"), ("Robot Club", "Le Club des robots"), ("The Paper Dragon", "Le Dragon de papier"), ("Story Time", "L'Heure du conte"), ("Moon Farm", "La Ferme sur la Lune")]}
WORDS = {"General": "Général", "Kids": "Jeunesse", "News": "Infos", "Discovery": "Découverte", "Drama": "Drame", "Adventure": "Aventure", "Science fiction": "Science-fiction", "Fantasy": "Fantastique", "Comedy": "Comédie",
         "Thriller": "Thriller", "Season": "Saison"}
# title, year, genre, rating, photo (picsum.photos: Unsplash licence, no person to recognise), type of the title
FILMS = [("The Clockmaker", 2024, "Drama", 8.1, 175, "serif"), ("Midnight Ferry", 2026, "Thriller", 7.8, 249, "tall"), ("Summit", 2024, "Adventure", 7.7, 906, "wide"), ("The Red Dune", 2026, "Science fiction", 8.6, 184, "tall"),
    ("Orbit Nine", 2025, "Science fiction", 8.0, 967, "wide"), ("The Glass Forest", 2024, "Fantasy", 7.1, 227, "serif"), ("Hollow Moon", 2025, "Fantasy", 7.3, 903, "tall"), ("Low Season", 2022, "Comedy", 6.8, 655, "bold"),
    ("Silver Tide", 2023, "Thriller", 6.9, 914, "serif"), ("Northern Road", 2022, "Adventure", 7.2, 563, "tall"), ("Last Light", 2026, "Thriller", 7.5, 870, "bold"), ("A Quiet Harbour", 2025, "Drama", 7.9, 867, "serif"),
    ("Wild Atlas", 2025, "Adventure", 8.3, 177, "bold"), ("Paper Moons", 2023, "Drama", 7.4, 884, "serif")]
SERIES = [("The Signal", 2026, "Science fiction", 8.8, 1079, "wide"), ("Night Shift", 2024, "Thriller", 7.2, 579, "tall"), ("Cold Valley", 2024, "Thriller", 8.0, 684, "bold"), ("Copper Coast", 2025, "Adventure", 7.9, 900, "tall"),
    ("Seven Winters", 2023, "Drama", 7.6, 559, "serif"), ("Harbour Lights", 2025, "Drama", 8.4, 122, "serif"), ("The Cartographers", 2026, "Adventure", 8.2, 1015, "serif")]
PLOT = ("When the lights of the old observatory come back on after thirty years, two strangers follow the signal into the mountains, and find that somebody has been expecting them.",
        "Trente ans après, les lumières du vieil observatoire se rallument. Deux inconnus suivent le signal dans la montagne et découvrent que quelqu'un les attendait.")
CAST = "Mara Ellison, Tomas Reyk, Ines Calder, Jonah Vale"
EPISODES = [("The Observatory", "L'Observatoire", 974), ("Two Strangers", "Deux inconnus", 688), ("Below the Ridge", "Sous la crête", 918), ("First Snow", "Première neige", 571), ("The Second Signal", "Le Second Signal", 901), ("What the Sea Kept", "Ce que la mer a gardé", 969)]
LIVE = {"Sport": "https://cdn.stocksnap.io/img-thumbs/960w/POIHJNTKDB.jpg", "Films": 1019, "Discovery": 1074, "News": 1067, "General": 195, "Kids": 639}  # CC0 (StockSnap), or a photo as above


def tr(pair): return pair[FR]
def word(w): return WORDS.get(w, w) if FR else w


# ---- the pictures
def photo(what, w, h):
    """a photo kept in WORK, cut to w x h"""
    name = f"photo-{re.sub(r'[^0-9A-Za-z]', '', str(what))[-14:]}-{w}x{h}.jpg"; out = os.path.join(WORK, name)
    if not os.path.exists(out):
        url = what if isinstance(what, str) else f"https://picsum.photos/id/{what}/{w}/{h}.jpg"
        data = urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "demo-provider/1.0"}), timeout=60).read()
        open(out + ".tmp", "wb").write(data)
        subprocess.run(["magick", out + ".tmp", "-resize", f"{w}x{h}^", "-gravity", "center", "-extent", f"{w}x{h}", "-quality", "92", out], check=True); os.remove(out + ".tmp")
    return out


TYPES = {  # of the titles: family, weight, letter spacing (em), width of a letter (em), upper case
    "serif": ("C059, Noto Serif, serif", 400, .02, .60, False), "tall": ("Fira Sans Compressed, Fira Sans Condensed, sans-serif", 700, .02, .47, True),
    "wide": ("Fira Sans, Noto Sans, sans-serif", 300, .34, .98, True), "bold": ("Fira Sans, Noto Sans, sans-serif", 900, -.02, .66, True)}


def poster(out, title, sub, pic, kind):
    family, weight, gap, letter, upper = TYPES[kind]; w, h = 600, 900; lines = []
    for t in title.split():
        if lines and (len(lines[-1]) < 4 or len(t) < 3): lines[-1] += " " + t
        else: lines.append(t)
    size = min(150, w * .84 / max(map(len, lines)) / letter); y = h * .87 - (len(lines) - 1) * size * 1.0
    o = [f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="{w}" height="{h}"><defs><linearGradient id="d" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-opacity=".25"/>'
         f'<stop offset=".25" stop-opacity="0"/><stop offset=".5" stop-opacity=".1"/><stop offset="1" stop-opacity=".88"/></linearGradient></defs>'
         f'<image width="{w}" height="{h}" xlink:href="data:image/jpeg;base64,{base64.b64encode(open(photo(pic, w, h), "rb").read()).decode()}"/><rect width="{w}" height="{h}" fill="url(#d)"/>']
    for i, line in enumerate(lines):
        o.append(f'<text x="{w / 2 + size * gap / 2:.0f}" y="{y + i * size:.0f}" font-family="{family}" font-weight="{weight}" font-size="{size:.0f}" letter-spacing="{size * gap:.1f}" fill="#fff" text-anchor="middle">{line.upper() if upper else line}</text>')
    o.append(f'<text x="{w / 2}" y="{h * .945:.0f}" font-family="Fira Sans, Noto Sans, sans-serif" font-size="23" letter-spacing="3" fill="#fff" opacity=".8" text-anchor="middle">{sub}</text></svg>')
    png(out, "".join(o))


def logo(name, a, b, mark):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="400" height="250"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="{a}"/><stop offset="1" stop-color="{b}"/></linearGradient></defs>'
            f'<rect width="400" height="250" rx="34" fill="url(#g)"/><g transform="translate(118 43) scale(1.64)" fill="#fff" stroke="none" font-family="Fira Sans, Noto Sans, sans-serif">{mark.replace("stroke-width", "stroke=" + chr(34) + "#fff" + chr(34) + " stroke-width", 1) if "stroke=" not in mark else mark}</g></svg>')


def png(name, svg):
    out = os.path.join(WORK, name)
    if not os.path.exists(out):
        src = out + ".svg"; open(src, "w").write(svg)
        subprocess.run(["rsvg-convert", "--unlimited", "-o", src + ".png", src], check=True)
        subprocess.run(["magick", src + ".png", "-quality", "90", out], check=True); os.remove(src); os.remove(src + ".png")
    return out


def video(name, still):
    """a slow camera move over a photo"""
    out = os.path.join(WORK, name)
    if os.path.exists(out): return
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-loop", "1", "-framerate", "25", "-i", still, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", "20", "-vf",
                    "scale=1400:788,crop=1280:720:'60+50*sin(2*PI*t/20)':'34+20*cos(2*PI*t/20)',format=yuv420p", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-g", "25", "-c:a", "aac", "-b:a", "96k", "-f", "mpegts", out], check=True)


def draw():
    with ThreadPoolExecutor(6) as ex:
        jobs = [ex.submit(png, f"logo{i}.png", logo(c[0], c[2], c[3], c[4])) for i, c in enumerate(CHANNELS)]
        for kind, l in (("m", FILMS), ("s", SERIES)):
            for i, (t, y, g, _, pic, face) in enumerate(l):
                jobs += [ex.submit(poster, f"{kind}{i}.jpg", t, str(y), pic, face), ex.submit(photo, pic, 1280, 720)]
        jobs += [ex.submit(photo, e[2], 640, 360) for e in EPISODES] + [ex.submit(photo, p, 1400, 788) for p in LIVE.values()]
        for x in jobs: x.result()
    with ThreadPoolExecutor(3) as ex: list(ex.map(lambda a: video(f"{a[0]}.ts", photo(a[1], 1400, 788)), LIVE.items()))


# ---- the account

def guide():
    """programmes from yesterday to tomorrow; at any time the sport channels show a game"""
    now = int(time.time()); start = (now // 86400 - 1) * 86400
    for i, (name, grp, *_) in enumerate(CHANNELS):
        r = random.Random(i * 7 + start); t = start; n = r.randrange(9); l = SHOWS[grp]
        while t < start + 3 * 86400:
            d = r.choice([90, 105, 120] if grp in ("Sport", "Films") else [30, 45, 60, 60, 90]) * 60
            yield i, t, t + d, tr(l[n % len(l)]), grp; t += d; n += 1


def xmltv():
    f = lambda t: time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(t))
    o = ['<?xml version="1.0" encoding="UTF-8"?><tv>'] + [f'<channel id="demo{i}"><display-name>{c[0]}</display-name></channel>' for i, c in enumerate(CHANNELS)]
    for i, a, b, t, g in guide():
        d = (("All the action live, with analysis from the touchline.", "Le match en direct, commenté du bord du terrain.") if g == "Sport" else ("Stories, people and places, with a new guest every day.", "Des histoires, des lieux et un nouvel invité chaque jour."))[FR]
        o.append(f'<programme channel="demo{i}" start="{f(a)}" stop="{f(b)}"><title>{t.replace("&", "&amp;")}</title><desc>{d}</desc><category>{word(g)}</category></programme>')
    return "".join(o) + "</tv>"


def cats(names): return [{"category_id": str(i + 1), "category_name": word(n), "parent_id": 0} for i, n in enumerate(names)]


GROUPS = list(dict.fromkeys(c[1] for c in CHANNELS)); GENRES = sorted({f[2] for f in FILMS}); SGENRES = sorted({f[2] for f in SERIES})


def api(q):
    a = q.get("action", ""); n = int(time.time())
    if not a:
        return {"user_info": {"username": "demo", "password": "demo", "auth": 1, "status": "Active", "exp_date": str(n + 86400 * 365), "max_connections": "2", "active_cons": "0", "allowed_output_formats": ["ts"]},
                "server_info": {"url": "127.0.0.1", "port": str(PORT), "server_protocol": "http", "timezone": "UTC", "timestamp_now": n}}
    if a == "get_live_categories": return cats(GROUPS)
    if a == "get_live_streams":
        return [{"num": i + 1, "name": c[0], "stream_type": "live", "stream_id": 100 + i, "stream_icon": f"{BASE}/logo{i}.png", "epg_channel_id": f"demo{i}", "category_id": str(GROUPS.index(c[1]) + 1),
                 "tv_archive": 1, "tv_archive_duration": 3} for i, c in enumerate(CHANNELS)]
    if a == "get_vod_categories": return cats(GENRES)
    if a == "get_vod_streams":
        return [{"num": i + 1, "name": f"{t} ({y})", "stream_id": 500 + i, "stream_icon": f"{BASE}/m{i}.jpg", "rating": str(r), "year": str(y), "added": str(n - i * 86400), "category_id": str(GENRES.index(g) + 1),
                 "container_extension": "ts"} for i, (t, y, g, r, *_) in enumerate(FILMS)]
    if a == "get_vod_info":
        i = int(q.get("vod_id", 500)) - 500; t, y, g, r, pic, _ = FILMS[i]
        return {"info": {"name": t, "plot": tr(PLOT), "genre": word(g), "cast": CAST, "director": "Lena Moreau", "releasedate": f"{y}-03-12", "rating": r, "duration_secs": 6720, "duration": "01:52:00", "movie_image": f"{BASE}/m{i}.jpg",
                         "backdrop_path": [f"{BASE}/photo-{pic}-1280x720.jpg"]}, "movie_data": {"stream_id": 500 + i, "name": t, "container_extension": "ts"}}
    if a == "get_series_categories": return cats(SGENRES)
    if a == "get_series":
        return [{"num": i + 1, "name": t, "series_id": 700 + i, "cover": f"{BASE}/s{i}.jpg", "plot": tr(PLOT), "genre": word(g), "cast": CAST, "rating": str(r), "releaseDate": f"{y}-01-10", "backdrop_path": [f"{BASE}/photo-{SERIES[i][4]}-1280x720.jpg"],
                 "category_id": str(SGENRES.index(g) + 1), "last_modified": str(n)} for i, (t, y, g, r, *_) in enumerate(SERIES)]
    if a == "get_series_info":
        i = int(q.get("series_id", 700)) - 700; t, y, g, r, pic, _ = SERIES[i]
        return {"seasons": [{"season_number": s, "name": f"{word('Season')} {s}"} for s in (1, 2)], "info": {"name": t, "cover": f"{BASE}/s{i}.jpg", "plot": tr(PLOT), "cast": CAST, "genre": word(g), "rating": r, "releaseDate": f"{y}-01-10",
                "backdrop_path": [f"{BASE}/photo-{pic}-1280x720.jpg"]},
                "episodes": {str(s): [{"id": str(9000 + i * 100 + s * 10 + e), "episode_num": e + 1, "title": tr(ep), "container_extension": "ts", "season": s,
                                       "info": {"plot": tr(PLOT), "duration_secs": 2940, "movie_image": f"{BASE}/photo-{ep[2]}-640x360.jpg"}} for e, ep in enumerate(EPISODES)] for s in (1, 2)}}
    return []


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    def log_message(self, *a): pass

    def send(self, data, kind):
        self.send_response(200); self.send_header("Content-Type", kind); self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path); q = dict(urllib.parse.parse_qsl(u.query)); name = os.path.basename(u.path)
        if u.path == "/player_api.php": return self.send(json.dumps(api(q)).encode(), "application/json")
        if u.path == "/xmltv.php": return self.send(xmltv().encode(), "application/xml")
        f = os.path.join(WORK, name)
        if name.endswith((".png", ".jpg")) and os.path.isfile(f): return self.send(open(f, "rb").read(), "image/" + ("png" if name.endswith("png") else "jpeg"))
        if name.split(".")[0].isdigit():
            n = int(name.split(".")[0]) - 100; g = CHANNELS[n][1] if 0 <= n < len(CHANNELS) else "Films"
            src = f"{g}.ts"
            self.send_response(200); self.send_header("Content-Type", "video/mp2t"); self.end_headers()
            p = subprocess.Popen(["ffmpeg", "-v", "error", "-readrate", "1", "-readrate_initial_burst", "6", "-stream_loop", "-1", "-i", os.path.join(WORK, src), "-c", "copy", "-f", "mpegts", "-"], stdout=subprocess.PIPE)
            try:
                while d := p.stdout.read(18800): self.wfile.write(d)
            except OSError: pass
            finally: p.kill(); p.wait()
            return
        self.send_error(404)


if __name__ == "__main__":
    draw(); print("ready", BASE, flush=True)
    http.server.ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
