#!/usr/bin/env python3
"""Calls tools of the MCP server through a real stdio session (handy to try it from a shell, and for the smoke test).

  python3 tools/teluma-mcp/mcp_call.py TOOL '{"device":"tv",...}' [TOOL2 'ARGS2' ...]
"""
import json
import os
import subprocess
import sys
import time

here = os.path.dirname(os.path.abspath(__file__))
p = subprocess.Popen([sys.executable, "-I", os.path.join(here, "server.py")], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)


def rpc(i, method, params=None):
    p.stdin.write(json.dumps({"jsonrpc": "2.0", "id": i, "method": method, "params": params or {}}) + "\n")
    p.stdin.flush()
    return json.loads(p.stdout.readline())


rpc(0, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "mcp_call"}})
p.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
args = sys.argv[1:]
rc = 0
for n in range(0, len(args), 2):
    name, a = args[n], json.loads(args[n + 1]) if n + 1 < len(args) else {}
    t0 = time.time()
    r = rpc(n + 1, "tools/call", {"name": name, "arguments": a})["result"]
    ms = int((time.time() - t0) * 1000)
    for c in r["content"]:
        print(f"[{name} {ms} ms{' ERROR' if r.get('isError') else ''}]", c["text"] if c["type"] == "text" else f"<image {c['mimeType']} {len(c['data']) * 3 // 4} bytes>")
    rc |= bool(r.get("isError"))
p.stdin.close()
p.wait()
sys.exit(rc)
