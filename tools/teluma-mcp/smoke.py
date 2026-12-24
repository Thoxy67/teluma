#!/usr/bin/env python3
"""Smoke test of the bridge on real devices, with the latency of common operations against plain adb.

  python3 -I tools/teluma-mcp/smoke.py [-d tv,tablet] [--mock] [--no-compare]

--mock: also applies the m3u-small fixture (needs mock_provider.py on :8099 and `adb reverse tcp:8099 tcp:8099`),
plays channel 2, waits for READY and dumps the zap trace. Never touches the released package.
"""
import json
import os
import statistics
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import teluma  # noqa: E402

args = sys.argv[1:]
spec = args[args.index("-d") + 1] if "-d" in args else "tv,tablet"
mock = "--mock" in args
compare = "--no-compare" not in args
failures = []


def timed(fn, n=1):
    ts, r = [], None
    for _ in range(n):
        t0 = time.perf_counter()
        r = fn()
        ts.append((time.perf_counter() - t0) * 1000)
    return r, statistics.median(ts)


def step(dev, name, fn, check=lambda r: True, n=1):
    try:
        r, ms = timed(fn, n)
        ok = check(r)
    except Exception as e:  # noqa: BLE001
        r, ms, ok = {"error": str(e)}, 0, False
    print(f"  {'PASS' if ok else 'FAIL'} {name:<28} {ms:7.0f} ms  {json.dumps(r, ensure_ascii=False)[:150] if not ok else ''}", flush=True)
    if not ok:
        failures.append(f"{dev.name}: {name}")
    return r, ms


def adb_ms(dev, *cmd, n=3):
    _, ms = timed(lambda: subprocess.run(["adb", "-s", dev.serial] + list(cmd), capture_output=True), n)
    return ms


for dev in teluma.devices_for(spec):
    assert dev.package != teluma.REAL_PKG
    print(f"== {dev.name} ({dev.serial or dev.addr}, {dev.package})")
    lat = {}
    step(dev, "ping (process start)", lambda: dev.call("ping"), lambda r: r.get("pong"))
    step(dev, "launch", lambda: dev.launch(), lambda r: r.get("launched"))
    _, lat["state"] = step(dev, "state", lambda: dev.call("state"), lambda r: "screen" in r["state"], n=5)
    _, lat["state since"] = step(dev, "state since (diff)", lambda: dev.call("state", {"since": dev.call("state")["cursor"]}), lambda r: "cursor" in r, n=3)
    _, lat["tree"] = step(dev, "tree", lambda: dev.call("tree"), lambda r: r["n"] >= 0, n=3)
    step(dev, "go home", lambda: dev.call("act", {"go": "home"}), lambda r: "ms" in r)
    _, lat["key (settled)"] = step(dev, "key down (settled)", lambda: dev.call("act", {"key": "down"}), lambda r: "ms" in r, n=3)
    _, lat["key (no settle)"] = step(dev, "key down (no settle)", lambda: dev.call("act", {"key": "down", "settle": False}), lambda r: "ms" in r, n=3)
    step(dev, "go settings", lambda: dev.call("act", {"go": "settings"}), lambda r: "ms" in r)
    step(dev, "form (settings rows)", lambda: dev.call("form"), lambda r: "buttons" in r)
    step(dev, "go home again", lambda: dev.call("act", {"go": "home"}), lambda r: "ms" in r)
    step(dev, "options.list q=engine", lambda: dev.call("options.list", {"q": "engine"}), lambda r: r["n"] >= 1)
    step(dev, "audit labels,memory", lambda: dev.call("audit", {"checks": "labels,memory,threads,gate"}), lambda r: "checks" in r)
    step(dev, "logs", lambda: dev.call("logs", {"n": 5}), lambda r: "cursor" in r)
    step(dev, "inspect Repo.playlist", lambda: dev.call("inspect", {"path": "Repo.playlist"}), lambda r: True)
    step(dev, "db.query", lambda: dev.call("db.query", {"sql": "SELECT id,name,type FROM playlist"}), lambda r: "rows" in r)
    _, lat["shot 480 jpeg"] = step(dev, "screenshot", lambda: len(dev.shot()[0]), lambda r: r > 1000, n=3)
    step(dev, "content call (no port)", lambda: dev.content_call("ping"), lambda r: r.get("ok"))
    if mock:
        step(dev, "config.apply m3u-small", lambda: dev.call("config.apply", {"config": {"reset": True, "playlists": [{"type": "m3u", "name": "Mock M3U", "url": "http://127.0.0.1:8099/playlist.m3u", "vod": False}]}}),
             lambda r: r["playlists"][0]["sync"]["ok"])
        time.sleep(1.5)
        dev.call("trace.start")
        step(dev, "play 2", lambda: dev.call("play", {"ch": "2"}), lambda r: "ms" in r)
        step(dev, "wait READY 8 s", lambda: dev.call("wait", {"expr": "playing.state == READY", "timeout": 8000}), lambda r: r["ok"])
        r, _ = step(dev, "trace.stop", lambda: dev.call("trace.stop"), lambda r: r["zaps"])
        if r.get("zaps"):
            print("     zap marks:", json.dumps(r["zaps"][-1]["marks"])[:400])
        step(dev, "stop", lambda: dev.call("stop"), lambda r: "ms" in r)
    if compare and dev.serial:
        lat["adb: input keyevent"] = adb_ms(dev, "shell", "input", "keyevent", "KEYCODE_DPAD_DOWN")
        lat["adb: screencap png"] = adb_ms(dev, "exec-out", "screencap", "-p")
        lat["adb: dumpsys window (focus)"] = adb_ms(dev, "shell", "dumpsys", "window", "windows")
        lat["adb: uiautomator dump"] = adb_ms(dev, "shell", "uiautomator", "dump", "/sdcard/x.xml", n=1)
        lat["adb: content call ping"] = adb_ms(dev, "shell", "content", "call", "--uri", f"content://{dev.package}.bridge", "--method", "rpc", "--arg", "'{\"cmd\":\"ping\"}'")
    print("  latency (median ms): " + ", ".join(f"{k} {v:.0f}" for k, v in lat.items()))

print("FAILED: " + ", ".join(failures) if failures else "ALL PASS")
sys.exit(1 if failures else 0)
