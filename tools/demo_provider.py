#!/usr/bin/env python3
"""The made-up provider of the README's pictures: an Xtream Codes account with invented channels, films and series.

Usage: python3 -I tools/demo_provider.py WORK_DIR [PORT]      (needs ffmpeg, rsvg-convert and ImageMagick)

Every picture is drawn here (landscapes from a seed), so nothing shown belongs to anybody. WORK_DIR keeps what was
drawn. Then, on the device: adb reverse tcp:PORT tcp:PORT, and an Xtream playlist http://127.0.0.1:PORT, demo / demo.
"""
import http.server, json, math, os, random, subprocess, sys, time, urllib.parse
from concurrent.futures import ThreadPoolExecutor

WORK = os.path.abspath(sys.argv[1]); PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 8097
BASE = f"http://127.0.0.1:{PORT}"
os.makedirs(WORK, exist_ok=True)

CHANNELS = [  # name, group, short name, colour
    ("Aurora One", "General", "A1", "#3b82f6"), ("Northlight", "General", "NL", "#6366f1"), ("Meridian", "General", "ME", "#0ea5e9"),
    ("Canal Lumen", "General", "LU", "#8b5cf6"), ("Atlas Sport 1", "Sport", "AS1", "#16a34a"), ("Atlas Sport 2", "Sport", "AS2", "#0d9488"),
    ("Stadium+", "Sport", "S+", "#22c55e"), ("Velocity", "Sport", "VE", "#dc2626"), ("Cinema Nova", "Films", "CN", "#be123c"),
    ("Silver Reel", "Films", "SR", "#a16207"), ("Polar 24", "News", "P24", "#0284c7"), ("World Desk", "News", "WD", "#1d4ed8"),
    ("Terra Wild", "Discovery", "TW", "#4d7c0f"), ("Orbit Science", "Discovery", "OS", "#7c3aed"), ("Little Comet", "Kids", "LC", "#f59e0b"),
    ("Pixel Box", "Kids", "PB", "#ec4899")]
SHOWS = {
    "General": ["Morning Edition", "Kitchen Stories", "The Daily Brief", "City Lights", "House Hunters", "Open House", "The Long Weekend", "Late Talk", "Quiz Hour"],
    "Sport": ["Football: Arsenal - Chelsea", "Tennis: Paris Masters, semi-final", "Football: Lyon - Monaco", "Basketball: Boston Celtics - Miami Heat",
              "Rugby: Toulouse - La Rochelle", "Formula 1: Monaco Grand Prix", "Football: Real Madrid - Barcelona", "Cycling: Mountain Stage", "Sports Tonight"],
    "Films": ["The Clockmaker", "Paper Moons", "Northern Road", "Silver Tide", "Wild Atlas", "A Quiet Harbour"],
    "News": ["World News", "Business Report", "The Interview", "Weather & Travel", "Evening News"],
    "Discovery": ["Rivers of Ice", "Night Sky", "Forest Giants", "Deep Blue", "The Last Glacier"],
    "Kids": ["Captain Comet", "Robot Club", "The Paper Dragon", "Story Time", "Moon Farm"]}
FILMS = [("The Clockmaker", 2024, "Drama", 8.1), ("Paper Moons", 2023, "Drama", 7.4), ("A Quiet Harbour", 2025, "Drama", 7.9), ("Northern Road", 2022, "Adventure", 7.2),
    ("Silver Tide", 2023, "Thriller", 6.9), ("Wild Atlas", 2025, "Adventure", 8.3), ("Summit", 2024, "Adventure", 7.7), ("The Red Dune", 2026, "Science fiction", 8.6),
    ("Last Light", 2026, "Thriller", 7.5), ("Orbit Nine", 2025, "Science fiction", 8.0), ("The Glass Forest", 2024, "Fantasy", 7.1), ("Low Season", 2022, "Comedy", 6.8),
    ("Midnight Ferry", 2026, "Thriller", 7.8), ("Hollow Moon", 2025, "Fantasy", 7.3)]
SERIES = [("Harbour Lights", 2025, "Drama", 8.4), ("The Signal", 2026, "Science fiction", 8.8), ("Cold Valley", 2024, "Thriller", 8.0), ("Seven Winters", 2023, "Drama", 7.6),
    ("Copper Coast", 2025, "Adventure", 7.9), ("Night Shift", 2024, "Comedy", 7.2), ("The Cartographers", 2026, "Adventure", 8.2)]
PLOT = "When the lights of the old observatory come back on after thirty years, two strangers follow the signal into the mountains, and find that somebody has been expecting them."
CAST = "Mara Ellison, Tomas Reyk, Ines Calder, Jonah Vale"

# ---- the pictures

SKIES = [("#1e1b4b", "#be185d", "#fdba74"), ("#0c4a6e", "#0891b2", "#fde68a"), ("#111827", "#4338ca", "#f0abfc"), ("#431407", "#ea580c", "#fde047"),
         ("#022c22", "#0f766e", "#a7f3d0"), ("#0f172a", "#1d4ed8", "#bae6fd"), ("#3b0764", "#a21caf", "#fecdd3"), ("#1c1917", "#9a3412", "#fed7aa")]


def mix(a, b, t):
    x = [int(a[i:i + 2], 16) for i in (1, 3, 5)]; y = [int(b[i:i + 2], 16) for i in (1, 3, 5)]
    return "#" + "".join(f"{round(p + (q - p) * t):02x}" for p, q in zip(x, y))


def scene(seed, w, h, title=None, sub=None, wide=1):
    """a landscape: sky, sun, ridges one behind the other; wide > 1: drawn wider than the view (the videos pan over it)"""
    r = random.Random(seed); top, mid, low = SKIES[seed % len(SKIES)]; W = w * wide
    o = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{h}"><defs><linearGradient id="s" x1="0" y1="0" x2="0" y2="1">'
         f'<stop offset="0" stop-color="{top}"/><stop offset=".55" stop-color="{mid}"/><stop offset=".85" stop-color="{low}"/></linearGradient>'
         '<linearGradient id="d" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-opacity="0"/><stop offset="1" stop-opacity=".85"/></linearGradient></defs>'
         f'<rect width="{W}" height="{h}" fill="url(#s)"/>']
    for _ in range(int(70 * wide)):
        o.append(f'<circle cx="{r.random() * W:.0f}" cy="{r.random() ** 2 * h * .5:.0f}" r="{r.uniform(.4, 1.6) * h / 600:.1f}" fill="#fff" opacity="{r.uniform(.2, .8):.2f}"/>')
    x, y, s = W * r.uniform(.3, .7), h * r.uniform(.34, .5), min(w, h) * r.uniform(.11, .19)
    for k, op in ((2.1, .10), (1.5, .16), (1, .95)):
        o.append(f'<circle cx="{x:.0f}" cy="{y:.0f}" r="{s * k:.0f}" fill="{mix(low, "#ffffff", .45)}" opacity="{op}"/>')
    for i in range(5):
        base = h * (.52 + .1 * i); amp = h * (.17 - .02 * i); f = [(r.uniform(.6, 1.4) * n * 2 * math.pi / w, r.random() * 7, 1 / n) for n in (1, 2, 4, 9, 19)]
        pts = " ".join(f"{px},{base - amp * .5 * sum(a * abs(math.sin(px * q / 2 + p)) for q, p, a in f):.1f}" for px in range(0, int(W) + 6, 5))
        o.append(f'<polygon points="0,{h} {pts} {W},{h}" fill="{mix(mix(mid, low, .35), "#05070d", .22 + .19 * i)}"/>')
    if title:
        words, lines = title.upper().split(), []
        for word in words:
            if lines and len(lines[-1]) + len(word) < 10: lines[-1] += " " + word
            else: lines.append(word)
        o.append(f'<rect y="{h * .45}" width="{W}" height="{h * .55}" fill="url(#d)"/>')
        size = min(w * .135, w * .84 / max(map(len, lines)) / .62)
        for i, line in enumerate(lines):
            o.append(f'<text x="{w / 2}" y="{h * .9 - (len(lines) - 1 - i) * size * 1.08:.0f}" font-family="Fira Sans, Noto Sans, DejaVu Sans, sans-serif" font-weight="700" '
                     f'font-size="{size:.0f}" fill="#fff" text-anchor="middle">{line}</text>')
        if sub: o.append(f'<text x="{w / 2}" y="{h * .955:.0f}" font-family="Fira Sans, Noto Sans, sans-serif" font-size="{w * .045:.0f}" letter-spacing="2" fill="#fff" opacity=".75" text-anchor="middle">{sub}</text>')
    return "".join(o) + "</svg>"


def pitch(w, h):
    """a football pitch from the stand, for the sport channels"""
    o = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}"><rect width="{w}" height="{h}" fill="#0b1220"/>']
    r = random.Random(5)
    for _ in range(5200):
        y = r.random() * h * .3
        o.append(f'<circle cx="{r.random() * w:.0f}" cy="{y:.0f}" r="{r.uniform(1.6, 3.4):.1f}" fill="{r.choice(["#1d4ed8", "#e2e8f0", "#334155", "#dc2626", "#475569", "#1e293b"])}" opacity=".75"/>')
    o.append(f'<rect y="{h * .3}" width="{w}" height="{h * .035}" fill="#0f172a"/>')
    for i in range(14):
        a, b = (i / 14 * 1.0), ((i + 1) / 14 * 1.0); t = lambda u, k: w * (.5 + (u - .5) * k)
        o.append(f'<polygon points="{t(a, 1.1):.0f},{h * .335} {t(b, 1.1):.0f},{h * .335} {t(b, 2.1):.0f},{h} {t(a, 2.1):.0f},{h}" fill="{"#15803d" if i % 2 else "#16a34a"}"/>')
    line = 'fill="none" stroke="#fff" stroke-width="4" opacity=".85"'
    o.append(f'<path d="M{w * .5},{h * .36}V{h}M{w * .02},{h * .365}H{w * .98}" {line}/><ellipse cx="{w * .5}" cy="{h * .64}" rx="{w * .15}" ry="{h * .11}" {line}/>')
    for i in range(18):
        x, y = w * r.uniform(.08, .92), h * r.uniform(.42, .92); s = h * .032 * (.6 + y / h); c = "#ef4444" if i % 2 else "#f8fafc"
        o.append(f'<ellipse cx="{x:.0f}" cy="{y + s * 2.1:.0f}" rx="{s * 1.1:.0f}" ry="{s * .25:.0f}" opacity=".3"/><path d="M{x - s * .3:.0f},{y + s:.0f}l-{s * .25:.0f},{s}M{x + s * .3:.0f},{y + s:.0f}l{s * .3:.0f},{s}" stroke="#d6a77a" stroke-width="{s * .28:.0f}"/>'
                 f'<rect x="{x - s * .5:.0f}" y="{y - s * .4:.0f}" width="{s:.0f}" height="{s * 1.5:.0f}" rx="{s * .3:.0f}" fill="{c}"/><circle cx="{x:.0f}" cy="{y - s * .75:.0f}" r="{s * .34:.0f}" fill="#d6a77a"/>')
    o.append(f'<circle cx="{w * .56}" cy="{h * .7}" r="{h * .011}" fill="#fff"/></svg>')
    return "".join(o)


def logo(short, colour):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="320" height="200"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="{mix(colour, "#ffffff", .25)}"/>'
            f'<stop offset="1" stop-color="{mix(colour, "#000000", .35)}"/></linearGradient></defs><rect width="320" height="200" rx="36" fill="url(#g)"/>'
            f'<text x="160" y="136" font-family="Fira Sans, Noto Sans, sans-serif" font-weight="800" font-size="{104 if len(short) < 3 else 88}" fill="#fff" text-anchor="middle">{short}</text></svg>')


def png(name, svg):
    out = os.path.join(WORK, name)
    if not os.path.exists(out):
        src = out + ".svg"; open(src, "w").write(svg)
        subprocess.run(["rsvg-convert", "-o", src + ".png", src], check=True)
        subprocess.run(["magick", src + ".png", "-quality", "90", out], check=True); os.remove(src); os.remove(src + ".png")
    return out


def video(name, still, w, pan):
    out = os.path.join(WORK, name)
    if os.path.exists(out): return
    move = f"crop={w}:720:'(iw-{w})/2*(1+sin(2*PI*t/20))':0" if pan else f"scale=1344:756,crop=1280:720:'32+30*sin(2*PI*t/20)':'18+10*cos(2*PI*t/20)'"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-loop", "1", "-framerate", "25", "-i", still, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", "20", "-vf", move + ",format=yuv420p",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-g", "25", "-c:a", "aac", "-b:a", "96k", "-f", "mpegts", out], check=True)


def draw():
    jobs = [(f"logo{i}.png", logo(c[2], c[3])) for i, c in enumerate(CHANNELS)]
    for kind, l in (("m", FILMS), ("s", SERIES)):
        for i, (t, y, g, _) in enumerate(l):
            seed = i + (0 if kind == "m" else 40)
            jobs += [(f"{kind}{i}.jpg", scene(seed, 400, 600, t, f"{g.upper()} · {y}")), (f"{kind}b{i}.jpg", scene(seed, 1280, 720))]
    jobs += [("land.png", scene(9, 1280, 720, wide=1.5)), ("dusk.png", scene(3, 1280, 720, wide=1.5)), ("pitch.png", pitch(1280, 720))]
    with ThreadPoolExecutor(8) as ex: list(ex.map(lambda j: png(*j), jobs))
    with ThreadPoolExecutor(3) as ex: list(ex.map(lambda a: video(*a), [("land.ts", f"{WORK}/land.png", 1280, True), ("dusk.ts", f"{WORK}/dusk.png", 1280, True), ("pitch.ts", f"{WORK}/pitch.png", 1280, False)]))


# ---- the account

def guide():
    """programmes from yesterday to tomorrow; at any time the sport channels show a game"""
    now = int(time.time()); start = (now // 86400 - 1) * 86400
    for i, (name, grp, *_) in enumerate(CHANNELS):
        r = random.Random(i * 7 + start); t = start; n = r.randrange(9); l = SHOWS[grp]
        while t < start + 3 * 86400:
            d = r.choice([90, 105, 120] if grp in ("Sport", "Films") else [30, 45, 60, 60, 90]) * 60
            yield i, t, t + d, l[n % len(l)], grp; t += d; n += 1


def xmltv():
    f = lambda t: time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(t))
    o = ['<?xml version="1.0" encoding="UTF-8"?><tv>'] + [f'<channel id="demo{i}"><display-name>{c[0]}</display-name></channel>' for i, c in enumerate(CHANNELS)]
    for i, a, b, t, g in guide():
        d = "All the action live, with analysis from the touchline." if g == "Sport" else "Stories, people and places, with a new guest every day."
        o.append(f'<programme channel="demo{i}" start="{f(a)}" stop="{f(b)}"><title>{t.replace("&", "&amp;")}</title><desc>{d}</desc><category>{g}</category></programme>')
    return "".join(o) + "</tv>"


def cats(names): return [{"category_id": str(i + 1), "category_name": n, "parent_id": 0} for i, n in enumerate(names)]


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
                 "container_extension": "ts"} for i, (t, y, g, r) in enumerate(FILMS)]
    if a == "get_vod_info":
        i = int(q.get("vod_id", 500)) - 500; t, y, g, r = FILMS[i]
        return {"info": {"name": t, "plot": PLOT, "genre": g, "cast": CAST, "director": "Lena Moreau", "releasedate": f"{y}-03-12", "rating": r, "duration_secs": 6720, "duration": "01:52:00", "movie_image": f"{BASE}/m{i}.jpg",
                         "backdrop_path": [f"{BASE}/mb{i}.jpg"]}, "movie_data": {"stream_id": 500 + i, "name": t, "container_extension": "ts"}}
    if a == "get_series_categories": return cats(SGENRES)
    if a == "get_series":
        return [{"num": i + 1, "name": t, "series_id": 700 + i, "cover": f"{BASE}/s{i}.jpg", "plot": PLOT, "genre": g, "cast": CAST, "rating": str(r), "releaseDate": f"{y}-01-10", "backdrop_path": [f"{BASE}/sb{i}.jpg"],
                 "category_id": str(SGENRES.index(g) + 1), "last_modified": str(n)} for i, (t, y, g, r) in enumerate(SERIES)]
    if a == "get_series_info":
        i = int(q.get("series_id", 700)) - 700; t, y, g, r = SERIES[i]
        names = ["The Observatory", "Two Strangers", "Below the Ridge", "First Snow", "The Second Signal", "What the Sea Kept"]
        return {"seasons": [{"season_number": s, "name": f"Season {s}"} for s in (1, 2)], "info": {"name": t, "cover": f"{BASE}/s{i}.jpg", "plot": PLOT, "cast": CAST, "genre": g, "rating": r, "releaseDate": f"{y}-01-10",
                "backdrop_path": [f"{BASE}/sb{i}.jpg"]},
                "episodes": {str(s): [{"id": str(9000 + i * 100 + s * 10 + e), "episode_num": e + 1, "title": nm, "container_extension": "ts", "season": s,
                                       "info": {"plot": PLOT, "duration_secs": 2940, "movie_image": f"{BASE}/{'ms'[(e + s) % 2]}b{(e + s * 2 + i) % 7}.jpg"}} for e, nm in enumerate(names)] for s in (1, 2)}}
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
            src = {"Sport": "pitch.ts", "Films": "dusk.ts"}.get(g, "land.ts")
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
