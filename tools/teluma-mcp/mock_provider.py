#!/usr/bin/env python3
"""A tiny IPTV provider for bridge tests (Python stdlib; ffmpeg only to make its one test clip, once).

  python3 -I tools/teluma-mcp/mock_provider.py [--port 8099] [--host PUBLIC_HOST] [--channels 12] [--max-conn 1]
                                               [--over 403|close|hang] [--epg normal|tz-dst] [--kbps 64]

Serves, for the account user / pass (any other password: auth 0):
  /get.php?username=user&password=pass&type=m3u_plus   the M3U (tvg-id, tvg-logo, group-title, url-tvg)
  /playlist.m3u                                        the same without login
  /xmltv.php?username=..  /epg.xml                     the matching XMLTV (now -1 day .. +2 days)
  /player_api.php[?action=get_live_categories|get_live_streams|get_vod_categories|get_vod_streams|get_series_categories|get_series|get_short_epg]
  /live/user/pass/<id>.ts                              an endless real-time MPEG-TS (the test clip in a loop)
  /live/user/pass/<id>.m3u8, /hls/<id>/<n>.ts          the same as HLS
  /timeshift/user/pass/<min>/<start>/<id>.ts           catch-up (Xtream form; every channel has 3 days of archive): the same stream
  /stats                                               connections: active now, peak, refused, per stream and client
  /events?since=N                                      what happened to the stream connections: open, close, refused (ms, client port)
  /control?max=N&over=403                              changes the limit while running; /control?reset=1 zeroes the peak and the events;
                                                       /control?drop=1 cuts every stream open (the player's retry)

Connections count like a panel's: every open stream request (TS, or HLS segment fetch in the last 15 s per client
and channel) is one; past max_connections the next one is refused (403), closed at once, or left hanging. A TS
connection stops counting the moment its client closes it (its FIN is watched for between writes, as an epoll-based
server sees it), not at the next write a second later.
Devices reach it on the LAN (--host = this computer's address) or over USB with `adb reverse tcp:8099 tcp:8099`
(--host 127.0.0.1), which keeps a tablet on mobile data off its data plan.
"""
import argparse
import gzip
import select
import http.server
import json
import os
import shutil
import socketserver
import subprocess
import threading
import time
import urllib.parse

ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, default=8099)
ap.add_argument("--host", default="127.0.0.1", help="the address devices use to reach this server (goes in the M3U)")
ap.add_argument("--channels", type=int, default=12)
ap.add_argument("--max-conn", type=int, default=1)
ap.add_argument("--over", default="403", choices=["403", "close", "hang"])
ap.add_argument("--epg", default="normal", choices=["normal", "tz-dst"])
ap.add_argument("--lazy-close", action="store_true", help="notice a closed client only at the next write (as a server that sleeps between writes)")
ap.add_argument("--kbps", type=int, default=64, help="bitrate of the test clip (tiny: mobile data)")
ap.add_argument("--media", default=os.path.join(os.environ.get("XDG_CACHE_HOME", os.path.expanduser("~/.cache")), "teluma-mock"))
args = ap.parse_args()
BASE = f"http://{args.host}:{args.port}"
USER, PASS = "user", "pass"

lock = threading.Lock()
state = {"max": args.max_conn, "over": args.over, "active": {}, "peak": 0, "refused": 0, "served": 0, "hls": {}, "drop": 0}
events = []  # (seq, t ms, kind open|close|refused|hls, key, client port, active after)
T0 = time.time()


def event(kind, key, port):
    """under lock"""
    events.append({"n": len(events) + 1, "ms": int((time.time() - T0) * 1000), "ev": kind, "key": key, "port": port, "active": count_now()})
    del events[:-2000]


def clip():
    """a 10 min 160x90 clip with a tone, at ~kbps: made once with ffmpeg (long: each loop restarts the timestamps)"""
    os.makedirs(args.media, exist_ok=True)
    p = os.path.join(args.media, f"clip{args.kbps}-600.ts")
    if not os.path.exists(p):
        if not shutil.which("ffmpeg"):
            raise SystemExit("ffmpeg is needed once to make the test clip")
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                        "-t", "600", "-c:v", "libx264", "-preset", "veryfast", "-g", "25", "-b:v", f"{max(16, args.kbps - 24)}k", "-pix_fmt", "yuv420p",
                        "-c:a", "aac", "-b:a", "24k", "-f", "mpegts", p], check=True)
    return p


CLIP = clip()
CLIP_BYTES = open(CLIP, "rb").read()
CLIP_SEC = 600.0


local = threading.local()


def base():
    """the address the device used to reach us (LAN address, or 127.0.0.1 through adb reverse)"""
    return getattr(local, "base", BASE)


def channels():
    return [{"id": i, "name": f"Test {i}", "epg": f"test{i}.mock", "group": ["News", "Sport", "Movies", "Kids"][i % 4], "logo": f"{base()}/logo/{i}.png"}
            for i in range(1, args.channels + 1)]


def m3u():
    out = [f'#EXTM3U url-tvg="{base()}/epg.xml"']
    for c in channels():
        out.append(f'#EXTINF:-1 tvg-id="{c["epg"]}" tvg-name="{c["name"]}" tvg-logo="{c["logo"]}" group-title="{c["group"]}" catchup="xc" catchup-days="3",{c["name"]}')
        out.append(f"{base()}/live/{USER}/{PASS}/{c['id']}.ts")
    return "\n".join(out) + "\n"


def xmltv():
    """programmes of 30 min from -1 day to +2 days; tz-dst: odd offsets, a DST change and overlaps"""
    now = int(time.time()) // 1800 * 1800
    fmt = lambda t, off="+0000": time.strftime("%Y%m%d%H%M%S", time.gmtime(t)) + " " + off
    out = ['<?xml version="1.0" encoding="UTF-8"?>', '<tv generator-info-name="teluma-mock">']
    chs = channels()[:2000]
    for c in chs:
        out.append(f'<channel id="{c["epg"]}"><display-name>{c["name"]}</display-name></channel>')
    for c in chs:
        t = now - 86400
        k = 0
        while t < now + 2 * 86400:
            off = "+0000"
            if args.epg == "tz-dst":
                # +0100 before 'now', +0200 after (a DST change), +0530 on odd channels, an overlap every 7th
                off = "+0530" if c["id"] % 2 else ("+0100" if t < now else "+0200")
            sign = 1 if off[0] == "+" else -1
            shift = sign * (int(off[1:3]) * 3600 + int(off[3:5]) * 60)
            a, b = t + shift, t + 1800 + shift + (600 if args.epg == "tz-dst" and k % 7 == 3 else 0)
            out.append(f'<programme start="{fmt(a, off)}" stop="{fmt(b, off)}" channel="{c["epg"]}"><title>{c["name"]} show {k}</title><desc>Programme {k} of {c["name"]}</desc></programme>')
            t += 1800
            k += 1
    out.append("</tv>")
    return "\n".join(out)


def api(q):
    if q.get("username") != USER or q.get("password") != PASS:
        return {"user_info": {"auth": 0}}
    a = q.get("action")
    cats = sorted({c["group"] for c in channels()})
    if a == "get_live_categories":
        return [{"category_id": str(i + 1), "category_name": g, "parent_id": 0} for i, g in enumerate(cats)]
    if a == "get_live_streams":
        return [{"num": c["id"], "name": c["name"], "stream_type": "live", "stream_id": c["id"], "stream_icon": c["logo"], "epg_channel_id": c["epg"],
                 "category_id": str(cats.index(c["group"]) + 1), "tv_archive": 1, "tv_archive_duration": 3} for c in channels()]
    if a in ("get_vod_categories", "get_series_categories", "get_vod_streams", "get_series"):
        return []
    if a == "get_short_epg":
        return {"epg_listings": []}
    with lock:
        active = sum(len(v) for v in state["active"].values())
    return {"user_info": {"auth": 1, "status": "Active", "username": USER, "password": PASS, "exp_date": str(int(time.time()) + 30 * 86400),
                          "is_trial": "0", "active_cons": str(active), "max_connections": str(state["max"]), "allowed_output_formats": ["ts", "m3u8"]},
            "server_info": {"url": base().split("//")[1].split(":")[0], "port": base().rsplit(":", 1)[1], "server_protocol": "http", "timezone": "UTC", "timestamp_now": int(time.time())}}


def stats():
    with lock:
        act = {k: len(v) for k, v in state["active"].items() if v}
        hls = {k: round(time.time() - t, 1) for k, t in state["hls"].items() if time.time() - t < 15}
        return {"max": state["max"], "over": state["over"], "active": sum(act.values()) + len(hls), "streams": act, "hls": hls,
                "peak": state["peak"], "refused": state["refused"], "served": state["served"]}


def count_now():
    return sum(len(v) for v in state["active"].values()) + sum(1 for t in state["hls"].values() if time.time() - t < 15)


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):
        pass

    def send(self, code, body, ctype="text/plain", gz=False):
        if isinstance(body, str):
            body = body.encode()
        if gz:
            body = gzip.compress(body)
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        if gz:
            self.send_header("Content-Encoding", "gzip")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        p = u.path
        client = self.client_address[0]
        local.base = "http://" + self.headers.get("Host", f"{args.host}:{args.port}")
        if p in ("/get.php", "/playlist.m3u"):
            if p == "/get.php" and (q.get("username") != USER or q.get("password") != PASS):
                return self.send(401, "bad login")
            return self.send(200, m3u(), "audio/x-mpegurl")
        if p in ("/xmltv.php", "/epg.xml"):
            return self.send(200, xmltv(), "application/xml", gz="gzip" in self.headers.get("Accept-Encoding", ""))
        if p == "/player_api.php":
            return self.send(200, json.dumps(api(q)), "application/json")
        if p == "/stats":
            return self.send(200, json.dumps(stats()), "application/json")
        if p == "/events":
            since = int(q.get("since", "0"))
            with lock:
                return self.send(200, json.dumps([e for e in events if e["n"] > since]), "application/json")
        if p == "/control":
            with lock:
                if "max" in q:
                    state["max"] = int(q["max"])
                if "over" in q:
                    state["over"] = q["over"]
                if "drop" in q:
                    state["drop"] += 1
                if "reset" in q:
                    state["peak"] = state["refused"] = state["served"] = 0
                    events.clear()
            return self.send(200, json.dumps(stats()), "application/json")
        if p.startswith("/logo/"):
            # a 1x1 PNG
            return self.send(200, bytes.fromhex("89504e470d0a1a0a0000000d4948445200000001000000010806000000"
                                                "1f15c4890000000d4944415478da63f8cfc0f01f0005000201a1e7c1f10000000049454e44ae426082"), "image/png")
        parts = p.strip("/").split("/")
        if len(parts) == 4 and parts[0] == "live":
            if parts[1] != USER or parts[2] != PASS:
                return self.send(403, "bad login")
            sid, ext = parts[3].rsplit(".", 1)
            if ext == "m3u8":
                n = int(time.time() // 10)
                body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:%d\n" % n + "".join(
                    f"#EXTINF:10.0,\n{base()}/hls/{sid}/{n + i}.ts\n" for i in range(3))
                return self.send(200, body, "application/vnd.apple.mpegurl")
            return self.stream(sid, client)
        if len(parts) == 6 and parts[0] == "timeshift":
            if parts[1] != USER or parts[2] != PASS:
                return self.send(403, "bad login")
            return self.stream("ts" + parts[5].rsplit(".", 1)[0], client)
        if len(parts) == 3 and parts[0] == "hls":
            key = f"{client}/{parts[1]}"
            with lock:
                fresh = key not in state["hls"] or time.time() - state["hls"][key] >= 15
                if fresh and count_now() >= state["max"] > 0:
                    state["refused"] += 1
                    event("refused", key, self.client_address[1])
                    return self.send(403, "max connections")
                if fresh:
                    event("hls", key, self.client_address[1])
                state["hls"][key] = time.time()
                state["served"] += 1
                state["peak"] = max(state["peak"], count_now())
            seg = len(CLIP_BYTES) // 60 // 188 * 188; i = int(parts[2].split(".")[0]) % 60
            return self.send(200, CLIP_BYTES[i * seg:(i + 1) * seg], "video/mp2t")
        return self.send(404, "not found")

    def stream(self, sid, client):
        key = f"{client}/{sid}"
        with lock:
            port = self.client_address[1]
            if count_now() >= state["max"] > 0:
                state["refused"] += 1
                over = state["over"]
                event("refused", key, port)
            else:
                over = None
                state["active"].setdefault(key, []).append(time.time())
                state["served"] += 1
                state["peak"] = max(state["peak"], count_now())
                event("open", key, port)
        if over == "403":
            return self.send(403, "max connections reached")
        if over == "close":
            self.close_connection = True
            return
        if over == "hang":
            time.sleep(60)
            self.close_connection = True
            return
        try:
            self.send_response(200)
            self.send_header("Content-Type", "video/mp2t")
            self.send_header("Connection", "close")
            self.end_headers()
            rate = len(CLIP_BYTES) / CLIP_SEC
            chunk = 188 * 64
            t0 = time.time()
            sent = 0
            drop = state["drop"]
            while True:
                for i in range(0, len(CLIP_BYTES), chunk):
                    self.wfile.write(CLIP_BYTES[i:i + chunk])
                    sent += min(chunk, len(CLIP_BYTES) - i)
                    # real time, after a 2 s head start (players buffer before they show)
                    ahead = sent / rate - (time.time() - t0) - 2
                    # the wait watches the socket: the client's FIN (or RST) ends the connection at once
                    if state["drop"] != drop:
                        raise ConnectionResetError("dropped by /control")
                    if ahead > 0 and args.lazy_close:
                        time.sleep(ahead)
                    elif ahead > 0 and select.select([self.connection], [], [], ahead)[0]:
                        if not self.connection.recv(4096):
                            raise ConnectionResetError("closed by the client")
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            self.close_connection = True
            with lock:
                lst = state["active"].get(key, [])
                if lst:
                    lst.pop()
                event("close", key, port)


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    print(f"mock provider on :{args.port} (as {BASE}), {args.channels} channels, max {args.max_conn} connection(s), clip {CLIP}", flush=True)
    print(f"  M3U  {BASE}/get.php?username={USER}&password={PASS}&type=m3u_plus   Xtream {BASE}  {USER}/{PASS}   stats {BASE}/stats", flush=True)
    Server(("0.0.0.0", args.port), H).serve_forever()
