#!/usr/bin/env python3
"""Saves what Teluma reads of an Xtream Codes account, without the account, to study it offline.

  python3 tools/xtream_dump.py [OUT_DIR] [--vod] [--details N]
  tools/test_real_lists.sh             two lists or more, then Teluma's own parsers over them (RealListTest)

The server address, user name and password are asked on the terminal (the password is not echoed) or taken from
XTREAM_URL / XTREAM_USER / XTREAM_PASS. They are never written anywhere: every file is scrubbed of them (and of the
server's host name, its domain and IP addresses) before it is saved, and the account line (user_info: expiry,
connections...) is left out entirely, as are the direct addresses of the streams.

Each answer is asked for once: a file already in OUT_DIR is kept and not asked again (a run cut half-way goes on from
there, a complete folder asks the server for nothing). OUT_DIR (default ./xtream-dump) then holds, gzipped:
  live_categories.json  live_streams.json   the TV channels and their groups, as get_live_* answer them
  xmltv.xml             the full guide (xmltv.php), as Teluma imports it
  server.json           the server_info block only (time zone, protocol), the account removed
  vod_categories.json, vod_streams.json, series_categories.json, series.json   with --vod
  details.json          with --details N: the page of N films and N series and the guide of N channels, a second apart
and SCRUB.txt lists the replacements made. Check the files before sharing them: what the server writes in its own
channel names or programme texts is kept as it is.
"""
import getpass, gzip, ipaddress, json, os, re, sys, time, urllib.parse, urllib.request

UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"


def ask(env, prompt, secret=False):
    v = os.environ.get(env, "").strip()
    if v:
        return v
    return (getpass.getpass(prompt) if secret else input(prompt)).strip()


def fetch(url, timeout=120):
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept-Encoding": "gzip"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = r.read()
        if r.headers.get("Content-Encoding") == "gzip" or data[:2] == b"\x1f\x8b":
            data = gzip.decompress(data)
    return data


class Scrubber:
    """Replaces the account and the server in text: user, password, host, IP addresses, tokens in URLs."""

    def __init__(self, base, user, password):
        u = urllib.parse.urlsplit(base)
        self.host = u.hostname or ""
        self.pairs = []
        # longest first, so a password holding the user name is replaced whole
        for secret, mark in sorted([(password, "PASSWORD"), (user, "USERNAME")], key=lambda p: -len(p[0])):
            if secret:
                for form in {secret, urllib.parse.quote(secret, safe=""), urllib.parse.quote_plus(secret)}:
                    self.pairs.append((form, mark))
        self.counts = {}
        self.hosts = []
        self.add_host(self.host)
        self.ip = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
        # token=..., auth=..., key=... query values in addresses (catch-up or icon links of some panels)
        self.token = re.compile(r"(?i)([?&](?:token|auth|key|hash|sig|signature|password|username|user|pass)=)[^&\"'\s<]+")

    def add_host(self, host):
        """The server's name, and its domain: pictures and streams often come from another name of it."""
        host = (host or "").strip().lower()
        labels = host.split(".")
        names = [host]
        if len(labels) > 2 and not labels[-1].isdigit():
            # "tv.example.co.uk": three labels when the last two are only a country's suffix
            names.append(".".join(labels[-3:] if len(labels[-2]) <= 3 and len(labels[-1]) == 2 else labels[-2:]))
        for n in names:
            if len(n) >= 4 and n != "localhost" and n not in self.hosts:
                self.hosts.append(n)
        self.hosts.sort(key=len, reverse=True)

    def left(self, text):
        """What of the account is still in text (its kind, never the value)."""
        out = {mark for secret, mark in self.pairs if (secret in text if len(secret) >= 5 else re.search(r"[/=]" + re.escape(secret) + r"(?=[/&\"'\s<]|$)", text))}
        low = text.lower()
        return sorted(out | {"HOST" for h in self.hosts if h in low})

    def __call__(self, text):
        for h in self.hosts:
            text, n = re.subn(re.escape(h), "server.invalid", text, flags=re.I)
            if n:
                self.counts["HOST"] = self.counts.get("HOST", 0) + n
        for secret, mark in self.pairs:
            if len(secret) >= 5:
                n = text.count(secret)
                if n:
                    text = text.replace(secret, mark)
            else:
                # a short one would also hit ordinary words: only as a part of an address (/live/USER/PASS/, user=USER)
                text, n = re.subn(r"(?<=[/=])" + re.escape(secret) + r"(?=[/&\"'\s<]|$)", mark, text)
            if n:
                self.counts[mark] = self.counts.get(mark, 0) + n

        def ip(m):
            try:
                a = ipaddress.ip_address(m.group(0))
            except ValueError:
                return m.group(0)
            if a.is_private or a.is_loopback:
                return m.group(0)
            self.counts["IP"] = self.counts.get("IP", 0) + 1
            return "203.0.113.1"

        text = self.ip.sub(ip, text)
        text, n = self.token.subn(lambda m: m.group(1) + "REDACTED", text)
        if n:
            self.counts["TOKEN"] = self.counts.get("TOKEN", 0) + n
        return text


def bare(v):
    """Without the direct addresses of the streams: they hold an account, sometimes another one."""
    if isinstance(v, dict):
        return {k: "" if k == "direct_source" and x else bare(x) for k, x in v.items()}
    return [bare(x) for x in v] if isinstance(v, list) else v


def path_of(out, name):
    return os.path.join(out, name + ".gz")


def save(out, name, text, scrub):
    text = scrub(text)
    left = scrub.left(text)
    if left:
        sys.exit(f"STOP: {name} would still hold part of the account ({', '.join(left)}): not saved. Tell the developer.")
    part = path_of(out, name) + ".part"
    with gzip.open(part, "wt", encoding="utf-8") as f:
        f.write(text)
    os.replace(part, path_of(out, name))
    print(f"  {name}.gz  {len(text) // 1024} KB")


FILES = {"get_live_categories": "live_categories.json", "get_live_streams": "live_streams.json",
         "get_vod_categories": "vod_categories.json", "get_vod_streams": "vod_streams.json",
         "get_series_categories": "series_categories.json", "get_series": "series.json"}


def dump(out, vod, details):
    actions = list(FILES)[:6 if vod else 2]
    wanted = ["server.json"] + [FILES[a] for a in actions] + ["xmltv.xml"] + (["details.json"] if details else [])
    missing = [n for n in wanted if not os.path.isfile(path_of(out, n))]
    if not missing:
        print(f"{out}: already complete, nothing is asked of the server")
        return
    base = ask("XTREAM_URL", "Server address (http://host:port, or the whole get.php address): ").rstrip("/")
    if not re.match(r"(?i)^https?://", base):
        base = "http://" + base
    # the address of the M3U list holds everything
    u = urllib.parse.urlsplit(base)
    given = urllib.parse.parse_qs(u.query)
    base = f"{u.scheme}://{u.netloc}" + re.sub(r"/(get|player_api|xmltv)\.php$", "", u.path)
    user = given.get("username", [""])[0] or ask("XTREAM_USER", "User name: ")
    password = given.get("password", [""])[0] or ask("XTREAM_PASS", "Password (hidden): ", secret=True)
    if not (user and password):
        sys.exit("user name and password are needed")
    scrub = Scrubber(base, user, password)
    try:
        read(out, missing, actions, details, base, user, password, scrub)
    except SystemExit:
        raise
    except BaseException as e:
        # never a traceback: some errors quote the address, account included
        sys.exit(f"Stopped: {type(e).__name__}: {scrub(str(e))}\nWhat was saved is kept: run it again to go on from there.")


def read(out, missing, actions, details, base, user, password, scrub):
    os.makedirs(out, mode=0o700, exist_ok=True)
    q = urllib.parse.urlencode({"username": user, "password": password})
    api = f"{base}/player_api.php?{q}"

    def call(action=None, extra=""):
        t0 = time.time()
        data = fetch(api + (f"&action={action}{extra}" if action else ""), timeout=300)
        print(f"  {action or 'login'}: {len(data) // 1024} KB in {time.time() - t0:.1f} s")
        return bare(json.loads(data.decode("utf-8-sig", "replace")))

    print("Reading the account...")
    login = call()
    if not isinstance(login, dict) or (login.get("user_info") or {}).get("auth") in (0, "0"):
        sys.exit("the server refused the login")
    info = login.get("server_info") or {}
    # the other name the server gives itself
    scrub.add_host(urllib.parse.urlsplit("//" + re.sub(r"^\w+://", "", str(info.get("url") or ""))).hostname)
    if "server.json" in missing:
        keep = {k: info.get(k) for k in ("timezone", "server_protocol", "time_now", "timestamp_now") if k in info}
        save(out, "server.json", json.dumps(keep, ensure_ascii=False, indent=1), scrub)
    for a in actions:
        if FILES[a] in missing:
            save(out, FILES[a], json.dumps(call(a), ensure_ascii=False), scrub)

    if "details.json" in missing:
        def some(name, key, test=lambda x: True):
            if not os.path.isfile(path_of(out, name)):
                return []
            with gzip.open(path_of(out, name), "rt", encoding="utf-8") as f:
                l = json.load(f)
            l = [x[key] for x in l if isinstance(x, dict) and x.get(key) and test(x)] if isinstance(l, list) else []
            # spread over the whole list
            return [l[i * len(l) // details] for i in range(details)] if len(l) > details else l
        got = {"films": [], "series": [], "guides": []}
        for kind, ids, action, arg in (("films", some("vod_streams.json", "stream_id"), "get_vod_info", "vod_id"),
                                       ("series", some("series.json", "series_id"), "get_series_info", "series_id"),
                                       ("guides", some("live_streams.json", "stream_id", lambda x: x.get("epg_channel_id")), "get_simple_data_table", "stream_id")):
            for i in ids:
                time.sleep(1)
                try:
                    got[kind].append({"id": i, "answer": call(action, f"&{arg}={i}")})
                except Exception as e:
                    print(f"  {action}: {type(e).__name__}, left out")
        save(out, "details.json", json.dumps(got, ensure_ascii=False), scrub)

    if "xmltv.xml" in missing:
        print("Reading the guide (xmltv.php, can take a minute)...")
        t0 = time.time()
        xml = fetch(f"{base}/xmltv.php?{q}", timeout=600).decode("utf-8", "replace")
        print(f"  xmltv: {len(xml) // 1024} KB in {time.time() - t0:.1f} s")
        save(out, "xmltv.xml", xml, scrub)

    with open(os.path.join(out, "SCRUB.txt"), "w") as f:
        f.write("Replaced in every file:\n")
        for k, v in sorted(scrub.counts.items()):
            f.write(f"  {k}: {v}\n")
        f.write("The account block (user_info) and the direct addresses of the streams are not saved.\n")
    print(f"Done: {os.path.abspath(out)}  (replacements: {scrub.counts or 'none'})")


def main():
    args = sys.argv[1:]
    details = int(args.pop(args.index("--details") + 1)) if "--details" in args else 0
    names = [a for a in args if not a.startswith("--")]
    dump(names[0] if names else "xtream-dump", "--vod" in args, details)


if __name__ == "__main__":
    main()
