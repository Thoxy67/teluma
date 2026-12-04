#!/usr/bin/env python3
"""Fake Stalker / Ministra portal (MAG middleware) for Teluma tests, on top of mock_iptv's channels and media.

Usage: python3 -I mock_stalker.py MEDIA_DIR PUBLIC_HOST PORT

Portal page: http://HOST:PORT/stalker_portal/c/   API: /stalker_portal/server/load.php   (/portal.php is a 404 on purpose:
the app has to find the API). Requests need the mac cookie and, after the handshake, "Authorization: Bearer <token>".

Boxes (MAC address):
  00:1A:79:..:..:..   accepted (any address of the MAG range not listed below)
  00:1A:79:00:00:02   the portal also wants a login: user / pass
  00:1A:79:00:00:03   blocked, with a message
  00:1A:79:00:00:05   no get_all_channels (answers an empty list): channels come page by page
  anything else       unknown box: empty profile

Covers: tokens refused after TOKEN_CALLS requests ("Authorization failed.", the app must shake hands again),
genres, get_all_channels and paged get_ordered_list, channels with a direct "ffmpeg http://…" cmd and channels with a
"ffmpeg http://localhost/ch/N_" cmd that only play through create_link (play_token checked on the stream), relative and
absolute logos, get_epg_info, get_short_epg, get_simple_data_table (10 per page), tv_archive create_link by programme id,
/epg_half.xml (XMLTV for the first category only),
vod categories and pages (14 per page), films kept as series (series: [1, 2…]), the series section with seasons that
carry their episode numbers (even ids) or have their own episode list (odd ids), account_info.
"""
import json, os, sys, threading, time, urllib.parse, secrets, datetime, zoneinfo

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mock_iptv as M

BASE = M.BASE
TOKEN_CALLS = 40
TOKENS = {}      # token -> {"mac", "calls", "auth"}
PLAY = set()     # play tokens handed out by create_link
PAGE_VOD, PAGE_EPG, PAGE_ITV = 14, 10, 14
LOCK = threading.Lock()


def channel(c):
    i = c["stream_id"]
    ext = "m3u8" if c["hls"] else "ts"
    tmp = i % 2 == 0
    logo = c["stream_icon"]
    if logo.endswith(("logo1.png", "logo2.png")): logo = logo.rsplit("/", 1)[1]      # relative: file name in misc/logos/320
    return {"id": str(i), "name": c["name"], "number": str(c["num"]), "censored": 0,
            "cmd": f"ffmpeg http://localhost/ch/{i}_" if tmp else f"ffmpeg {BASE}/live/stk/stk/{i}.{ext}",
            "cmds": [{"id": str(i), "ch_id": str(i), "url": f"ffmpeg http://localhost/ch/{i}_"}],
            "use_http_tmp_link": "1" if tmp else "0", "use_load_balancing": "0",
            "tv_genre_id": c["category_id"], "logo": logo, "xmltv_id": c["epg_channel_id"] or "",
            "enable_tv_archive": c["tv_archive"], "tv_archive_duration": 72 if c["tv_archive"] else 0, "status": 1, "hd": "1"}


def programmes(ch, start, end):
    """Programmes of channel id [ch] overlapping [start, end): same grid as the XMLTV mock, other titles."""
    c = M.CHANNELS[ch - 1]
    if c["num"] % 37 == 0: return []
    now = int(time.time()) // 1800 * 1800
    t = now - 3 * 86400; n = 0; out = []
    while t < min(end, now + 3 * 86400):
        d = [1800, 3600, 5400, 900][(n + c["num"]) % 4]
        if t + d > start:
            out.append({"id": str(ch * 10 ** 10 + t), "ch_id": str(ch), "start_timestamp": t, "stop_timestamp": t + d,
                        "time": time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(t)), "time_to": time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(t + d)),
                        "name": f"{c['name']} · portail n°{n}", "descr": f"Programme {n} du guide du portail sur {c['name']}.",
                        "mark_archive": 1 if c["tv_archive"] and t + d < time.time() else 0})
        t += d; n += 1
    return out


def movie(m):
    return {"id": str(m["stream_id"]), "name": m["name"], "o_name": m["name"], "cmd": f"/media/file_{m['stream_id']}.mpg",
            "screenshot_uri": "/poster.png" if m["stream_icon"] else "", "year": m["year"], "rating_imdb": m["rating"],
            "description": f"Résumé du film {m['stream_id']} (portail).", "director": "FFmpeg", "actors": "lavfi, testsrc", "genres_str": "Test, Action",
            "time": "2", "category_id": m["category_id"], "is_series": 0, "series": [], "hd": 1}


OLD_SERIES = [{"id": str(1900 + k), "name": f"Feuilleton d'un seul tenant {k}", "cmd": f"/media/file_{1900 + k}.mpg", "screenshot_uri": f"{BASE}/poster.png",
               "year": "2015", "rating_imdb": "6.5", "description": "Une série rangée parmi les films.", "category_id": "10",
               "is_series": 1, "series": [1, 2, 3, 4]} for k in (1, 2)]


def page(items, p, size):
    p = max(1, p)
    return {"total_items": len(items), "max_page_items": size, "selected_item": 0, "cur_page": 0, "data": items[(p - 1) * size:p * size]}


def api(h, q, mac, tz):
    g = lambda k, d="": q.get(k, [d])[0]
    typ, act = g("type"), g("action")
    tok = h.headers.get("Authorization", "").removeprefix("Bearer ").strip()
    if typ == "stb" and act == "handshake":
        t = secrets.token_hex(16).upper()
        TOKENS[t] = {"mac": mac, "calls": 0, "auth": False}
        return {"token": t, "random": secrets.token_hex(20)}
    s = TOKENS.get(tok)
    if s is None or s["mac"] != mac: return None
    s["calls"] += 1
    if s["calls"] > TOKEN_CALLS:
        TOKENS.pop(tok, None)
        return None
    if typ == "stb" and act == "get_profile":
        if not mac.startswith("00:1A:79"): return []
        prof = {"id": 1, "name": "", "login": "", "mac": mac, "status": 0, "blocked": "0", "msg": "", "block_msg": "", "expire_billing_date": "0000-00-00 00:00:00"}
        if mac.endswith("00:00:03"): prof |= {"status": 1, "blocked": "1", "block_msg": "Abonnement expiré (mock)"}
        if mac.endswith("00:00:02") and not s["auth"]: prof |= {"status": 2, "msg": "Login required"}
        return prof
    if typ == "stb" and act == "do_auth":
        s["auth"] = g("login") == "user" and g("password") == "pass"
        return s["auth"]
    if typ == "account_info" and act == "get_main_info":
        return {"mac": mac, "phone": "March 1, 2027, 12:00 am", "fio": "Abonné Mock", "tariff_plan": "Complet"}
    if typ == "itv":
        if act == "get_genres":
            return [{"id": "*", "title": "All", "alias": "All"}] + [{"id": str(i), "title": n, "alias": n} for i, n in enumerate(M.CATS, 1)]
        chans = [channel(c) for c in M.CHANNELS]
        if act == "get_all_channels":
            if mac.endswith("00:00:05"): return []
            return {"total_items": len(chans), "max_page_items": len(chans), "data": chans}
        if act == "get_ordered_list":
            genre = g("genre", "*")
            return page([c for c in chans if genre in ("*", c["tv_genre_id"])], int(g("p", "1") or 1), PAGE_ITV)
        if act == "create_link":
            cmd = g("cmd")
            if "/ch/" not in cmd: return {"id": "0", "cmd": cmd}
            i = int(cmd.split("/ch/")[1].rstrip("_"))
            c = M.CHANNELS[i - 1]
            if c["dead"]: return {"id": str(i), "cmd": "", "error": "nothing_to_play"}
            pt = secrets.token_hex(8); PLAY.add(pt)
            return {"id": str(i), "cmd": f"ffmpeg {BASE}/play/live/{i}.{'m3u8' if c['hls'] else 'ts'}?play_token={pt}", "streamer_id": 0, "link_id": 1, "load": 0, "error": ""}
        if act == "get_epg_info":
            now = int(time.time()); end = now + int(g("period", "3") or 3) * 3600
            return {"data": {str(c["stream_id"]): programmes(c["stream_id"], now, end) for c in M.CHANNELS if c["num"] % 37}}
        if act == "get_short_epg":
            now = int(time.time())
            return programmes(int(g("ch_id", "1")), now, now + 6 * 3600)[:int(g("size", "10") or 10)]
    if typ == "epg" and act == "get_simple_data_table":
        zone = zoneinfo.ZoneInfo(tz) if tz else datetime.timezone.utc
        day = datetime.datetime.strptime(g("date"), "%Y-%m-%d").replace(tzinfo=zone)
        start = int(day.timestamp())
        items = [p for p in programmes(int(g("ch_id", "1")), start, start + 86400) if start <= p["start_timestamp"] < start + 86400]
        return page(items, int(g("p", "1") or 1), PAGE_EPG)
    if typ == "tv_archive" and act == "create_link":
        pid = g("cmd").split("/media/")[1].split(".")[0]
        pt = secrets.token_hex(8); PLAY.add(pt)
        return {"id": pid, "cmd": f"ffmpeg {BASE}/play/archive/{pid}.ts?play_token={pt}", "storage_id": 1, "download_cmd": False}
    if typ == "vod":
        if act == "get_categories":
            return [{"id": "*", "title": "All", "alias": "*"}] + [{"id": str(10 + i), "title": n, "alias": n} for i, n in enumerate(M.MOVIE_CATS)]
        if act == "get_ordered_list":
            cat = g("category", "*")
            items = [movie(m) for m in M.MOVIES] + OLD_SERIES
            return page([m for m in items if cat in ("*", m["category_id"])], int(g("p", "1") or 1), PAGE_VOD)
        if act == "create_link":
            pt = secrets.token_hex(8); PLAY.add(pt)
            fid = g("cmd").split("_")[-1].split(".")[0]
            return {"id": fid, "cmd": f"ffmpeg {BASE}/play/vod/{fid}-{g('series') or 0}.mp4?play_token={pt}", "storage_id": 1, "subtitles": []}
    if typ == "series":
        if act == "get_categories":
            return [{"id": "*", "title": "All"}, {"id": "20", "title": "Drames"}, {"id": "21", "title": "Comédies"}, {"id": "22", "title": "Animés"}]
        if act == "get_ordered_list":
            p = int(g("p", "1") or 1)
            mid = g("movie_id", "0")
            if mid not in ("", "0"):
                sid = int(mid); season = g("season_id", "0")
                if season not in ("", "0"):   # episodes of one season (series with odd ids)
                    sn = int(season.split(":")[1])
                    return page([{"id": f"{sid}:{sn}:{e}", "name": f"S{sn:02d}E{e:02d} - Épisode {e}", "series_number": e, "cmd": f"/media/file_{sid}{sn}{e}.mpg",
                                  "description": f"Résumé de l'épisode {e} de la saison {sn}.", "screenshot_uri": "/poster.png"} for e in range(1, 7)], p, PAGE_VOD)
                return page([{"id": f"{sid}:{s}", "name": f"Saison {s}", "video_id": str(sid), "cmd": f"/media/file_{sid}{s}.mpg", "is_season": True,
                              "series": list(range(1, 7)) if sid % 2 == 0 else []} for s in range(1, 4)], p, PAGE_VOD)
            cat = g("category", "*")
            items = [{"id": str(s["series_id"]), "name": s["name"], "cmd": "", "screenshot_uri": s["cover"], "year": s["releaseDate"], "rating_imdb": s["rating"],
                      "description": s["plot"] + " (portail)", "genres_str": "Drame", "category_id": s["category_id"], "is_series": 1} for s in M.SERIES]
            return page([s for s in items if cat in ("*", s["category_id"])], p, PAGE_VOD)
    return {}


class H(M.H):
    def do_GET(self):
        u = urllib.parse.urlparse(self.path); q = urllib.parse.parse_qs(u.query); p = u.path
        if p == "/stalker_portal/server/load.php":
            cookies = dict(c.strip().split("=", 1) for c in self.headers.get("Cookie", "").split(";") if "=" in c)
            mac = urllib.parse.unquote(cookies.get("mac", "")).upper()
            js = api(self, q, mac, urllib.parse.unquote(cookies.get("timezone", ""))) if mac else None
            sys.stderr.write(f"   stalker {q.get('type', [''])[0]}.{q.get('action', [''])[0]} mac={mac} {'OK' if js is not None else 'REFUSED'}\n")
            if js is None: return self.send(b"Authorization failed.", "text/plain")
            return self.send(json.dumps({"js": js}).encode(), "application/json")
        if p.startswith("/stalker_portal/c"): return self.send(b"<html><body>mock portal</body></html>", "text/html")
        if p.startswith("/stalker_portal/misc/logos/"): return self.file(os.path.join(M.MEDIA, os.path.basename(p)), "image/png")
        if p.startswith("/play/"):
            if q.get("play_token", [""])[0] not in PLAY: return self.send(b"bad token", "text/plain", 403)
            kind, name = p.split("/")[2], p.split("/")[3]
            if kind == "vod": return self.file(os.path.join(M.MEDIA, "movie.mp4"), "video/mp4")
            if kind == "archive": return self.file(M.LIVE_TS, "video/mp2t")
            self.path = f"/live/stk/stk/{name}"
            return super().do_GET()
        if p == "/epg_half.xml":   # an XMLTV guide for the first category only: the portal's guide has to fill the rest
            with LOCK:
                every = M.CHANNELS
                M.CHANNELS = [c for c in every if c["category_id"] == "1"]
                try: body = M.xmltv()
                finally: M.CHANNELS = every
            return self.send(body, "application/xml")
        if p == "/portal.php": return self.send(b"not found", "text/plain", 404)
        return super().do_GET()


if __name__ == "__main__":
    M.http.server.ThreadingHTTPServer(("0.0.0.0", M.PORT), H).serve_forever()
