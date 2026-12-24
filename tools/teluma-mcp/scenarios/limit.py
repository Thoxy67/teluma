#!/usr/bin/env python3
"""The connection-limit invariant, end to end: with an account of ONE connection (mock_provider.py --max-conn 1), the
provider must never see two streams of this device at once, whatever the player does. Each step drives the app through
the bridge and reads the mock's own count (/events: open / close / refused per connection, /stats: peak):

  zap        fast channel changes on ExoPlayer, then on mpv (300 ms apart)
  engine     ExoPlayer -> mpv -> ExoPlayer while a channel plays
  stopstart  stop / play / stop / play in quick succession
  catchup    live -> the archive an hour back -> two hours back -> live again
  retry      the provider cuts the stream: the player reconnects
  record     a recording of another channel takes the only place (the player gives it), then stops
  multiview  a second tile on a one-connection account: refused, no connection
  relaunch   the app is killed while it plays and started again (it plays at launch)

  python3 -I tools/teluma-mcp/scenarios/limit.py [-d tv] [--mock http://127.0.0.1:8099] [--steps zap,engine,...] [--setup]

--lazy: the mock runs with --lazy-close (it notices a closed stream only at its next write, a second or more later, as
a server that sleeps between writes): refusals then come from the mock's own count, not from the app; what is checked
is that the app still plays every step to the end in the channel's own format (.ts), never switched to .m3u8.

--setup applies the xtream-mock fixture first (the mock as an Xtream account with archive) and updates it. Needs the
mock on :8099 (adb reverse tcp:8099 tcp:8099). Exit status 1 when any step saw two connections or a refusal.
"""
import json
import os
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import teluma  # noqa: E402

args = sys.argv[1:]
opt = lambda k, d=None: args[args.index(k) + 1] if k in args else d
DEV = opt("-d", "tv")
MOCK = opt("--mock", "http://127.0.0.1:8099")
ALL = ["zap", "engine", "stopstart", "catchup", "retry", "record", "multiview", "relaunch"]
STEPS = opt("--steps", ",".join(ALL)).split(",")
LAZY = "--lazy" in args
dev = teluma.devices_for(DEV)[0]


def mock(path):
    with urllib.request.urlopen(MOCK + path, timeout=5) as r:
        return json.loads(r.read())


def call(cmd, **a):
    return dev.call(cmd, a)


def ready(timeout=15000):
    try:
        call("wait", expr="playing.state == READY", timeout=timeout)
        return True
    except teluma.BridgeError:
        return False


def channels():
    r = call("pl.channels", n=8)
    return [row[r["cols"].split(",").index("key")] for row in r["rows"]][:8]


def overlaps(ev):
    """the most stream connections the mock counted at once, and the refusals, from its events"""
    peak = max([e["active"] for e in ev if e["ev"] in ("open", "hls")] or [0])
    refused = [e for e in ev if e["ev"] == "refused"]
    return peak, refused


results = []


def run(name, fn):
    mock("/control?reset=1")
    call("net_log", clear=True)
    t0 = time.time()
    note = ""
    try:
        note = fn() or ""
    except Exception as e:  # noqa: BLE001
        note = f"step failed: {e}"
    time.sleep(2.5)  # what closes late is seen
    ev = mock("/events")
    peak, refused = overlaps(ev)
    net = call("net_log", open=True)
    app_peak = max((net.get("peakPerHost") or {}).values() or [0])
    fmt = ""
    if LAZY:
        ready(30000)
        st = call("state", fields="playing").get("state", {}).get("playing") or {}
        fmts = call("pref.get", prefix="ap_fmt_") or {}
        fmt = f"url={str(st.get('url', ''))[-8:]} state={st.get('state')} formats={fmts}"
        ok = peak <= 1 and not fmts and str(st.get("url", "")).endswith(".ts") and st.get("state") == "READY" and not note.startswith("step failed")
    else:
        ok = peak <= 1 and not refused and not note.startswith("step failed")
    results.append((name, ok))
    print(f"{'PASS' if ok else 'FAIL'} {name:10s} mock peak={peak} refused={len(refused)} opens={sum(1 for e in ev if e['ev'] == 'open')} "
          f"app peak={app_peak} {time.time() - t0:.1f}s {note} {fmt}", flush=True)
    if not ok and not LAZY:
        for e in ev:
            print("   ", e)


def zap():
    ch = channels()
    call("engine", name="exo")
    call("play", ch=ch[0]); ready()
    for c in ch[1:6]:
        call("play", ch=c, settle=False); time.sleep(0.3)
    ready()
    call("engine", name="mpv"); ready()
    for c in ch[1:6]:
        call("play", ch=c, settle=False); time.sleep(0.3)
    r = ready()
    call("engine", name="exo"); ready()
    return "" if r else "(mpv did not settle READY)"


def engine():
    ch = channels()
    call("engine", name="exo"); call("play", ch=ch[1]); ready()
    for e in ("mpv", "exo", "mpv", "exo"):
        call("engine", name=e); ready()


def stopstart():
    ch = channels()
    for c in (ch[2], ch[3], ch[2]):
        call("play", ch=c, settle=False); time.sleep(0.4)
        call("stop", settle=False); time.sleep(0.2)
    call("play", ch=ch[3]); ready()


def catchup():
    ch = channels()
    call("play", ch=ch[1]); ready()
    call("catchup", ch=ch[1], ago=60); ready()
    call("catchup", ch=ch[1], ago=120); ready()
    call("play", ch=ch[1]); ready()


def retry():
    ch = channels()
    call("play", ch=ch[2]); ready()
    mock("/control?drop=1")
    time.sleep(1.5)
    return "" if ready(20000) else "(did not come back)"


def record():
    ch = channels()
    call("play", ch=ch[0]); ready()
    r = call("rec", ch=ch[4])
    time.sleep(6)
    running = [x for x in r.get("recordings", []) if x.get("running")]
    call("rec", stop="all")
    time.sleep(1)
    call("play", ch=ch[0]); ready()
    return f"(recordings running: {len(running)})"


def multiview():
    ch = channels()
    call("play", ch=ch[0]); ready()
    call("act", go="multiview", params={"ch": ch[0]})
    time.sleep(3)
    try:
        call("mv.add", ch=ch[1])
    except teluma.BridgeError as e:
        return f"(mv.add: {e})"
    time.sleep(3)
    call("act", key="back"); time.sleep(1); call("act", key="back")
    call("play", ch=ch[0]); ready()


def relaunch():
    ch = channels()
    call("play", ch=ch[5]); ready()
    dev.force_stop()
    dev.launch()
    return "" if ready(20000) else "(nothing played at launch)"


if "--setup" in args:
    cfg = json.load(open(os.path.join(os.path.dirname(HERE), "fixtures", "xtream-mock.json")))
    cfg = json.loads(json.dumps(cfg).replace("${MOCK}", MOCK))
    call("config.apply", config=cfg)
    call("sync", wait=True, timeout=120000)
    dev.launch()

for s in STEPS:
    run(s, globals()[s])

bad = [n for n, ok in results if not ok]
print("ALL PASS" if not bad else f"FAILED: {', '.join(bad)}")
sys.exit(1 if bad else 0)
