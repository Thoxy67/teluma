#!/usr/bin/env python3
"""A fake member of a Teluma watch party, over the same Nostr relays (testing without a second device).

  python3 tools/party_peer.py CODE guest [--ctl pause|play|seek:MS ...]
      joins the party CODE, prints what the host sends; each --ctl is sent 8 s apart once the host's item arrived.
  python3 tools/party_peer.py CODE host movie "NAME" YEAR [POS_MS] [--ctl pause|play|seek:MS ...]
      hosts: says the party watches that film, playing from POS_MS (default 0), and keeps its state; each --ctl is
      done by the host itself, 5 s apart, from 20 s on.

Needs cryptography and websockets (see link_peer.py, whose BIP-340 signing it uses).
"""
import asyncio, base64, hashlib, json, secrets, sys, time
import websockets
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
sys.path.insert(0, __import__("os").path.dirname(__file__))
from link_peer import sign, pubkey, compact, RELAYS, KIND

def derive(code):
    seed = hashlib.scrypt(code.encode(), salt=b"teluma-party-v1", n=1 << 14, r=8, p=1, dklen=32, maxmem=64 << 20)
    return hashlib.sha256(b"party-key" + seed).digest(), hashlib.sha256(b"party-tag" + seed).hexdigest()

class Member:
    def __init__(self, code, role):
        self.key, self.tag = derive(code)
        self.sk = secrets.token_bytes(32); self.pk = pubkey(self.sk).hex()
        self.id = secrets.token_hex(8); self.session = secrets.token_hex(4); self.n = 0
        self.role = role; self.socks = []; self.item = None
        self.playing = True; self.pos = 0; self.at = int(time.time() * 1000); self.seq = 1; self.started = time.time()

    async def send(self, body):
        self.n += 1
        body = {k: v for k, v in body.items() if k not in ("v", "from", "s", "n")}
        text = compact({"v": 1, "from": self.id, "s": self.session, "n": self.n, **body})
        nonce = secrets.token_bytes(12)
        content = base64.b64encode(nonce + AESGCM(self.key).encrypt(nonce, text.encode(), None)).decode()
        ts = int(time.time()); tags = [["d", self.tag]]
        eid = hashlib.sha256(compact([0, self.pk, ts, KIND, tags, content]).encode()).hexdigest()
        frame = compact(["EVENT", {"id": eid, "pubkey": self.pk, "created_at": ts, "kind": KIND, "tags": tags, "content": content, "sig": sign(self.sk, bytes.fromhex(eid)).hex()}])
        for ws in list(self.socks):
            try: await ws.send(frame)
            except Exception: pass

    def now_pos(self):
        return self.pos + (int(time.time() * 1000) - self.at if self.playing else 0)

    async def state(self):
        self.pos = self.now_pos(); self.at = int(time.time() * 1000)
        await self.send({"t": "state", "seq": self.seq, "playing": self.playing, "pos": self.pos, "at": self.at})

    async def relay(self, url):
        seen = set()
        while True:
            try:
                async with websockets.connect(url, open_timeout=10) as ws:
                    self.socks.append(ws)
                    await ws.send(compact(["REQ", "p", {"kinds": [KIND], "#d": [self.tag], "since": int(time.time())}]))
                    await self.send({"t": "hello", "name": "Ami (test)", "host": self.role == "host"})
                    async for frame in ws:
                        a = json.loads(frame)
                        if a[0] != "EVENT" or a[2]["id"] in seen or a[2]["pubkey"] == self.pk: continue
                        seen.add(a[2]["id"])
                        try:
                            raw = base64.b64decode(a[2]["content"])
                            m = json.loads(AESGCM(self.key).decrypt(raw[:12], raw[12:], None))
                        except Exception: continue
                        print(f"[{url.split('//')[1]}] {m}", flush=True)
                        if m.get("t") == "item" and self.role == "guest": self.item = m
                        if self.role == "host":
                            if m.get("t") == "hello" and self.item: await self.send(self.item); await self.state()
                            if m.get("t") == "ctl":
                                op = m.get("op")
                                self.pos = self.now_pos(); self.at = int(time.time() * 1000)
                                if op == "pause": self.playing = False
                                elif op == "play": self.playing = True
                                elif op == "seek": self.pos = m.get("pos", self.pos)
                                self.seq += 1; await self.state(); print(">>> applied", op, flush=True)
            except Exception as ex:
                print(f"[{url}] {ex!r}", flush=True)
            await asyncio.sleep(5)

    async def ticker(self, ctls):
        while True:
            await asyncio.sleep(5)
            await self.send({"t": "hello", "name": "Ami (test)", "host": self.role == "host"})
            if self.role == "host" and self.item:
                if ctls and time.time() - self.started > 20:
                    c = ctls.pop(0)
                    self.pos = self.now_pos(); self.at = int(time.time() * 1000)
                    if c == "pause": self.playing = False
                    elif c == "play": self.playing = True
                    elif c.startswith("seek:"): self.pos = int(c.split(":")[1])
                    self.seq += 1; print(">>> host does", c, flush=True)
                await self.state()
            if self.role == "guest" and self.item and ctls:
                await asyncio.sleep(3)
                c = ctls.pop(0)
                body = {"t": "ctl", "op": c.split(":")[0]}
                if c.startswith("seek:"): body["pos"] = int(c.split(":")[1])
                print(">>> sending", body, flush=True)
                await self.send(body)

async def main():
    code = "".join(c for c in sys.argv[1].upper() if c.isalnum()); role = sys.argv[2]
    m = Member(code, role)
    ctls = [sys.argv[i + 1] for i, a in enumerate(sys.argv) if a == "--ctl"]
    if role == "host":
        name, year = sys.argv[4], sys.argv[5]
        m.pos = int(sys.argv[6]) if len(sys.argv) > 6 and sys.argv[6].isdigit() else 0
        m.item = {"t": "item", "seq": 1, "k": "mv", "nm": name, "y": year, "title": name}
    await asyncio.gather(m.ticker(ctls), *(m.relay(u) for u in RELAYS))

if __name__ == "__main__":
    asyncio.run(main())
