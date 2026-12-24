#!/usr/bin/env python3
"""Tests of the MCP server and the client without a device: a scripted stdio session against a fake bridge.

  python3 -I tools/teluma-mcp/test_server.py
"""
import http.server
import io
import json
import os
import sys
import threading
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server  # noqa: E402
import teluma  # noqa: E402

TOKEN = "t0ken"
CALLS = []


class FakeBridge(http.server.BaseHTTPRequestHandler):
    """answers /rpc like the app's bridge, for a few commands; checks the token like the network mode"""
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def reply(self, code, body, ctype="application/json"):
        b = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            return self.reply(401, {"ok": False})
        if self.path.startswith("/shot.jpg"):
            return self.reply(200, b"\xff\xd8\xff\xe0fakejpeg", "image/jpeg")
        self.reply(404, {"ok": False})

    def do_POST(self):
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            return self.reply(401, {"ok": False, "error": {"code": "unauthorized"}})
        req = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        CALLS.append(req)
        cmd, args = req.get("cmd"), req.get("args", {})
        if cmd == "state":
            r = {"cursor": 3, "state": {"playing": {"state": "READY"}}} if not args.get("since") else {"cursor": 4, "changed": {"playing.pos": 10}}
            return self.reply(200, {"ok": True, "r": r, "ms": 1})
        if cmd == "act":
            return self.reply(200, {"ok": True, "r": {"ms": 120, "changed": {"screen.top": "PlayerScreen"}}})
        if cmd == "wait":
            return self.reply(200, {"ok": False, "error": {"code": "wait_timeout", "message": "still false", "hint": "raise timeout"}})
        if cmd == "pl.add":
            return self.reply(200, {"ok": True, "r": {"id": 1, "args": args}})
        if cmd == "config.apply":
            return self.reply(200, {"ok": True, "r": args})
        self.reply(200, {"ok": False, "error": {"code": "unknown_cmd", "message": cmd}})


class T(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeBridge)
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()
        port = cls.httpd.server_address[1]
        cls.aliases = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"teluma-test-devices-{os.getpid()}.json")
        with open(cls.aliases, "w") as h:
            json.dump({"devices": {"fake": {"addr": f"127.0.0.1:{port}", "token": TOKEN}, "fake2": {"addr": f"127.0.0.1:{port}", "token": TOKEN},
                                   "bad": {"addr": f"127.0.0.1:{port}", "token": "wrong"}}}, h)
        os.environ["TELUMA_DEVICES"] = cls.aliases

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        os.remove(cls.aliases)

    def session(self, *msgs):
        inp = io.StringIO("".join(json.dumps(m) + "\n" for m in msgs))
        out = io.StringIO()
        server.serve(inp, out)
        return [json.loads(l) for l in out.getvalue().splitlines()]

    def test_initialize_list_call(self):
        r = self.session(
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t"}}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "state", "arguments": {"device": "fake", "fields": "playing"}}},
        )
        self.assertEqual([1, 2, 3], [m["id"] for m in r])  # no answer to the notification
        self.assertEqual("teluma", r[0]["result"]["serverInfo"]["name"])
        names = {t["name"] for t in r[1]["result"]["tools"]}
        for n in ("devices", "state", "ui_tree", "act", "play", "stop", "prefs_get", "prefs_set", "options_list", "options_set", "playlists", "sync", "epg",
                  "wait_for", "logs", "screenshot", "audit", "trace_start", "trace_stop", "batch", "form", "wizard", "wizard_run", "config_export", "config_apply",
                  "inspect", "query_db", "perf", "call"):
            self.assertIn(n, names)
        for t in r[1]["result"]["tools"]:
            self.assertEqual("object", t["inputSchema"]["type"])
            self.assertIn("device", t["inputSchema"]["properties"]) if t["name"] != "devices" else None
            self.assertGreater(len(t["description"]), 30, t["name"])
        text = json.loads(r[2]["result"]["content"][0]["text"])
        self.assertEqual("READY", text["state"]["playing"]["state"])
        self.assertEqual({"cmd": "state", "args": {"fields": "playing"}}, CALLS[-1])

    def test_structured_error_with_hint(self):
        r = self.session({"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": {"name": "wait_for", "arguments": {"device": "fake", "expr": "playing.state == READY"}}})
        res = r[0]["result"]
        self.assertTrue(res["isError"])
        e = json.loads(res["content"][0]["text"])["error"]
        self.assertEqual(("wait_timeout", "raise timeout", "fake"), (e["code"], e["hint"], e["device"]))

    def test_bad_token_and_unknown_tool(self):
        r = self.session({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "state", "arguments": {"device": "bad"}}},
                         {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "nope", "arguments": {}}},
                         {"jsonrpc": "2.0", "id": 3, "method": "no/such"})
        self.assertEqual("unauthorized", json.loads(r[0]["result"]["content"][0]["text"])["error"]["code"])
        self.assertEqual("unknown_tool", json.loads(r[1]["result"]["content"][0]["text"])["error"]["code"])
        self.assertEqual(-32601, r[2]["error"]["code"])

    def test_several_devices_merge_by_name(self):
        r = self.session({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "act", "arguments": {"device": "fake,fake2", "key": "down"}}})
        res = json.loads(r[0]["result"]["content"][0]["text"])
        self.assertEqual({"fake", "fake2"}, set(res))
        self.assertEqual("PlayerScreen", res["fake"]["changed"]["screen.top"])

    def test_screenshot_is_an_image(self):
        r = self.session({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "screenshot", "arguments": {"device": "fake"}}})
        c = r[0]["result"]["content"][0]
        self.assertEqual(("image", "image/jpeg"), (c["type"], c["mimeType"]))

    def test_playlists_action_and_fixture(self):
        r = self.session({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "playlists", "arguments": {"device": "fake", "action": "add", "url": "http://x/l.m3u"}}},
                         {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "config_apply", "arguments": {"device": "fake", "fixture": "xtream-mock"}}})
        self.assertEqual({"url": "http://x/l.m3u"}, json.loads(r[0]["result"]["content"][0]["text"])["args"])
        cfg = json.loads(r[1]["result"]["content"][0]["text"])["config"]
        self.assertTrue(cfg["reset"])
        self.assertTrue(cfg["playlists"][0]["url"].startswith("http://"))  # ${MOCK} replaced

    def test_cli_args(self):
        self.assertEqual({"a": 1, "b": "x y", "c": {"k": True}, "d": [1, 2]}, teluma.parse_kv(["a=1", "b=x y", 'c={"k":true}', "d=[1,2]"]))
        with self.assertRaises(teluma.BridgeError):
            teluma.parse_kv(["nokey"])


if __name__ == "__main__":
    unittest.main(verbosity=1)
