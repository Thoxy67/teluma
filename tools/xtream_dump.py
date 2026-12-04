#!/usr/bin/env python3
"""Saves what Teluma reads of an Xtream Codes account, without the account, to study it offline.

  python3 tools/xtream_dump.py [OUT_DIR] [--vod]

The server address, user name and password are asked on the terminal (the password is not echoed) or taken from
XTREAM_URL / XTREAM_USER / XTREAM_PASS. They are never written anywhere: every file is scrubbed of them (and of the
server's host name and IP addresses) before it is saved, and the account line (user_info: expiry, connections...) is
left out entirely.

OUT_DIR (default ./xtream-dump) then holds, gzipped:
  live_categories.json  live_streams.json   the TV channels and their groups, as get_live_* answer them
  xmltv.xml             the full guide (xmltv.php), as Teluma imports it
  server.json           the server_info block only (time zone, protocol), the account removed
  vod_categories.json, vod_streams.json, series_categories.json, series.json   with --vod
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
        if self.host:
            self.pairs.append((self.host, "server.invalid"))
        self.counts = {}
        self.ip = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
        # token=..., auth=..., key=... query values in addresses (catch-up or icon links of some panels)
        self.token = re.compile(r"(?i)([?&](?:token|auth|key|hash|sig|signature|password|username|user|pass)=)[^&\"'\s<]+")

    def __call__(self, text):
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


def save(out, name, text):
    with gzip.open(os.path.join(out, name + ".gz"), "wt", encoding="utf-8") as f:
        f.write(text)
    print(f"  {name}.gz  {len(text) // 1024} KB")


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    vod = "--vod" in sys.argv
    out = args[0] if args else "xtream-dump"
    base = ask("XTREAM_URL", "Server address (http://host:port): ").rstrip("/")
    if not re.match(r"^https?://", base):
        base = "http://" + base
    user = ask("XTREAM_USER", "User name: ")
    password = ask("XTREAM_PASS", "Password (hidden): ", secret=True)
    if not (user and password):
        sys.exit("user name and password are needed")
    os.makedirs(out, exist_ok=True)
    scrub = Scrubber(base, user, password)
    q = urllib.parse.urlencode({"username": user, "password": password})
    api = f"{base}/player_api.php?{q}"

    def call(action=None):
        t0 = time.time()
        data = fetch(api + (f"&action={action}" if action else ""))
        print(f"  {action or 'login'}: {len(data) // 1024} KB in {time.time() - t0:.1f} s")
        return json.loads(data.decode("utf-8", "replace"))

    print("Reading the account...")
    login = call()
    if not isinstance(login, dict) or login.get("user_info", {}).get("auth") in (0, "0"):
        sys.exit("the server refused the login")
    info = login.get("server_info", {})
    keep = {k: info.get(k) for k in ("timezone", "server_protocol", "time_now", "timestamp_now") if k in info}
    save(out, "server.json", scrub(json.dumps(keep, ensure_ascii=False, indent=1)))

    actions = ["get_live_categories", "get_live_streams"]
    if vod:
        actions += ["get_vod_categories", "get_vod_streams", "get_series_categories", "get_series"]
    names = {"get_live_categories": "live_categories.json", "get_live_streams": "live_streams.json",
             "get_vod_categories": "vod_categories.json", "get_vod_streams": "vod_streams.json",
             "get_series_categories": "series_categories.json", "get_series": "series.json"}
    for a in actions:
        save(out, names[a], scrub(json.dumps(call(a), ensure_ascii=False)))

    print("Reading the guide (xmltv.php, can take a minute)...")
    t0 = time.time()
    xml = fetch(f"{base}/xmltv.php?{q}", timeout=600).decode("utf-8", "replace")
    print(f"  xmltv: {len(xml) // 1024} KB in {time.time() - t0:.1f} s")
    save(out, "xmltv.xml", scrub(xml))

    with open(os.path.join(out, "SCRUB.txt"), "w") as f:
        f.write("Replaced in every file:\n")
        for k, v in sorted(scrub.counts.items()):
            f.write(f"  {k}: {v}\n")
        f.write("The account block (user_info) is not saved.\n")
    print(f"Done: {os.path.abspath(out)}  (replacements: {scrub.counts or 'none'})")
    # a last check: nothing of the account is left in what was written
    for name in os.listdir(out):
        if name.endswith(".gz"):
            with gzip.open(os.path.join(out, name), "rt", encoding="utf-8") as f:
                body = f.read()
            for secret in (user, password, scrub.host):
                if secret and len(secret) >= 5 and secret in body:
                    sys.exit(f"STOP: {name} still holds part of the account; delete {out} and tell the developer")


if __name__ == "__main__":
    main()
