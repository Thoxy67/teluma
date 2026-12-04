#!/usr/bin/env python3
"""Fake IPTV provider for Teluma tests: Xtream Codes API + M3U + XMLTV.

Usage: python3 -I mock_iptv.py MEDIA_DIR PUBLIC_HOST PORT

Accounts (username / password):
  user / pass      active account, everything below
  expired / pass   account with status Expired
  any / wrong      auth=0 (login error)

Covers: live categories, 300 channels (HLS + endless real-time MPEG-TS), channels without
epg id (name matching), without logo, with a broken logo, a dead stream (404), catch-up
(tv_archive + /timeshift/), VOD with mp4/mkv, Range requests (seeking), get_vod_info
(backdrop as list and as string), series with episodes as dict AND as list,
xmltv.php gzipped, plain /epg.xml, an M3U with url-tvg, catchup, #EXTGRP, VLC options, series.

M3U variants (parser cases, see M3uTest):
  /m3u/plus       M3U Plus as Xtream panels make it: live + /movie/ + /series/ (S01 E02 names), header defaults
  /m3u/headers    channels refused (403) without their header: user agent, Referer, Cookie, Origin, given by
                  #EXTVLCOPT, #EXTHTTP, url|Header=value, attributes, #KODIPROP stream_headers; a film too
  /m3u/latin1     Windows-1252 text with CRLF line ends; /m3u/bom: UTF-8 with BOM and CR line ends
  /m3u/drm        #KODIPROP ClearKey / Widevine entries (license server answers 403: they must fail cleanly)
  /m3u/relative   relative addresses (file, ../, /root) resolved against the playlist address
  /m3u/bare       bare address list, no #EXTINF
  /m3u/hls        an HLS media playlist given as a playlist: one channel
  /m3u/catchup    default / append / shift / flussonic / xc / vod catch-up types
  /m3u/big?n=N    N generated entries (default 100000)
/tracks.m3u: channels and movies with several audio / subtitle tracks (media from tools/make_track_media.sh).
/slow.m3u: a channel streamed at half real time and one that stalls for 6 s every 10 s (buffering).
/sport.m3u + /sport.xml: sports channels (French, UK, US groups), general channels and providers' event channels,
  with a guide of football, rugby, tennis, F1, NBA, NHL... in French and English, with and without XMLTV
  categories, and look-alikes that are not sport (films "A v B", "Paris - Brest" on a cooking channel). Set
  MOCK_SPORT_EXTRA to a JSON file of [{"ch": "s14.sport", "start": epoch, "stop": epoch, "title": "...", "cat": "..."}]
  to add programmes at real games' times (to check the ESPN scores against the guide).
"""
import gzip, http.server, json, os, sys, time, urllib.parse, random

MEDIA, HOST, PORT = sys.argv[1], sys.argv[2], int(sys.argv[3])
BASE = f"http://{HOST}:{PORT}"
LIVE_TS = os.path.join(MEDIA, "live.ts")
random.seed(7)

CATS = ["France | Généralistes", "Sports", "Documentaires", "Enfants", "Info", "Musique", "UK", "Adultes 18+"]
CHANNELS = []
names = ["TF1", "France 2", "France 3", "Canal+", "France 5", "M6", "Arte", "C8", "W9", "TMC", "TFX", "NRJ 12", "LCP", "France 4",
         "BFM TV", "CNews", "LCI", "Franceinfo", "Eurosport 1", "Eurosport 2", "beIN Sports 1", "RMC Sport 1", "L'Équipe",
         "Discovery", "National Geographic", "Planète+", "Ushuaïa TV", "Histoire TV", "Gulli", "Canal J", "Tiji", "Disney Channel",
         "MTV", "Mezzo", "Trace Urban", "BBC One", "BBC Two", "ITV1", "Channel 4", "Sky News"]
for i in range(1, 301):
    base = names[(i - 1) % len(names)]
    name = base if i <= len(names) else f"{base} {['HD', 'FHD', '4K', 'Backup', 'SD'][i % 5]} {i}"
    cat = (i - 1) % len(CATS) + 1
    CHANNELS.append({
        "num": ((i - 1) % len(CATS) + 1) * 100 + (i - 1) // len(CATS) + 1,  # 101, 102... 201...
        "name": name, "stream_id": i, "category_id": str(cat),
        "stream_icon": "" if i % 17 == 0 else (f"{BASE}/nope/broken{i}.png" if i % 23 == 0 else f"{BASE}/logo{(i - 1) % 3 + 1}.png"),
        "epg_channel_id": None if i % 11 == 0 else f"ch{i}.mock",   # every 11th: no id -> matched by display name
        "tv_archive": 1 if i % 4 == 1 else 0, "tv_archive_duration": 3 if i % 4 == 1 else 0,
        "dead": i % 50 == 0,                                          # every 50th: 404
        "hls": i % 3 == 0,                                            # 1/3 HLS, the rest endless TS
    })

MOVIE_CATS = ["Action", "Comédie", "Science-fiction", "Animation", "Nouveautés 4K"]
MOVIES = [{"num": i, "name": f"{['Le', 'La', 'Les', 'Un'][i % 4]} Film de test {i}", "stream_id": 1000 + i,
           "stream_icon": f"{BASE}/poster.png" if i % 9 else "", "rating": f"{(i % 50) / 5:.1f}",
           "category_id": str(10 + i % len(MOVIE_CATS)), "container_extension": "mkv" if i % 5 == 0 else "mp4",
           "added": str(int(time.time()) - i * 3600), "year": str(2000 + i % 27)} for i in range(1, 201)]
SERIES = [{"num": i, "name": f"Série de test {i}", "series_id": 500 + i, "cover": f"{BASE}/poster.png",
           "category_id": str(20 + i % 3), "rating": "8.1", "releaseDate": f"{2010 + i}-05-01", "plot": f"Plot {i}"} for i in range(1, 16)]


def xmltv(channels_with_ids=True):
    now = int(time.time()) // 1800 * 1800
    out = ['<?xml version="1.0" encoding="UTF-8"?>', '<!DOCTYPE tv SYSTEM "xmltv.dtd">', '<tv generator-info-name="mock">']
    for c in CHANNELS:
        cid = c["epg_channel_id"] or f"named{c['num']}.mock"
        out.append(f'<channel id="{cid}"><display-name lang="fr">{c["name"]}</display-name><icon src="{BASE}/logo1.png"/></channel>')
    for c in CHANNELS:
        if c["num"] % 37 == 0:
            continue  # a few channels without any programme
        cid = c["epg_channel_id"] or f"named{c['num']}.mock"
        t = now - 3 * 86400
        n = 0
        while t < now + 3 * 86400:
            d = [1800, 3600, 5400, 900][(n + c["num"]) % 4]
            st = time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(t))
            en = time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(t + d))
            title = f"{c['name']} — émission n°{n} &amp; co"
            out.append(f'<programme start="{st}" stop="{en}" channel="{cid}"><title lang="fr">{title}</title>'
                       f'<sub-title>Épisode {n}</sub-title><desc lang="fr">Description du programme {n} sur {c["name"]}. '
                       f'Un texte un peu long pour vérifier que le guide affiche plusieurs lignes et coupe proprement.</desc>'
                       f'<category>Test</category></programme>')
            t += d; n += 1
    out.append('</tv>')
    return "\n".join(out).encode()


# Sport section: (id, name, group, stream id of an existing channel)
SPORT_CHANNELS = [
    ("s1.sport", "beIN SPORTS 1", "Sport FR", 21), ("s2.sport", "beIN SPORTS 2", "Sport FR", 61), ("s3.sport", "Canal+ Sport", "Sport FR", 4),
    ("s4.sport", "Canal+ Foot", "Sport FR", 44), ("s5.sport", "RMC Sport 1", "Sport FR", 22), ("s6.sport", "Eurosport 1", "Sport FR", 19),
    ("s7.sport", "Eurosport 2", "Sport FR", 20), ("s8.sport", "L'Équipe", "Sport FR", 23),
    ("s9.sport", "Sky Sports Main Event", "UK", 36), ("s10.sport", "Sky Sports F1", "UK", 37), ("s11.sport", "TNT Sports 1", "UK", 38),
    ("s12.sport", "NBA TV", "US Sports", 39), ("s13.sport", "ESPN", "US Sports", 41),
    ("s14.sport", "TF1", "Généralistes", 1), ("s15.sport", "France 2", "Généralistes", 2), ("s16.sport", "Canal+", "Généralistes", 64),
    ("s17.sport", "W9", "Généralistes", 9), ("s18.sport", "Cuisine+", "Loisirs", 25), ("s19.sport", "Ciné+ Frisson", "Cinéma", 26),
    ("s20.sport", "Gulli", "Jeunesse", 29),
    # left free for MOCK_SPORT_EXTRA
    ("s21.sport", "beIN SPORTS 3", "Sport FR", 62), ("s22.sport", "ESPN 2", "US Sports", 42), ("s23.sport", "Sky Sports Premier League", "UK", 76),
    # providers' event channels: no guide, the game is in their name
    (None, "Ligue 1 01: PSG vs OM", "Événements", 81), (None, "US| NBA 03: Cavaliers @ Bulls", "Événements", 82),
]


def sport_m3u():
    l = [f'#EXTM3U url-tvg="{BASE}/sport.xml"']
    for cid, name, grp, sid in SPORT_CHANNELS:
        tid = f' tvg-id="{cid}"' if cid else ""
        l.append(f'#EXTINF:-1{tid} tvg-logo="{BASE}/logo{sid % 3 + 1}.png" group-title="{grp}",{name}')
        l.append(f"{BASE}/live/m3u/m3u/{sid}.ts")
    return "\n".join(l).encode()


def sport_xmltv():
    """Programmes around now (minutes from the last half hour): sport and look-alikes, the rest filled with night programmes."""
    now = int(time.time()) // 1800 * 1800
    P = {  # channel -> [(start min, length min, title, [categories])]
        "s1.sport": [(-60, 105, "Ligue 1 : Lyon - Monaco", ["Football"]),
                     (60, 120, "Ligue 1 McDonald's : Paris Saint-Germain / Olympique de Marseille", ["Sport", "Football"])],
        "s2.sport": [(-30, 120, "Basket - Betclic Élite : Monaco / ASVEL", ["Basket-ball"])],
        "s3.sport": [(30, 120, "Rugby - Top 14 : Stade Toulousain / Racing 92", ["Rugby"])],
        "s4.sport": [(-30, 105, "Premier League : Arsenal v Chelsea", ["Football"]),
                     (120, 120, "Liga : Real Madrid - FC Barcelone", ["Football"])],
        "s5.sport": [(-120, 150, "Ligue des champions : Real Madrid - PSG (rediffusion)", ["Football"]),
                     (30, 180, "Boxe : Ngannou vs Fury", ["Boxe"])],
        "s6.sport": [(-90, 150, "Tennis : ATP Finals - demi-finale", ["Tennis"]),
                     (60, 120, "Cyclisme : Paris-Roubaix", ["Cyclisme"])],
        "s7.sport": [(0, 90, "Ski alpin : Coupe du monde - Slalom de Val d'Isère", ["Ski"])],
        "s8.sport": [(30, 90, "Handball - Starligue : PSG Handball / Montpellier", ["Handball"]),
                     (120, 90, "L'Équipe du soir", ["Magazine sportif"])],
        "s9.sport": [(0, 120, "Manchester United v Liverpool", []), (120, 180, "Live Premier League Darts", ["Darts"])],
        "s10.sport": [(-30, 120, "F1: Abu Dhabi Grand Prix - Qualifying", [])],
        "s11.sport": [(60, 120, "Live: Ospreys v Leinster", ["Rugby Union"])],
        "s12.sport": [(180, 150, "NBA: Los Angeles Lakers @ Boston Celtics", [])],
        "s13.sport": [(-60, 180, "NHL Hockey: Lightning at Canadiens", [])],
        "s14.sport": [(0, 60, "Journal de 20h", ["Information"]), (60, 150, "Batman v Superman : L'Aube de la justice", ["Film", "Action"])],
        "s15.sport": [(90, 120, "Rugby : Tournoi des Six Nations - France / Angleterre", ["Rugby"])],
        "s16.sport": [(150, 120, "Formule 1 : Grand Prix d'Abu Dhabi - Course", ["Sport"]), (-60, 60, "Ligue 1, le mag", [])],
        "s17.sport": [(240, 150, "NBA : Lakers - Celtics", ["Basket-ball"])],
        "s18.sport": [(0, 60, "Paris - Brest, la recette", ["Cuisine"])],
        "s19.sport": [(0, 120, "Mr. & Mrs. Smith", ["Film"]), (120, 110, "Kramer contre Kramer", ["Film", "Drame"])],
        "s20.sport": [(0, 30, "Tom vs Jerry", ["Dessin animé"])],
    }
    extra = os.environ.get("MOCK_SPORT_EXTRA")
    extras = json.load(open(extra)) if extra and os.path.isfile(extra) else []
    esc = lambda t: t.replace("&", "&amp;").replace("<", "&lt;")
    out = ['<?xml version="1.0" encoding="UTF-8"?>', '<tv generator-info-name="mock-sport">']
    for cid, name, _, sid in SPORT_CHANNELS:
        if cid: out.append(f'<channel id="{cid}"><display-name lang="fr">{esc(name)}</display-name><icon src="{BASE}/logo{sid % 3 + 1}.png"/></channel>')
    def prog(cid, a, b, title, cats):
        st = time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(a)); en = time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(b))
        c = "".join(f'<category lang="fr">{esc(x)}</category>' for x in cats)
        out.append(f'<programme start="{st}" stop="{en}" channel="{cid}"><title lang="fr">{esc(title)}</title>'
                   f'<desc lang="fr">{esc(title)} : présentation, avant-match et rencontre en direct.</desc>{c}</programme>')
    for cid, _, _, _ in SPORT_CHANNELS:
        if not cid: continue
        items = sorted([(now + a * 60, now + (a + d) * 60, t, c) for a, d, t, c in P.get(cid, [])] +
                       [(e["start"], e["stop"], e["title"], [e["cat"]] if e.get("cat") else []) for e in extras if e["ch"] == cid])
        t = now - 6 * 3600
        for a, b, title, cats in items:
            while t + 1800 <= a: prog(cid, t, t + 1800, "Programme de nuit", ["Divertissement"]); t += 1800
            if a > t: prog(cid, t, a, "Programme de nuit", ["Divertissement"])
            prog(cid, a, b, title, cats); t = max(t, b)
        while t < now + 30 * 3600: prog(cid, t, t + 1800, "Programme de nuit", ["Divertissement"]); t += 1800
    out.append('</tv>')
    return "\n".join(out).encode()


def m3u():
    l = [f'#EXTM3U url-tvg="{BASE}/epg.xml.gz" x-tvg-url="{BASE}/epg.xml.gz"']
    for c in CHANNELS[:60]:
        cu = f' catchup="shift" catchup-days="{c["tv_archive_duration"]}"' if c["tv_archive"] else ""
        tid = f' tvg-id="{c["epg_channel_id"]}"' if c["epg_channel_id"] else ""
        logo = f' tvg-logo="{c["stream_icon"]}"' if c["stream_icon"] else ""
        if c["num"] % 7 == 0:   # group given with #EXTGRP instead of group-title
            l.append(f'#EXTINF:-1{tid}{logo}{cu},{c["name"]}'); l.append(f'#EXTGRP:{CATS[int(c["category_id"]) - 1]}')
        else:
            l.append(f'#EXTINF:-1{tid}{logo} group-title="{CATS[int(c["category_id"]) - 1]}"{cu},{c["name"]}')
        if c["num"] % 13 == 0: l.append("#EXTVLCOPT:http-user-agent=MockUA/1.0")
        l.append(f"{BASE}/live/m3u/m3u/{c['stream_id']}.{'m3u8' if c['hls'] else 'ts'}")
    for m in MOVIES[:20]:
        l.append(f'#EXTINF:-1 tvg-logo="{m["stream_icon"]}" group-title="VOD {MOVIE_CATS[int(m["category_id"]) - 10]}",{m["name"]}')
        l.append(f"{BASE}/movie/m3u/m3u/{m['stream_id']}.{m['container_extension']}")
    for s in (1, 2):
        for e in range(1, 5):
            l.append(f'#EXTINF:-1 tvg-logo="{BASE}/poster.png" group-title="Séries M3U",Show M3U S0{s}E0{e}')
            l.append(f"{BASE}/series/m3u/m3u/{9000 + s * 10 + e}.mp4")
    return "\n".join(l).encode()


def m3u_variant(name, q):
    """Bodies of /m3u/<name> (bytes), None for an unknown name."""
    ts = lambda i: f"{BASE}/live/m3u/m3u/{i}.ts"
    hls = lambda i: f"{BASE}/live/m3u/m3u/{i * 3}.m3u8"
    if name == "plus":
        l = [f'#EXTM3U url-tvg="{BASE}/epg.xml.gz" tvg-shift="0" catchup="shift" catchup-days="2"']
        for c in CHANNELS[:20]:
            l.append(f'#EXTINF:-1 tvg-id="{c["epg_channel_id"] or ""}" tvg-name="{c["name"]}" tvg-logo="{c["stream_icon"]}" group-title="{CATS[int(c["category_id"]) - 1]}",{c["name"]}')
            l.append(f"{BASE}/live/user/pass/{c['stream_id']}.ts")
        for m in MOVIES[:15]:
            l.append(f'#EXTINF:-1 tvg-name="{m["name"]} ({m["year"]})" tvg-logo="{m["stream_icon"]}" group-title="VOD | {MOVIE_CATS[int(m["category_id"]) - 10]}",{m["name"]} ({m["year"]})')
            l.append(f"{BASE}/movie/user/pass/{m['stream_id']}.{m['container_extension']}")
        for s in SERIES[:4]:
            for se in (1, 2):
                for e in range(1, 4):
                    l.append(f'#EXTINF:-1 tvg-name="{s["name"]} S{se:02d} E{e:02d}" tvg-logo="{s["cover"]}" group-title="Séries | Drames",{s["name"]} S{se:02d} E{e:02d}')
                    l.append(f"{BASE}/series/user/pass/{s['series_id'] * 100 + se * 10 + e}.mp4")
        return "\n".join(l).encode()
    if name == "headers":
        return "\n".join([
            "#EXTM3U",
            "#EXTINF:-1 group-title=\"Headers\",UA by EXTVLCOPT", "#EXTVLCOPT:http-user-agent=TelumaTest/1", f"{BASE}/hdr/ua/1.ts",
            "#EXTINF:-1 group-title=\"Headers\",UA by pipe", f"{BASE}/hdr/ua/2.ts|User-Agent=TelumaTest%2F1",
            "#EXTINF:-1 group-title=\"Headers\" user-agent=\"TelumaTest/1\",UA by attribute", f"{BASE}/hdr/ua/3.ts",
            "#EXTINF:-1 group-title=\"Headers\",Referer by EXTVLCOPT", f"#EXTVLCOPT:http-referrer={BASE}/ref/", f"{BASE}/hdr/referer/4.ts",
            "#EXTINF:-1 group-title=\"Headers\",Referer by pipe", f"{BASE}/hdr/referer/5.ts|Referer={urllib.parse.quote(BASE + '/ref/', safe='')}",
            "#EXTINF:-1 group-title=\"Headers\",Cookie by EXTHTTP", '#EXTHTTP:{"cookie":"teluma=1; other=2"}', f"{BASE}/hdr/cookie/6.ts",
            "#EXTINF:-1 group-title=\"Headers\",Origin by pipe", f"{BASE}/hdr/origin/7.ts|Origin={BASE}",
            "#EXTINF:-1 group-title=\"Headers\",All by KODIPROP",
            f"#KODIPROP:inputstream.adaptive.stream_headers=User-Agent=TelumaTest%2F1&Referer={urllib.parse.quote(BASE + '/ref/', safe='')}",
            f"{BASE}/hdr/all/8.ts",
            "#EXTINF:-1 group-title=\"Headers\",HLS with UA (playlist and segments)", "#EXTVLCOPT:http-user-agent=TelumaTest/1", f"{BASE}/hdr/ua/9.m3u8",
            "#EXTINF:-1 group-title=\"Headers\",No header (refused)", f"{BASE}/hdr/ua/10.ts",
            "#EXTINF:-1 group-title=\"Films with headers\",Film with a user agent", "#EXTVLCOPT:http-user-agent=TelumaTest/1", f"{BASE}/hdr/ua/movie/11.mp4",
        ]).encode()
    if name == "latin1":
        body = "#EXTM3U\r\n" + "".join(f'#EXTINF:-1 group-title="Chaînes françaises",{n}\r\n{ts(i)}\r\n' for i, n in
                                         enumerate(["Télé Été", "Ça c'est Paris", "Fête à Noël €", "Œuvres d'art – 1"], 1))
        return body.encode("cp1252")
    if name == "bom":
        return ("\ufeff#EXTM3U\r" + "".join(f"#EXTINF:-1,Chaîne {i}\r{ts(i)}\r" for i in range(1, 6))).encode("utf-8")
    if name == "drm":
        return "\n".join([
            "#EXTM3U",
            "#EXTINF:-1 group-title=\"DRM\",ClearKey keys (HLS, clear stream)",
            "#KODIPROP:inputstream.adaptive.license_type=clearkey",
            "#KODIPROP:inputstream.adaptive.license_key=0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210",
            hls(1),
            "#EXTINF:-1 group-title=\"DRM\",ClearKey license server (HLS)",
            "#KODIPROP:inputstream.adaptive.license_type=org.w3.clearkey",
            f"#KODIPROP:inputstream.adaptive.license_key={BASE}/drm/license",
            hls(2),
            "#EXTINF:-1 group-title=\"DRM\",Widevine HLS (license refused)",
            "#KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha",
            f"#KODIPROP:inputstream.adaptive.license_key={BASE}/drm/license|User-Agent=TelumaTest%2F1",
            hls(3),
            "#EXTINF:-1 group-title=\"DRM\",Widevine DASH (cannot play)",
            "#KODIPROP:inputstream=inputstream.adaptive", "#KODIPROP:inputstream.adaptive.manifest_type=mpd",
            "#KODIPROP:inputstream.adaptive.license_type=com.widevine.alpha",
            f"#KODIPROP:inputstream.adaptive.license_key={BASE}/drm/license",
            f"{BASE}/drm/manifest.mpd",
            "#EXTINF:-1 group-title=\"DRM\",ClearKey legacy",
            "#KODIPROP:inputstream.adaptive.drm_legacy=org.w3.clearkey|0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210",
            hls(4),
        ]).encode()
    if name == "relative":
        return "\n".join(["#EXTM3U",
                          "#EXTINF:-1 tvg-logo=\"../logo1.png\",Relative file", "rel/1.ts",
                          "#EXTINF:-1,Parent directory", "../live/m3u/m3u/3.m3u8",
                          "#EXTINF:-1,Root relative", "/live/m3u/m3u/4.ts"]).encode()
    if name == "bare":
        return "\n".join([ts(1), hls(2), f"{BASE}/live/m3u/m3u/5.ts?token=abc"]).encode()
    if name == "hls":
        body = open(os.path.join(MEDIA, "ch1", "index.m3u8")).read()
        return "\n".join(l if l.startswith("#") or not l else f"{BASE}/ch1/{l}" for l in body.splitlines()).encode()
    if name == "catchup":
        return "\n".join([
            "#EXTM3U",
            f'#EXTINF:-1 catchup="default" catchup-days="3" catchup-source="{BASE}/timeshift/m3u/m3u/60/{{Y}}-{{m}}-{{d}}:{{H}}-{{M}}/1.ts",Default', ts(1),
            '#EXTINF:-1 catchup="append" catchup-days="3" catchup-source="?utc={utc}&lutc={lutc}",Append', ts(5),
            '#EXTINF:-1 catchup="shift" catchup-days="3",Shift', ts(9),
            '#EXTINF:-1 catchup="flussonic" catchup-days="3",Flussonic', f"{BASE}/fs/ch1/index.m3u8",
            '#EXTINF:-1 catchup="xc" catchup-days="3",Xtream Codes', f"{BASE}/live/m3u/m3u/13.ts",
            f'#EXTINF:-1 catchup="vod" catchup-days="3" catchup-source="{BASE}/movie/m3u/m3u/1001.mp4?start={{utc}}",Vod', ts(17),
        ]).encode()
    if name == "big":
        n = int(q.get("n", ["100000"])[0])
        l = [f'#EXTM3U url-tvg="{BASE}/epg.xml.gz"']
        for i in range(n):
            c = CHANNELS[i % len(CHANNELS)]
            l.append(f'#EXTINF:-1 tvg-id="{c["epg_channel_id"] or ""}" tvg-logo="{c["stream_icon"]}" group-title="Group {i % 500}",{c["name"]} #{i}')
            l.append(f"{BASE}/live/m3u/m3u/{c['stream_id']}.ts")
        return "\n".join(l).encode()
    return None


HEADER_CHECKS = {"ua": lambda h: h.get("User-Agent") == "TelumaTest/1",
                 "referer": lambda h: h.get("Referer") == f"{BASE}/ref/",
                 "cookie": lambda h: "teluma=1" in (h.get("Cookie") or ""),
                 "origin": lambda h: h.get("Origin") == BASE,
                 "all": lambda h: h.get("User-Agent") == "TelumaTest/1" and h.get("Referer") == f"{BASE}/ref/"}
def tracks_m3u():
    """Several audio and subtitle tracks: MEDIA/tracks/ (tools/make_track_media.sh)."""
    l = ["#EXTM3U"]
    for name, url in (("Multi TS (3 audio, DVB, CC)", "tracks/live/multi.ts"), ("Sans langue TS", "tracks/live/notag.ts"),
                      ("HLS audio + WebVTT", "tracks/hls/master.m3u8")):
        l += [f'#EXTINF:-1 tvg-logo="{BASE}/logo1.png" group-title="Pistes",{name}', f"{BASE}/{url}"]
    for name, url in (("Film pistes MKV", "tracks/movie.mkv"), ("Film pistes MP4", "tracks/movie.mp4")):
        l += [f'#EXTINF:-1 tvg-logo="{BASE}/poster.png" group-title="VOD Pistes",{name}', f"{BASE}/{url}"]
    return "\n".join(l).encode()


def xt(user, action, q):
    if action is None or action == "":
        status = "Expired" if user == "expired" else "Active"
        return {"user_info": {"username": user, "auth": 1, "status": status, "exp_date": str(int(time.time()) + (-86400 if user == "expired" else 86400 * 90)),
                              "is_trial": "0", "active_cons": "0", "max_connections": "2", "allowed_output_formats": ["m3u8", "ts"]},
                "server_info": {"url": HOST, "port": str(PORT), "server_protocol": "http", "timezone": "Europe/Paris", "timestamp_now": int(time.time())}}
    if action == "get_live_categories":
        return [{"category_id": str(i), "category_name": n, "parent_id": 0} for i, n in enumerate(CATS, 1)]
    if action == "get_live_streams":
        cat = q.get("category_id", [None])[0]
        return [{k: v for k, v in c.items() if k not in ("dead", "hls")} | {"stream_type": "live", "added": "1700000000", "custom_sid": None, "direct_source": ""}
                for c in CHANNELS if cat in (None, c["category_id"])]
    if action == "get_vod_categories":
        return [{"category_id": str(10 + i), "category_name": n, "parent_id": 0} for i, n in enumerate(MOVIE_CATS)]
    if action == "get_vod_streams":
        return [m | {"stream_type": "movie", "category_ids": [int(m["category_id"])]} for m in MOVIES]
    if action == "get_vod_info":
        vid = int(q.get("vod_id", ["0"])[0])
        bd = [f"{BASE}/poster.png"] if vid % 2 else f"{BASE}/poster.png"   # list on odd ids, string on even ids
        return {"info": {"plot": f"Résumé du film {vid}. Un film de test fait de mires et de bips.", "genre": "Test, Action",
                         "director": "FFmpeg", "cast": "lavfi, testsrc, sine", "duration": "00:01:30", "duration_secs": 90,
                         "backdrop_path": bd, "releasedate": "2026-01-01", "rating": "7.4", "movie_image": f"{BASE}/poster.png"},
                "movie_data": {"stream_id": vid, "container_extension": "mp4"}}
    if action == "get_series_categories":
        return [{"category_id": "20", "category_name": "Drames"}, {"category_id": "21", "category_name": "Comédies"}, {"category_id": "22", "category_name": "Animés"}]
    if action == "get_series":
        return SERIES
    if action == "get_series_info":
        sid = int(q.get("series_id", ["0"])[0])
        seasons = {str(s): [{"id": str(sid * 100 + s * 10 + e), "episode_num": e, "title": f"S{s:02d}E{e:02d} - Épisode {e}",
                             "container_extension": "mp4", "season": s,
                             "info": {"plot": f"Résumé de l'épisode {e} de la saison {s}.", "duration_secs": 90, "movie_image": f"{BASE}/poster.png"}}
                            for e in range(1, 7)] for s in range(1, 4)}
        eps = list(seasons.values()) if sid % 2 == 0 else seasons   # list form on even series ids
        return {"seasons": [{"season_number": s} for s in range(1, 4)], "info": {"name": f"Série {sid}", "plot": f"Synopsis de la série {sid}.",
                "cover": f"{BASE}/poster.png", "backdrop_path": [f"{BASE}/poster.png"], "genre": "Drame", "rating": "8.1"}, "episodes": eps}
    if action in ("get_short_epg", "get_simple_data_table"):
        return {"epg_listings": []}
    return []


class H(http.server.SimpleHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def __init__(self, *a, **k): super().__init__(*a, directory=MEDIA, **k)
    def log_message(self, f, *a): pass
    def log(self, code): sys.stderr.write(f"{time.strftime('%H:%M:%S')} {code} {self.path[:140]} UA={self.headers.get('User-Agent', '')[:30]} R={self.headers.get('Range', '')}\n")

    def send(self, body, ctype, code=200):
        self.log(code)
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(body))); self.end_headers()
        self.wfile.write(body)

    def file(self, path, ctype):
        size = os.path.getsize(path)
        rng = self.headers.get("Range")
        start, end = 0, size - 1
        if rng and rng.startswith("bytes="):
            a, _, b = rng[6:].partition("-")
            start = int(a) if a else size - int(b)
            end = int(b) if a and b else size - 1
            self.send_response(206); self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        else:
            self.send_response(200)
        self.log(206 if rng else 200)
        self.send_header("Content-Type", ctype); self.send_header("Accept-Ranges", "bytes"); self.send_header("Content-Length", str(end - start + 1)); self.end_headers()
        with open(path, "rb") as f:
            f.seek(start); left = end - start + 1
            try:
                while left > 0:
                    chunk = f.read(min(65536, left))
                    if not chunk: break
                    self.wfile.write(chunk); left -= len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def endless_ts(self, path=LIVE_TS, speed=1.0, stall=0):
        """A live channel: the TS file (60 s long) looped forever at about real time ([speed] x real time; [stall] s
        without any data every 10 s of stream: a slow or choking provider)."""
        self.log(200)
        self.send_response(200); self.send_header("Content-Type", "video/mp2t"); self.send_header("Connection", "close"); self.end_headers()
        rate = os.path.getsize(path) / 60.0 * speed
        t0 = time.time(); sent = 0
        try:
            while True:
                with open(path, "rb") as f:
                    while chunk := f.read(188 * 348):
                        self.wfile.write(chunk); sent += len(chunk)
                        if stall and sent // int(rate * 10) != (sent - len(chunk)) // int(rate * 10): time.sleep(stall); t0 += stall
                        ahead = sent / rate - (time.time() - t0)
                        if ahead > 3: time.sleep(ahead - 3)  # keep ~3 s of burst, like a real headend
        except (BrokenPipeError, ConnectionResetError):
            pass
        self.close_connection = True

    def do_GET(self):
        u = urllib.parse.urlparse(self.path); q = urllib.parse.parse_qs(u.query); p = u.path
        user = q.get("username", [""])[0]; pw = q.get("password", [""])[0]
        if p in ("/playlist.m3u", "/get.php"): return self.send(m3u(), "audio/x-mpegurl")
        if p == "/tracks.m3u": return self.send(tracks_m3u(), "audio/x-mpegurl")
        if p == "/sport.m3u": return self.send(sport_m3u(), "audio/x-mpegurl")
        if p == "/sport.xml": return self.send(sport_xmltv(), "application/xml")
        if p == "/slow.m3u":   # buffering tests: a stream slower than real time, and one that stops for 6 s every 10 s
            return self.send(f'#EXTM3U\n#EXTINF:-1 tvg-logo="{BASE}/logo1.png" group-title="Lent",Flux lent (0,5x)\n{BASE}/slow/half.ts\n'
                             f'#EXTINF:-1 tvg-logo="{BASE}/logo2.png" group-title="Lent",Flux saccadé (6 s)\n{BASE}/slow/stall.ts\n'.encode(), "audio/x-mpegurl")
        if p == "/slow/half.ts": return self.endless_ts(speed=0.5)
        if p == "/slow/stall.ts": return self.endless_ts(stall=6)
        if p.startswith("/tracks/live/") and p.endswith(".ts"):
            f = os.path.join(MEDIA, "tracks", os.path.basename(p))
            return self.endless_ts(f) if os.path.isfile(f) else self.send(b"not found", "text/plain", 404)
        if p.startswith("/tracks/"):  # with Range support (seeking in the movies)
            f = os.path.normpath(os.path.join(MEDIA, p.lstrip("/")))
            if not f.startswith(os.path.join(MEDIA, "tracks")) or not os.path.isfile(f): return self.send(b"not found", "text/plain", 404)
            types = {".ts": "video/mp2t", ".m3u8": "application/vnd.apple.mpegurl", ".vtt": "text/vtt", ".mkv": "video/x-matroska", ".mp4": "video/mp4"}
            return self.file(f, types.get(os.path.splitext(f)[1], "application/octet-stream"))
        if p == "/epg.xml.gz": return self.send(gzip.compress(xmltv()), "application/octet-stream")
        if p in ("/epg.xml", "/xmltv.php"): return self.send(xmltv(), "application/xml")  # real panels serve plain XML here
        if p == "/player_api.php":
            if pw != "pass": return self.send(json.dumps({"user_info": {"auth": 0}}).encode(), "application/json")
            return self.send(json.dumps(xt(user, q.get("action", [None])[0], q)).encode(), "application/json")
        parts = p.strip("/").split("/")
        if parts[0] == "m3u" and len(parts) == 2:
            body = m3u_variant(parts[1], q)
            if body is not None: return self.send(body, "audio/x-mpegurl")
        if p.startswith("/m3u/rel/"): return self.endless_ts()   # /m3u/relative: "rel/1.ts"
        if parts[0] == "hdr" and len(parts) >= 3:   # /hdr/<check>/[movie/]<id>.<ext>: 403 without the header
            if not HEADER_CHECKS.get(parts[1], lambda h: False)(self.headers): return self.send(b"missing header", "text/plain", 403)
            if parts[2] == "movie": return self.file(os.path.join(MEDIA, "movie.mp4"), "video/mp4")
            if p.endswith(".m3u8"):
                body = open(os.path.join(MEDIA, "ch1", "index.m3u8")).read()
                return self.send("\n".join(l if l.startswith("#") or not l else f"{BASE}/hdr/{parts[1]}/seg/{l}" for l in body.splitlines()).encode(), "application/vnd.apple.mpegurl")
            if parts[2] == "seg": return self.file(os.path.join(MEDIA, "ch1", parts[-1]), "video/mp2t")
            return self.endless_ts()
        if parts[0] == "drm":
            if p.endswith("/license"): return self.send(b"license refused", "text/plain", 403)
            return self.send(b"not found", "text/plain", 404)
        if parts[0] == "fs" and len(parts) == 3 and parts[2].endswith(".m3u8"):   # Flussonic: /fs/ch1/index[-START-DUR].m3u8
            body = open(os.path.join(MEDIA, parts[1], "index.m3u8")).read()
            return self.send("\n".join(l if l.startswith("#") or not l else f"{BASE}/{parts[1]}/{l}" for l in body.splitlines()).encode(), "application/vnd.apple.mpegurl")
        if parts[0] in ("movie", "series"):
            return self.file(os.path.join(MEDIA, "movie.mkv" if p.endswith(".mkv") else "movie.mp4"), "video/x-matroska" if p.endswith(".mkv") else "video/mp4")
        if parts[0] == "timeshift":  # /timeshift/u/p/duration/yyyy-MM-dd:HH-mm/ID.ts
            return self.file(LIVE_TS, "video/mp2t")
        if parts[0] == "live" or (len(parts) == 3 and parts[2].split(".")[0].isdigit()):
            sid = int(parts[-1].split(".")[0])
            ch = CHANNELS[sid - 1] if 0 < sid <= len(CHANNELS) else None
            if ch is None or ch["dead"]: return self.send(b"not found", "text/plain", 404)
            if p.endswith(".m3u8"):
                body = open(os.path.join(MEDIA, f"ch{(sid - 1) % 3 + 1}", "index.m3u8")).read()
                body = "\n".join(l if l.startswith("#") or not l else f"{BASE}/ch{(sid - 1) % 3 + 1}/{l}" for l in body.splitlines())
                return self.send(body.encode(), "application/vnd.apple.mpegurl")
            if "utc=" in u.query: return self.file(LIVE_TS, "video/mp2t")   # M3U catchup="shift"
            return self.endless_ts()
        self.log("static")
        return super().do_GET()


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
