#!/usr/bin/env python3
"""HTTP test server for Teluma's response compression (Content-Encoding).

Usage: python3 -I enc_server.py FILES_DIR PORT [UPSTREAM]

  /<file>?enc=LIST   a file of FILES_DIR sent with the encodings of LIST applied in order
                     (identity, gzip, x-gzip, deflate, deflate-raw, br, zstd; "br,gzip" = Brotli, then gzip).
                     enc=auto (the default) picks the best one the request accepts: zstd, br, gzip, deflate.
  /up/<path>?enc=..  the same for UPSTREAM/<path> (the mock IPTV server: an HLS playlist, a guide...);
                     an HLS playlist has its relative addresses made absolute to UPSTREAM, so that its
                     segments are fetched from there, uncompressed.
  /list.m3u?enc=..   an M3U playlist with one channel playing /up/live/user/pass/1.m3u8 through this server.

Each request is logged with what it accepted and what it got: the evidence of what was negotiated.
Needs the Python modules brotli and zstandard for br and zstd.
"""
import gzip, http.server, os, sys, urllib.parse, urllib.request, zlib

FILES, PORT = sys.argv[1], int(sys.argv[2])
UPSTREAM = sys.argv[3].rstrip("/") if len(sys.argv) > 3 else None

def encode(data, enc):
    if enc in ("identity", ""):
        return data
    if enc in ("gzip", "x-gzip"):
        return gzip.compress(data, 6)
    if enc == "deflate":
        return zlib.compress(data, 6)
    if enc == "deflate-raw":
        c = zlib.compressobj(6, zlib.DEFLATED, -15)
        return c.compress(data) + c.flush()
    if enc == "br":
        import brotli
        return brotli.compress(data, quality=6)
    if enc == "zstd":
        import zstandard
        return zstandard.ZstdCompressor(level=3).compress(data)
    raise ValueError(enc)

def pick(accept):
    offered = [a.split(";")[0].strip().lower() for a in (accept or "").split(",")]
    for e in ("zstd", "br", "gzip", "deflate"):
        if e in offered:
            return e
    return "identity"

class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        u = urllib.parse.urlsplit(self.path)
        q = urllib.parse.parse_qs(u.query)
        accept = self.headers.get("Accept-Encoding")
        encs = q.get("enc", ["auto"])[0]
        encs = [pick(accept) if e == "auto" else e for e in (x.strip() for x in encs.split(",")) if e]
        ctype = "application/octet-stream"
        try:
            if u.path == "/list.m3u":
                me = f"http://{self.headers.get('Host')}"
                data = (f'#EXTM3U\n#EXTINF:-1 tvg-id="enc1" group-title="Encodings",Compressed HLS\n'
                        f'{me}/up/live/user/pass/1.m3u8?enc={q.get("hls", ["auto"])[0]}\n').encode()
                ctype = "audio/x-mpegurl"
            elif u.path.startswith("/up/") and UPSTREAM:
                with urllib.request.urlopen(UPSTREAM + u.path[3:]) as r:
                    final = r.geturl(); data = r.read(); ctype = r.headers.get("Content-Type", ctype)
                if final.split("?")[0].endswith(".m3u8") or data.startswith(b"#EXTM3U"):
                    lines = [l if (l.startswith("#") or not l) else urllib.parse.urljoin(final, l) for l in data.decode().splitlines()]
                    data = ("\n".join(lines) + "\n").encode(); ctype = "application/vnd.apple.mpegurl"
            else:
                path = os.path.realpath(os.path.join(FILES, u.path.lstrip("/")))
                if not path.startswith(os.path.realpath(FILES) + os.sep) or not os.path.isfile(path):
                    raise FileNotFoundError(u.path)
                data = open(path, "rb").read()
                ctype = "application/json" if path.endswith(".json") else "text/xml" if path.endswith(".xml") else ctype
        except FileNotFoundError:
            self.send_error(404); return
        body = data
        for e in encs:
            body = encode(body, e)
        header = ", ".join("deflate" if e == "deflate-raw" else e for e in encs if e != "identity")
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        if header:
            self.send_header("Content-Encoding", header)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
        print(f"GET {u.path} accept={accept!r} -> {header or 'identity'} {len(data)} -> {len(body)} bytes", flush=True)

    def log_message(self, *a):
        pass

http.server.ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
