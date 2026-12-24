#!/usr/bin/env python3
"""MCP server (JSON-RPC 2.0 over stdio, by hand, Python stdlib) for the Teluma debug bridge.

Registered in the repo's .mcp.json. Every tool takes `device` (an alias of devices.json such as tv / tablet, an adb
serial, 'tv,tablet' to run on several and get the results by device, or 'all') and `package` (the debug build,
default com.thoxy.teluma.bridge). Results are compact JSON text; screenshots come back as images.
"""
import json
import os
import sys
import traceback

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import teluma  # noqa: E402

PROTOCOL = "2025-06-18"
DEV = {"device": {"type": "string", "description": "tv | tablet | an adb serial | 'tv,tablet' (several: results keyed by device) | all. Default: the only device attached."},
       "package": {"type": "string", "description": "debug package (default com.thoxy.teluma.bridge)"}}


def obj(props=None, required=None):
    p = dict(DEV)
    p.update(props or {})
    s = {"type": "object", "properties": p}
    if required:
        s["required"] = required
    return s


S, I, B, O, A = ({"type": "string"}, {"type": "integer"}, {"type": "boolean"}, {"type": "object"}, {"type": "array", "items": {}})


def d(t, desc):
    return dict(t, description=desc)


# name -> (description, input schema, handler(device, args) -> result)
TOOLS = {}


def tool(name, desc, schema):
    def reg(fn):
        TOOLS[name] = (desc, schema, fn)
        return fn
    return reg


def bridge(cmd, keys=None, rename=None):
    """a tool that is one bridge command, its args passed through (minus device/package)"""
    def fn(dev, a):
        args = {k: v for k, v in a.items() if k not in ("device", "package") and (keys is None or k in keys)}
        for x, y in (rename or {}).items():
            if x in args:
                args[y] = args.pop(x)
        return dev.call(cmd, args)
    return fn


@tool("devices", "The devices adb sees and the configured aliases (tv, tablet...). Start here.", {"type": "object", "properties": {}})
def _devices(_dev, _a):
    return {"adb": teluma.adb_devices(), "aliases": teluma.load_aliases()}


TOOLS["state"] = ("App state as compact JSON. Default fields: app, screen (top screen, stack, side panels, focused element), playing "
                  "(state IDLE|LOADING|READY|BUFFERING|PAUSED|ERROR, channel, engine, pos, ttff ms, rebuffers, stats buf/kbps/drop), sync. "
                  "Other fields: playlists, lists, epg, prefs, link, gate, party, perf, device, bridge, or 'all'. Dotted paths select parts (playing.stats.buf). "
                  "Pass since=<cursor of a previous answer> to get only what changed.",
                  obj({"fields": d(S, "comma list, e.g. 'playing,screen' or 'link.peers'"), "since": d(I, "cursor from an earlier state"), "reveal": d(B, "secrets in clear")}),
                  bridge("state"))
TOOLS["ui_tree"] = ("What is on screen: the actionable elements and the focused one, each with an id (w0.1.2; list rows w0.3#5), role, text, "
                    "flags (f focused, sel, off disabled, on switch, chk checked, cut ellipsized) and bounds [x,y,w,h]. full=true nests every visible view. "
                    "Use ids or visible texts with act.", obj({"full": B, "rows": d(I, "list rows around the focused row (default 8)"), "grep": d(S, "regex filter"), "window": d(I, "0 = activity")}),
                    bridge("tree"))
TOOLS["act"] = ("Performs user actions, waits until the UI settles and returns what changed (screen, focus, playing) with timing. "
                "Order when combined: go, click, longclick, focus, text, key. key: up down left right ok back menu info guide play_pause ch_up ch_down 0-9 red... "
                "('down*3' repeats; a list runs in order). click/focus take an id from ui_tree, a visible text, or @focus. "
                "go opens a screen: home back player guide settings(page=general|playlists|link|epg|sport|appearance|playback|remote|parental|advanced|about|cache) "
                "search sport movies series recordings mylist history reminders multiview wizard welcome terms phone_setup folder remote(tv=) channel(ch=) schedule(ch=) vod(id=|name=). "
                "Touch (phones, tablets): tap / press (long press, ms) / swipe / fling / drag take a point: an element (id or text), 'x,y' px or '0.5,0.8' "
                "(fractions of the screen); swipe/fling/drag end at 'to' or go 'dir' (up down left right) by 'dist' (px or fraction, default 0.4) over ms; drag holds 'hold' ms first. "
                "launch=true starts the app (adb am start) first; stop_app=true force-stops the debug package.",
                obj({"key": d({"type": ["string", "array"]}, "key or list of keys"), "long": d(B, "hold the key / long click"), "click": S, "longclick": S, "focus": S,
                     "text": d(S, "typed into the focused input"), "go": S, "params": d(O, "route params"),
                     "tap": S, "press": S, "swipe": S, "fling": S, "drag": S, "to": S, "dir": S, "dist": {"type": "number"}, "ms": I, "hold": I,
                     "launch": B, "stop_app": B, "settle": d(B, "false: return at once")}), None)


def _act(dev, a):
    out = {}
    if a.get("stop_app"):
        out["stop_app"] = dev.force_stop()
    if a.get("launch"):
        out["launch"] = dev.launch()
    args = {k: v for k, v in a.items() if k not in ("device", "package", "launch", "stop_app")}
    if args:
        out.update(dev.call("act", args))
    return out


TOOLS["act"] = TOOLS["act"][:2] + (_act,)
TOOLS["play"] = ("Plays a channel (key, name or list number), a film (vod id or name) or a raw url, full screen by default; returns once loading started. "
                 "Then wait_for 'playing.state == READY'.", obj({"ch": S, "vod": S, "url": S, "engine": d(S, "exo|mpv for this play"), "full": B}), bridge("play"))
TOOLS["stop"] = ("Stops playback and leaves the full-screen player.", obj(), bridge("stop"))
TOOLS["wait_for"] = ("Waits (no sleeping in scripts) until an expression over state paths holds, e.g. \"playing.state == READY && playing.pos > 2000\". "
                     "Operators == != > >= < <= ~ (contains) !~ exists !exists, joined by && ||. Fails with the current values on timeout.",
                     obj({"expr": S, "timeout": d(I, "ms, default 10000")}, ["expr"]), bridge("wait"))
TOOLS["options_list"] = ("Every option of the app (inventory built from the code): rows [key, type, value, default, 'Section > Label' in Settings, allowed values|range, store]. "
                         "Filter with section, q (key/label text), scope (global|playlist|item), set=true (stored only).",
                         obj({"section": S, "q": S, "scope": S, "set": B, "labelled": B, "n": I}), bridge("options.list"))
TOOLS["options_get"] = ("Options by key or Prefs property: value, default, type, where in Settings, allowed values.", obj({"keys": d(A, "keys")}, ["keys"]), bridge("options.get"))
TOOLS["options_set"] = ("Sets options {key: value} (null = default), validated against type/values/range, applied live like Settings does "
                        "(lists reload, engine reset, UI rebuilt for layout/theme/language). Per-playlist keys take the real id: hours_3.",
                        obj({"values": O}, ["values"]), bridge("options.set"))
TOOLS["prefs_get"] = ("Raw prefs of a store (teluma default, teluma_custom for channel/group options): one key or a prefix; secrets masked unless reveal.",
                      obj({"key": S, "prefix": S, "store": S, "reveal": B}), bridge("pref.get"))
TOOLS["prefs_set"] = ("Sets raw prefs {key: value|null} (type kept from the stored value, or given: b i l f s set) and applies them live.",
                      obj({"values": O, "type": S, "store": S}, ["values"]), bridge("pref.set"))


@tool("playlists", "Playlist management. action: list | add (type m3u url|text, xtream url+user+pass, stalker url+user=MAC, jellyfin; name, epg, live, vod, limit, "
      "primary, sync, wait) | edit (id + name/url/user/pass/live/vod/epg/limit/prefs{hours,on_start,xt_format,cu_type...}) | remove (id) | "
      "select (primary, on[], off[], order[]) | channels (q, group, n, from) | groups | vod (q). Adds go straight to the database; use wizard to test the real wizard.",
      obj({"action": S, "id": S, "type": S, "name": S, "url": S, "text": d(S, "inline M3U"), "user": S, "pass": S, "epg": S, "live": B, "vod": B, "limit": I,
           "primary": {"type": ["boolean", "string"]}, "sync": B, "wait": B, "prefs": O, "on": A, "off": A, "order": A, "q": S, "group": S, "n": I, "from": I, "reveal": B}, ["action"]))
def _playlists(dev, a):
    cmd = {"list": "pl.list", "add": "pl.add", "edit": "pl.edit", "remove": "pl.remove", "select": "pl.select", "channels": "pl.channels",
           "groups": "pl.groups", "vod": "pl.vod"}.get(a.get("action"))
    if not cmd:
        raise teluma.BridgeError("bad_args", "action: list add edit remove select channels groups vod")
    return dev.call(cmd, {k: v for k, v in a.items() if k not in ("device", "package", "action")})


TOOLS["sync"] = ("Updates a playlist (and its guide) or only the guide (epgOnly), waiting for the result: ok, err, ms, channels/movies/series, guide channels.",
                 obj({"id": d(S, "playlist id or name (default current)"), "epg": B, "epgOnly": B, "all": B, "wait": B, "timeout": I}), bridge("sync"))


@tool("epg", "Guide. action: sources (id; add url | text inline XMLTV | remove | set[]) | programs (ch, from, to ms, hours) | "
      "match (how each channel finds its guide: manual|id|missing|none; q, status) | assign (ch, epg id; '' removes) | clear (id).",
      obj({"action": S, "id": S, "add": S, "text": S, "remove": S, "set": A, "ch": S, "from": I, "to": I, "hours": I, "epg": S, "q": S, "status": S, "n": I}, ["action"]))
def _epg(dev, a):
    cmd = {"sources": "epg.sources", "programs": "epg.programs", "match": "epg.match", "assign": "epg.assign", "clear": "epg.clear"}.get(a.get("action"))
    if not cmd:
        raise teluma.BridgeError("bad_args", "action: sources programs match assign clear")
    return dev.call(cmd, {k: v for k, v in a.items() if k not in ("device", "package", "action")})


TOOLS["form"] = ("The form on screen through the real UI (TV wizard, touch forms, settings panels): fields (id, label, kind text|check|radio|switch|action, value, err) "
                 "and buttons. set {id or label: value} fills fields as a user would, press clicks a button (Next, Suivant, Apply...); returns the next step.",
                 obj({"set": O, "press": S, "reveal": B}), bridge("form"))
TOOLS["wizard"] = ("Opens the add-playlist wizard if needed and works like form on it (step, fields, buttons).", obj({"set": O, "press": S, "open": B}), bridge("wizard"))
TOOLS["wizard_run"] = ("Fills the wizard from a list of steps [{set:{...}, press:'Next', expect:'text'}] through the real UI; stops at the first error.",
                       obj({"steps": A, "open": B}, ["steps"]), bridge("wizard.run"))
TOOLS["config_export"] = ("The whole app config as one JSON: prefs, channel/group options, playlists, set options (secrets masked unless reveal).", obj({"reveal": B}), bridge("config.export"))


@tool("config_apply", "Puts the app in a given state in one call: {reset, prefs:{}, custom:{}, options:{}, playlists:[playlist add args], sync}. "
      "fixture=<name> loads tools/teluma-mcp/fixtures/<name>.json (empty, m3u-small, xtream-mock, limit-1, epg-tz-dst, huge-list, two-devices-linked). "
      "reset is refused on the released package.", obj({"config": O, "fixture": S}))
def _config_apply(dev, a):
    cfg = a.get("config")
    if a.get("fixture"):
        cfg = load_fixture(a["fixture"], dev)
    if not cfg:
        raise teluma.BridgeError("bad_args", "config or fixture")
    return dev.call("config.apply", {"config": cfg})


def load_fixture(name, dev=None):
    p = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", name + ".json")
    if not os.path.isfile(p):
        raise teluma.BridgeError("not_found", f"no fixture {name}", "fixtures: " + ",".join(sorted(f[:-5] for f in os.listdir(os.path.dirname(p)))))
    with open(p) as h:
        cfg = json.load(h)
    # per-device parts (two-devices-linked): {"devices": {"tv": {...}, "tablet": {...}}}
    if dev is not None and "devices" in cfg:
        cfg = dict(cfg, **cfg["devices"].get(dev.name, {}))
        cfg.pop("devices", None)
    text = json.dumps(cfg)
    return json.loads(text.replace("${MOCK}", os.environ.get("TELUMA_MOCK", "http://127.0.0.1:8099")))


TOOLS["logs"] = ("The app's logs and the bridge's events after a cursor (0 = all kept), filtered: tags ('TelumaZap,TelumaLink,Teluma,ev.*'), level (V D I W E), grep (regex), n (last n). "
                 "Event tags: ev.play (state changes with ttff), ev.item, ev.screen, ev.sync, ev.syncResult, ev.crash. wait=ms long-polls for new ones.",
                 obj({"since": I, "tags": S, "level": S, "grep": S, "n": I, "wait": I}), bridge("logs"))
TOOLS["trace_start"] = ("Starts capturing a scenario (zap trace, link log, sync, bridge events).", obj({"tags": S}), bridge("trace.start"))
TOOLS["trace_stop"] = ("Stops the capture: the events and each channel change laid out as zaps [{what, marks: {event: ms}}].", obj(), bridge("trace.stop"))
TOOLS["net_log"] = ("Requests to servers (lists, guides, ExoPlayer/mpv streams, relays, recordings) with timings ms (dns, connect, tls, ttfb, total), status, bytes, "
                    "redirects, masked url, who asked (exo g<gate generation>, mpv <load>, thread); open = the provider connections open now; peakPerHost = the most open "
                    "at once per server since clear (a one-connection account must stay at 1). since=cursor for only newer ones.",
                    obj({"since": I, "n": I, "host": S, "open": B, "clear": B, "reveal": B}), bridge("net_log"))
TOOLS["diag"] = ("Debug diagnostics: StrictMode violations (grouped, with the app frame), main-thread stalls (ANR watchdog, with the main stack), crashes kept across "
                 "restarts, and the system's record of how the last processes ended (ANR, crash, low memory...). clear=true forgets them; strict=false turns StrictMode off.",
                 obj({"clear": B, "strict": B, "stacks": B}), bridge("diag"))
TOOLS["audit"] = ("Runs checks and returns findings {sev warn|info, msg, id}: focus (D-pad reachability, dead ends; walk=N presses real arrows), labels, overflow (cut texts), "
                  "jank (frames of the current screen), gate (connection limit invariant), threads (growth since baseline), memory.",
                  obj({"checks": d(S, "comma list, default all"), "walk": I, "reset": B, "warnOnly": B}), bridge("audit"))


@tool("screenshot", "A screenshot of the app's window (dialogs included), as an image: JPEG 480 px wide by default; video=true copies the video picture in.",
      obj({"w": I, "video": B, "png": B}))
def _shot(dev, a):
    data, ctype = dev.shot(int(a.get("w", 480)), bool(a.get("video")), bool(a.get("png")))
    return {"__image__": base64_of(data), "mime": ctype}


def base64_of(b):
    import base64
    return base64.b64encode(b).decode()


TOOLS["inspect"] = ("Developer depth: reads internals by path from a root (Repo, Prefs, Epg, App, Activity, Top, Engine, Playback, Watch, Link, Party, RelayHub, Gate) "
                    "e.g. 'Link.peers', 'Repo.groups.0'; no path lists roots and registered calls. call=<name> runs a registered debug call (args).",
                    obj({"path": S, "depth": I, "max": I, "call": S, "args": O, "reveal": B}), None)


def _inspect(dev, a):
    if a.get("call"):
        return dev.call("invoke", {"name": a["call"], "args": a.get("args") or {}})
    return dev.call("inspect", {k: v for k, v in a.items() if k in ("path", "depth", "max", "reveal")})


TOOLS["inspect"] = TOOLS["inspect"][:2] + (_inspect,)
TOOLS["query_db"] = ("Read-only SQL on the app's database (SELECT/PRAGMA/WITH/EXPLAIN), row limit n (default 50). schema=true lists tables, columns and counts.",
                     obj({"sql": S, "args": A, "n": I, "schema": B, "reveal": B}), None)
TOOLS["query_db"] = TOOLS["query_db"][:2] + (lambda dev, a: dev.call("db.schema") if a.get("schema") else dev.call("db.query", {k: v for k, v in a.items() if k in ("sql", "args", "n", "reveal")}),)
TOOLS["perf"] = ("Frames per screen (jank, worst ms), memory (heap, native, PSS, GC), threads; reset=true restarts the frame counts. "
                 "what=device gives model/API/display modes/HDR/network; what=codecs (filter) the decoders; what=threads the threads (stacks=true); what=crashes uncaught exceptions; "
                 "what=exo / mpv (get[], set{}) the player internals; what=files (path, read) the app's files.",
                 obj({"what": S, "reset": B, "codecs": S, "stacks": B, "grep": S, "get": A, "set": O, "path": S, "read": B}), None)


def _perf(dev, a):
    w = a.get("what", "perf")
    rest = {k: v for k, v in a.items() if k not in ("device", "package", "what")}
    if w == "codecs":
        return dev.call("device", {"codecs": a.get("codecs", "")})
    return dev.call({"perf": "perf", "device": "device", "threads": "threads", "crashes": "crashes", "exo": "exo", "mpv": "mpv", "files": "files"}.get(w, w), rest)


TOOLS["perf"] = TOOLS["perf"][:2] + (_perf,)


@tool("batch", "Several bridge commands in one round trip: cmds [{cmd, args}] (bridge command names: call 'help' via call). stop=true stops at the first failure.",
      obj({"cmds": A, "stop": B}, ["cmds"]))
def _batch(dev, a):
    return dev.call("batch", {"cmds": a["cmds"], "stop": bool(a.get("stop"))})


TOOLS["call"] = ("Any bridge command by name with its args (help lists them all with their args: call {cmd:'help'}; schema gives everything machine-readable). "
                 "Covers link.claim, link.release, link.group, party, fav, flag, groups.order, parental, backup.export/import, bridge.network, routes... "
                 "Linked-device rights (state link: rights.devices/pending/approvals, peers[].mineThere, prio): link.approve {id, preset:home|guest|custom | rights:{rm|tk|rl|pt|ad: allow|ask|refuse}}, "
                 "link.refuse {id}, link.rights {id, set}, link.revoke {id, forget?}, link.answer {req, answer: refuse|refuse_always|once|always}, "
                 "link.ask {id, right} (requester side, waits 30 s), link.priority {order:[ids|'me']}, link.take {id, pl?}, link.remote {id, key|text}, link.invite {id}, link.forget {id}, link.rename {id, name}, "
                 "link.cross {id, streams?} (who keeps its place when two claims/streams cross, by priority; nothing sent). "
                 "A device below the holder in the priorities only asks (pending[].yield: 'Let <device> take over?').",
                 obj({"cmd": S, "args": O}, ["cmd"]), lambda dev, a: dev.call(a["cmd"], a.get("args") or {}))


# ---------------------------------------------------------------- JSON-RPC over stdio

def result_content(res):
    if isinstance(res, dict) and "__image__" in res:
        return [{"type": "image", "data": res["__image__"], "mimeType": res["mime"]}]
    if isinstance(res, dict) and any(isinstance(v, dict) and "__image__" in v for v in res.values()):
        out = []
        for k, v in res.items():
            if isinstance(v, dict) and "__image__" in v:
                out += [{"type": "text", "text": k}, {"type": "image", "data": v["__image__"], "mimeType": v["mime"]}]
            else:
                out.append({"type": "text", "text": f"{k}: " + json.dumps(v, separators=(",", ":"), ensure_ascii=False)})
        return out
    return [{"type": "text", "text": json.dumps(res, separators=(",", ":"), ensure_ascii=False)}]


def call_tool(name, args):
    if name not in TOOLS:
        raise teluma.BridgeError("unknown_tool", name, "tools/list")
    _, _, fn = TOOLS[name]
    if name == "devices":
        return fn(None, args)
    return teluma.on_devices(args.get("device"), args.get("package"), lambda dev: fn(dev, args))


def handle(msg):
    """one JSON-RPC message -> its answer (None for notifications)"""
    mid, method, params = msg.get("id"), msg.get("method"), msg.get("params") or {}
    if mid is None:
        return None
    try:
        if method == "initialize":
            return {"jsonrpc": "2.0", "id": mid, "result": {
                "protocolVersion": params.get("protocolVersion", PROTOCOL), "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "teluma", "version": "1.0"},
                "instructions": "Drive and inspect Teluma debug builds on real devices (TV, tablet). Start with devices, then state / ui_tree; act returns what changed; "
                                "wait_for instead of sleeping; call {cmd:'help'} lists every bridge command."}}
        if method == "ping":
            return {"jsonrpc": "2.0", "id": mid, "result": {}}
        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": mid, "result": {"tools": [{"name": n, "description": t[0], "inputSchema": t[1]} for n, t in TOOLS.items()]}}
        if method == "tools/call":
            try:
                res = call_tool(params.get("name"), params.get("arguments") or {})
                return {"jsonrpc": "2.0", "id": mid, "result": {"content": result_content(res)}}
            except teluma.BridgeError as e:
                return {"jsonrpc": "2.0", "id": mid, "result": {"isError": True, "content": [{"type": "text", "text": json.dumps({"error": e.json()}, ensure_ascii=False)}]}}
            except Exception as e:  # a bug of ours: said as a tool error, the session goes on
                return {"jsonrpc": "2.0", "id": mid, "result": {"isError": True, "content": [{"type": "text", "text": json.dumps({"error": {"code": "internal", "message": repr(e), "trace": traceback.format_exc()[-600:]}})}]}}
        if method in ("resources/list", "prompts/list"):
            return {"jsonrpc": "2.0", "id": mid, "result": {method.split("/")[0]: []}}
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"no method {method}"}}
    except Exception as e:
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32603, "message": repr(e)}}


def serve(inp=sys.stdin, out=sys.stdout):
    for line in inp:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            out.write(json.dumps({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}}) + "\n")
            out.flush()
            continue
        msgs = msg if isinstance(msg, list) else [msg]
        answers = [a for a in (handle(m) for m in msgs) if a is not None]
        if answers:
            out.write(json.dumps(answers if isinstance(msg, list) else answers[0], ensure_ascii=False) + "\n")
            out.flush()


if __name__ == "__main__":
    serve()
