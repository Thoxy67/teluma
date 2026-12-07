#!/usr/bin/env python3
"""A fake Teluma device for testing the linked devices over the Internet (Nostr), without a second phone or TV.

Usage: python3 -I tools/link_peer.py GROUP_CODE [--hold PLAYLIST_TYPE PLAYLIST_URL PLAYLIST_USER CHANNEL_KEY TITLE]

It joins the group of GROUP_CODE (as shown in Settings > Linked devices), says every 20 s that it is online and,
with --hold, that it plays channel CHANNEL_KEY of that playlist's account (the account hash is computed as
Link.acct does). It prints every message of the group, and answers "take" (it lets its stream go) like the app.
Needs the Python packages cryptography and websockets.
"""
import asyncio, base64, hashlib, json, os, re, secrets, sys, time
import websockets
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

RELAYS = ["wss://relay.primal.net", "wss://nos.lol", "wss://relay.nostr.net"]
KIND = 21000

# ---- BIP-340 (secp256k1 Schnorr), plain Python
P = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F
N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
G = (0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798, 0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8)

def padd(a, b):
    if a is None: return b
    if b is None: return a
    if a[0] == b[0] and (a[1] + b[1]) % P == 0: return None
    if a == b: l = 3 * a[0] * a[0] * pow(2 * a[1], P - 2, P) % P
    else: l = (b[1] - a[1]) * pow(b[0] - a[0], P - 2, P) % P
    x = (l * l - a[0] - b[0]) % P
    return (x, (l * (a[0] - x) - a[1]) % P)

def pmul(p, k):
    r = None
    while k:
        if k & 1: r = padd(r, p)
        p = padd(p, p); k >>= 1
    return r

def tagged(tag, *parts):
    t = hashlib.sha256(tag.encode()).digest()
    return hashlib.sha256(t + t + b"".join(parts)).digest()

def b32(x): return x.to_bytes(32, "big")

def sign(sk: bytes, msg: bytes) -> bytes:
    d0 = int.from_bytes(sk, "big"); pt = pmul(G, d0)
    d = d0 if pt[1] % 2 == 0 else N - d0
    aux = secrets.token_bytes(32)
    t = bytes(a ^ b for a, b in zip(b32(d), tagged("BIP0340/aux", aux)))
    k0 = int.from_bytes(tagged("BIP0340/nonce", t, b32(pt[0]), msg), "big") % N
    r = pmul(G, k0); k = k0 if r[1] % 2 == 0 else N - k0
    e = int.from_bytes(tagged("BIP0340/challenge", b32(r[0]), b32(pt[0]), msg), "big") % N
    return b32(r[0]) + b32((k + e * d) % N)

def pubkey(sk): return b32(pmul(G, int.from_bytes(sk, "big"))[0])

# ---- the group
def derive(code):
    seed = hashlib.scrypt(code.encode(), salt=b"teluma-link-v1", n=1 << 14, r=8, p=1, dklen=32, maxmem=64 << 20)
    return hashlib.sha256(b"link-key" + seed).digest(), hashlib.sha256(b"link-tag" + seed).hexdigest()

def acct(typ, url, user):
    # Slots.account: the server and the login whatever the kind of playlist; without a login, the playlist's address
    u = url.strip()
    host = u.split("://", 1)[-1].split("/", 1)[0].split("?", 1)[0].rsplit("@", 1)[-1].lower()
    m = re.search(r"[?&]username=([^&#]+)", u)
    login = user.strip() or (m.group(1) if m else "")
    name = f"{host}|{login}" if login and host else f"{typ}|{u.rstrip('/').lower()}"
    return hashlib.sha256(name.encode()).hexdigest()[:20]

def compact(o): return json.dumps(o, separators=(",", ":"), ensure_ascii=False)

class Peer:
    def __init__(self, code, hold):
        self.key, self.tag = derive(code)
        self.sk = secrets.token_bytes(32); self.pk = pubkey(self.sk).hex()
        self.id = secrets.token_hex(8); self.session = secrets.token_hex(4); self.n = 0
        self.holds = [hold] if hold else []
        self.socks = []

    def event(self, text):
        nonce = secrets.token_bytes(12)
        content = base64.b64encode(nonce + AESGCM(self.key).encrypt(nonce, text.encode(), None)).decode()
        ts = int(time.time()); tags = [["d", self.tag]]
        eid = hashlib.sha256(compact([0, self.pk, ts, KIND, tags, content]).encode()).hexdigest()
        sig = sign(self.sk, bytes.fromhex(eid)).hex()
        return compact(["EVENT", {"id": eid, "pubkey": self.pk, "created_at": ts, "kind": KIND, "tags": tags, "content": content, "sig": sig}])

    async def send(self, body):
        self.n += 1
        m = {"v": 1, "from": self.id, "s": self.session, "n": self.n, "at": int(time.time() * 1000), **body}
        frame = self.event(compact(m))
        for ws in list(self.socks):
            try: await ws.send(frame)
            except Exception: pass

    async def status(self, ask=False):
        m = {"t": "st", "name": "PC de test", "lan": None, "holds": self.holds, "lim": [], "via": None, "tv": False}
        if ask: m["q"] = True
        await self.send(m)

    def open(self, content):
        raw = base64.b64decode(content)
        return AESGCM(self.key).decrypt(raw[:12], raw[12:], None).decode()

    async def relay(self, url):
        seen = set()
        while True:
            try:
                async with websockets.connect(url, open_timeout=10) as ws:
                    self.socks.append(ws)
                    await ws.send(compact(["REQ", "s" + secrets.token_hex(4), {"kinds": [KIND], "#d": [self.tag], "since": int(time.time()) - 30}]))
                    print(f"[{url}] connected", flush=True)
                    # everyone's status is asked for, as a device that has just come does
                    await self.status(ask=True)
                    async for frame in ws:
                        a = json.loads(frame)
                        if a[0] == "OK" and os.environ.get("LINK_PEER_ACKS"): print(f"[{url.split('//')[1]}] {a[0]} {a[2:]}", flush=True)
                        if a[0] != "EVENT": continue
                        e = a[2]
                        if e["pubkey"] == self.pk or e["id"] in seen: continue
                        seen.add(e["id"])
                        try: m = json.loads(self.open(e["content"]))
                        except Exception: continue
                        if m.get("to") not in (None, self.id): continue
                        print(f"[{url.split('//')[1]}] {m}", flush=True)
                        if m.get("t") == "st" and m.get("q"): await self.status()
                        if m.get("t") == "take":
                            had = any(h["a"] == m.get("a") for h in self.holds)
                            self.holds = [h for h in self.holds if h["a"] != m.get("a")]
                            await self.status()
                            await self.send({"t": "took", "to": m["from"], "rid": m.get("rid"), "ok": had})
                            if had: print(">>> stream let go (taken over)", flush=True)
            except Exception as ex:
                print(f"[{url}] {ex!r}", flush=True)
            finally:
                self.socks = [s for s in self.socks if not getattr(s, "closed", False)]
            await asyncio.sleep(5)

    async def ticker(self):
        while True:
            await asyncio.sleep(20)
            await self.status()

async def main():
    code = "".join(c for c in sys.argv[1].upper() if c.isalnum())
    hold = None
    if "--hold" in sys.argv:
        i = sys.argv.index("--hold")
        typ, url, user, ch, title = sys.argv[i + 1:i + 6]
        # a stream that plays (not a claim), in the place the app's player has, taken now
        hold = {"a": acct(typ, url, user), "c": ch, "ti": title, "k": "live", "i": "player", "ts": int(time.time() * 1000), "p": False}
    peer = Peer(code, hold)
    print("device id", peer.id, "holds", hold, flush=True)
    await asyncio.gather(peer.ticker(), *(peer.relay(u) for u in RELAYS))

if __name__ == "__main__":
    asyncio.run(main())
