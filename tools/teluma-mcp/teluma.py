#!/usr/bin/env python3
"""Teluma bridge client: the library the CLI (scripts/teluma) and the MCP server (server.py) share.

Talks to the debug-only bridge inside a Teluma debug build (docs/bridge.md):
  - over adb: `adb forward tcp:N localabstract:teluma_bridge_<pkg>` (set up and reused automatically), no token;
  - over the network: http://<ip>:8765 with the token `bridge.network` gave;
  - without any port: `adb shell content call` (slower, used to start the app's process or when forwarding fails).
Python 3 standard library only.
"""
import base64
import concurrent.futures
import http.client
import json
import os
import shlex
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_PKG = os.environ.get("TELUMA_PKG", "com.thoxy.teluma.bridge")
REAL_PKG = "com.thoxy.teluma"
ACTIVITY = "com.thoxy.teluma.ui.MainActivity"
CACHE = os.path.join(os.environ.get("XDG_CACHE_HOME", os.path.expanduser("~/.cache")), "teluma-bridge.json")


class BridgeError(Exception):
    def __init__(self, code, message, hint=None, device=None):
        super().__init__(f"{code}: {message}" + (f" (hint: {hint})" if hint else ""))
        self.code, self.message, self.hint, self.device = code, message, hint, device

    def json(self):
        return {k: v for k, v in {"code": self.code, "message": self.message, "hint": self.hint, "device": self.device}.items() if v is not None}


def load_aliases():
    """devices.json (local, gitignored) or devices.example.json: {"tv": {"serial": ...}, "tablet": {...}}"""
    for name in ("devices.json", "devices.example.json"):
        p = os.environ.get("TELUMA_DEVICES") if name == "devices.json" and os.environ.get("TELUMA_DEVICES") else os.path.join(HERE, name)
        if os.path.isfile(p):
            with open(p) as h:
                return json.load(h).get("devices", {})
    return {}


def adb(serial, *args, timeout=30, check=True):
    cmd = ["adb"] + (["-s", serial] if serial else []) + list(args)
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise BridgeError("adb_failed", (r.stderr or r.stdout).strip()[:300] or f"adb exit {r.returncode}", "adb devices: is the device connected?")
    return r.stdout


def adb_devices():
    out = adb(None, "devices", "-l")
    res = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2:
            res.append({"serial": parts[0], "state": parts[1], **{k: v for k, v in (p.split(":", 1) for p in parts[2:] if ":" in p) if k in ("model", "product")}})
    return res


class Device:
    """One device and package. serial: adb; addr+token: network."""

    def __init__(self, serial=None, addr=None, token=None, package=None, name=None):
        self.serial, self.addr, self.token = serial, addr, token
        self.package = package or DEFAULT_PKG
        self.name = name or serial or addr
        self.port = None
        self.conn = None

    @classmethod
    def resolve(cls, spec=None, package=None):
        """'tv', 'tablet', a serial, 'ip:port' with TELUMA_TOKEN, or None (the only device adb sees)"""
        aliases = load_aliases()
        if spec and spec in aliases:
            a = aliases[spec]
            return cls(a.get("serial"), a.get("addr"), a.get("token") or os.environ.get("TELUMA_TOKEN"), package or a.get("package"), spec)
        if spec and spec.startswith("http"):
            return cls(addr=spec.split("://", 1)[1].rstrip("/"), token=os.environ.get("TELUMA_TOKEN"), package=package)
        if spec and os.environ.get("TELUMA_TOKEN") and spec.endswith(":8765"):
            return cls(addr=spec, token=os.environ.get("TELUMA_TOKEN"), package=package)
        if spec:
            return cls(serial=spec, package=package)
        devs = [d for d in adb_devices() if d["state"] == "device"]
        if len(devs) != 1:
            raise BridgeError("which_device", f"{len(devs)} devices attached: say which", "device: " + ", ".join(list(aliases) + [d["serial"] for d in devs]))
        return cls(serial=devs[0]["serial"], package=package)

    # ---- transport

    @property
    def socket_name(self):
        return "teluma_bridge_" + self.package

    def _cache(self):
        try:
            with open(CACHE) as h:
                return json.load(h)
        except Exception:
            return {}

    def _forward(self, fresh=False):
        key = f"{self.serial}|{self.package}"
        c = self._cache()
        if not fresh and key in c:
            return c[key]
        target = "localabstract:" + self.socket_name
        port = None
        for line in adb(self.serial, "forward", "--list").splitlines():
            p = line.split()
            if len(p) == 3 and p[0] == self.serial and p[2] == target:
                port = int(p[1].split(":")[1])
        if port is None:
            port = int(adb(self.serial, "forward", "tcp:0", target).strip())
        c[key] = port
        try:
            os.makedirs(os.path.dirname(CACHE), exist_ok=True)
            with open(CACHE, "w") as h:
                json.dump(c, h)
        except OSError:
            pass
        return port

    def _connect(self, fresh=False):
        if self.addr:
            host, _, port = self.addr.partition(":")
            return http.client.HTTPConnection(host, int(port or 8765), timeout=600)
        self.port = self._forward(fresh)
        return http.client.HTTPConnection("127.0.0.1", self.port, timeout=600)

    def _http(self, method, path, body=None):
        headers = {"Content-Type": "application/json"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        last = None
        for attempt in range(3):
            try:
                if self.conn is None:
                    self.conn = self._connect(fresh=attempt > 0)
                self.conn.request(method, path, body=body, headers=headers)
                r = self.conn.getresponse()
                data = r.read()
                if r.status == 401:
                    raise BridgeError("unauthorized", "the token was refused", "bridge.network over adb gives a new one")
                return r.status, r.getheader("Content-Type", ""), data
            except BridgeError:
                raise
            except (OSError, http.client.HTTPException) as e:
                last = e
                try:
                    self.conn.close()
                except Exception:
                    pass
                self.conn = None
                if self.addr:
                    time.sleep(0.2)
                    continue
                # nothing listens: the app's process is not running (a content call starts it) or the forward is stale
                if attempt == 0:
                    self.ensure_process()
        raise BridgeError("unreachable", f"bridge not reachable on {self.name} ({last})",
                          "is a debug build installed? (" + self.package + ") teluma launch; adb forward --list")

    def ensure_process(self):
        """starts the app's process (the bridge starts with it) through its provider; no window is opened"""
        if not self.serial:
            return
        out = adb(self.serial, "shell", "content", "call", "--uri", f"content://{self.package}.bridge", "--method", "rpc", "--arg", shlex.quote('{"cmd":"ping"}'), check=False)
        if "Could not find provider" in out or "Unknown authority" in out:
            raise BridgeError("not_installed", f"{self.package} has no bridge on {self.name}", "install a debug build: ./gradlew :app:assembleDebug -Pteluma.debugIdSuffix=.bridge")
        time.sleep(0.15)

    def call(self, cmd, args=None, raw=False):
        """one bridge command; returns its result (raises BridgeError on a failure)"""
        body = json.dumps({"cmd": cmd, "args": args or {}}, separators=(",", ":"))
        status, ctype, data = self._http("POST", "/rpc", body.encode())
        try:
            res = json.loads(data)
        except ValueError:
            raise BridgeError("bad_answer", data[:200].decode(errors="replace"))
        if raw:
            return res
        if not res.get("ok"):
            e = res.get("error", {})
            raise BridgeError(e.get("code", "error"), e.get("message", "?"), e.get("hint"), self.name)
        return res.get("r")

    def batch(self, cmds):
        status, _, data = self._http("POST", "/rpc", json.dumps(cmds).encode())
        return json.loads(data)

    def content_call(self, cmd, args=None):
        """the same command without any port (adb shell content call)"""
        arg = json.dumps({"cmd": cmd, "args": args or {}}, separators=(",", ":"))
        out = adb(self.serial, "shell", "content", "call", "--uri", f"content://{self.package}.bridge", "--method", "rpc", "--arg", shlex.quote(arg))
        s = out[out.find("r=") + 2:out.rfind("}]")]
        return json.loads(s)

    def shot(self, width=480, video=False, png=False):
        q = f"/shot.{'png' if png else 'jpg'}?w={width}" + ("&video=1" if video else "")
        status, ctype, data = self._http("GET", q)
        if status != 200:
            raise BridgeError("shot_failed", data[:200].decode(errors="replace"))
        return data, ctype

    # ---- host-side actions (what the app cannot do itself)

    def launch(self, wait=True):
        if not self.serial:
            raise BridgeError("adb_only", "launch needs adb")
        t0 = time.time()
        adb(self.serial, "shell", "am", "start", "-n", f"{self.package}/{ACTIVITY}")
        if wait:
            for _ in range(60):
                try:
                    st = self.call("state", {"fields": "screen.top,app.front"})
                    s = st["state"]
                    if s.get("screen.top") and s.get("app.front"):
                        break
                except BridgeError:
                    pass
                time.sleep(0.1)
        return {"launched": self.package, "ms": int((time.time() - t0) * 1000)}

    def force_stop(self):
        if self.package == REAL_PKG:
            raise BridgeError("refused", "never stops the released app")
        adb(self.serial, "shell", "am", "force-stop", self.package)
        try:
            os.remove(CACHE)
        except OSError:
            pass
        self.conn = None
        return {"stopped": self.package}


def devices_for(spec, package=None):
    """'tv,tablet' -> [Device, Device]; 'all' -> every alias"""
    if spec == "all":
        names = list(load_aliases())
    else:
        names = [s for s in (spec or "").split(",") if s] or [None]
    out = []
    for n in names:
        key = (n, package)
        if key not in _resolved:
            _resolved[key] = Device.resolve(n, package)
        out.append(_resolved[key])
    return out


# devices once resolved keep their connection (the MCP server calls many times in one process)
_resolved = {}


def on_devices(spec, package, fn):
    """runs fn(device) on each device (in parallel when several); one device: its result, several: {name: result}"""
    devs = devices_for(spec, package)
    if len(devs) == 1:
        return fn(devs[0])

    def one(d):
        try:
            return d.name, fn(d)
        except BridgeError as e:
            return d.name, {"error": e.json()}
    with concurrent.futures.ThreadPoolExecutor(len(devs)) as ex:
        return dict(ex.map(one, devs))


# ---------------------------------------------------------------- CLI

USAGE = """teluma [-d DEVICE[,DEVICE]] [-p PACKAGE] [-H] COMMAND [ARGS]

Devices: an alias of devices.json (tv, tablet, all), an adb serial, or ip:8765 with TELUMA_TOKEN set.
Package: the debug build to talk to (default com.thoxy.teluma.bridge, env TELUMA_PKG).
Output: compact JSON (-H: indented). Arguments: key=value (values parsed as JSON when they can be).

  devices                      what adb sees, and the aliases
  launch | stop-app            start the app's screen / force-stop the debug package
  state [FIELDS] [since=N]     state (fields: app,screen,playing,sync,playlists,epg,prefs,link,gate,party,perf,device,lists,bridge,all)
  tree [full=true] [grep=RE]   what is on screen (ids for click/focus)
  go ROUTE [k=v]               open a screen (routes: teluma call routes)
  key KEY...                   D-pad / media keys (down*3 repeats), then the changes
  click SEL | focus SEL | text STR | back
  play CH|url=..|vod=.. [engine=mpv]   stop
  wait 'EXPR' [timeout=MS]     e.g. wait 'playing.state == READY' timeout=5000
  pref get KEY | pref set KEY=VALUE...
  options [q=..] [section=..] | option KEY=VALUE...
  playlist list | playlist add url=..|text=@file.m3u [name=..] | playlist rm ID
  sync [id=..] [epgOnly=true]
  logs [-f] [tags=..] [level=W] [n=..]
  form [set={..}] [press=Next] | wizard ...
  audit [checks=focus,labels,overflow,jank,gate,threads,memory]
  trace start | trace stop
  shot [-o FILE] [w=480] [video=true]
  batch FILE.json              a list of {cmd, args}
  net on|off [minutes=30]      network mode (prints the token)
  call CMD [k=v ...]           any bridge command (teluma call help)
  content CMD [k=v ...]        the same through adb content call (no port)
"""


def parse_kv(items):
    out = {}
    for it in items:
        if "=" not in it:
            raise BridgeError("bad_args", f"'{it}' is not key=value")
        k, v = it.split("=", 1)
        if v.startswith("@") and os.path.isfile(v[1:]):
            with open(v[1:]) as h:
                v = h.read()
        else:
            try:
                v = json.loads(v)
            except ValueError:
                pass
        out[k] = v
    return out


def cli(argv):
    dev, pkg, human, out_file = None, None, False, None
    while argv and argv[0].startswith("-"):
        a = argv.pop(0)
        if a == "-d":
            dev = argv.pop(0)
        elif a == "-p":
            pkg = argv.pop(0)
        elif a == "-H":
            human = True
        elif a in ("-h", "--help"):
            print(USAGE)
            return 0
    if not argv:
        print(USAGE)
        return 2
    cmd, rest = argv[0], argv[1:]

    def emit(v):
        print(json.dumps(v, indent=1 if human else None, ensure_ascii=False, separators=None if human else (",", ":")))

    def run(fn):
        try:
            emit(on_devices(dev, pkg, fn))
            return 0
        except BridgeError as e:
            emit({"error": e.json()})
            return 1

    def call(c, a=None):
        return run(lambda d: d.call(c, a or {}))

    if cmd == "devices":
        emit({"adb": adb_devices(), "aliases": load_aliases()})
        return 0
    if cmd == "launch":
        return run(lambda d: d.launch())
    if cmd == "stop-app":
        return run(lambda d: d.force_stop())
    if cmd == "state":
        kv = parse_kv([x for x in rest if "=" in x])
        f = [x for x in rest if "=" not in x]
        if f:
            kv["fields"] = f[0]
        return call("state", kv)
    if cmd == "tree":
        return call("tree", parse_kv(rest))
    if cmd == "go":
        return call("act", {"go": rest[0], "params": parse_kv(rest[1:])})
    if cmd == "key":
        kv = parse_kv([x for x in rest if "=" in x])
        kv["key"] = [x for x in rest if "=" not in x]
        return call("act", kv)
    if cmd in ("click", "focus", "longclick"):
        return call("act", {cmd: rest[0], **parse_kv(rest[1:])})
    if cmd == "text":
        return call("act", {"text": " ".join(rest)})
    if cmd == "back":
        return call("act", {"key": ["back"]})
    if cmd == "play":
        kv = parse_kv([x for x in rest if "=" in x])
        pos = [x for x in rest if "=" not in x]
        if pos:
            kv["ch"] = pos[0]
        return call("play", kv)
    if cmd == "stop":
        return call("stop")
    if cmd == "wait":
        return call("wait", {"expr": rest[0], **parse_kv(rest[1:])})
    if cmd == "pref":
        if rest[0] == "get":
            return call("pref.get", {"key": rest[1]} if len(rest) > 1 and "=" not in rest[1] else parse_kv(rest[1:]))
        return call("pref.set", {"values": parse_kv(rest[1:])})
    if cmd == "options":
        return call("options.list", parse_kv(rest))
    if cmd == "option":
        return call("options.set", {"values": parse_kv(rest)})
    if cmd == "playlist":
        sub = {"list": "pl.list", "add": "pl.add", "rm": "pl.remove", "edit": "pl.edit", "select": "pl.select", "channels": "pl.channels"}[rest[0]]
        kv = parse_kv([x for x in rest[1:] if "=" in x])
        pos = [x for x in rest[1:] if "=" not in x]
        if pos:
            kv["id"] = pos[0]
        return call(sub, kv)
    if cmd == "sync":
        return call("sync", parse_kv(rest))
    if cmd == "logs":
        follow = "-f" in rest
        kv = parse_kv([x for x in rest if x != "-f"])
        if not follow:
            return call("logs", kv)
        d = devices_for(dev, pkg)[0]
        cur = kv.pop("since", 0)
        while True:
            try:
                r = d.call("logs", {**kv, "since": cur, "wait": 20000, "abs": True})
            except KeyboardInterrupt:
                return 0
            for e in r["events"]:
                print(time.strftime("%H:%M:%S", time.localtime(e["t"] / 1000)) + ".%03d" % (e["t"] % 1000), e.get("l", "I"), e["tag"], e.get("m", ""), json.dumps(e["d"]) if "d" in e else "", flush=True)
            cur = r["cursor"]
    if cmd in ("form", "wizard"):
        return call(cmd, parse_kv(rest))
    if cmd == "audit":
        return call("audit", parse_kv(rest))
    if cmd == "trace":
        return call("trace." + rest[0], parse_kv(rest[1:]))
    if cmd == "shot":
        if "-o" in rest:
            i = rest.index("-o")
            out_file = rest[i + 1]
            rest = rest[:i] + rest[i + 2:]
        kv = parse_kv(rest)

        def shot(d):
            data, ctype = d.shot(int(kv.get("w", 480)), bool(kv.get("video")), bool(kv.get("png")))
            name = out_file or f"teluma-{d.name.replace(':', '_')}-{int(time.time())}.{'png' if 'png' in ctype else 'jpg'}"
            if out_file and "," in (dev or ""):
                name = out_file.replace(".", f"-{d.name.replace(':', '_')}.", 1)
            with open(name, "wb") as h:
                h.write(data)
            return {"file": name, "bytes": len(data)}
        return run(shot)
    if cmd == "batch":
        with open(rest[0]) as h:
            cmds = json.load(h)
        return run(lambda d: d.batch(cmds))
    if cmd == "net":
        return call("bridge.network", {"on": rest[0] == "on", **parse_kv(rest[1:])})
    if cmd == "call":
        return call(rest[0], parse_kv(rest[1:]))
    if cmd == "content":
        return run(lambda d: d.content_call(rest[0], parse_kv(rest[1:])))
    return call(cmd, parse_kv(rest))


if __name__ == "__main__":
    sys.exit(cli(sys.argv[1:]))
