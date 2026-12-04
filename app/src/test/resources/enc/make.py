#!/usr/bin/env python3
"""Regenerates the fixtures of EncodingTest (needs the brotli and zstd tools). Run from this directory.

The large input is not stored: EncodingTest rebuilds it with the same generator (big(), below) and compares."""
import subprocess, struct, hashlib

def lcg(seed):
    x = seed
    while True:
        x = (x * 1103515245 + 12345) & 0x7FFFFFFF
        yield x >> 16

def big(size=12 << 20):
    """12 MiB of guide-like text: programmes repeat from far back, so that matches reach across an 8 MiB window."""
    r = lcg(11)
    words = b"le la journal de vingt heures film serie meteo sport ete magazine enquete ecran nuit coeur documentaire ou ca".split()
    blocks = []
    for k in range(64):
        lines = []
        for i in range(40):
            t = b" ".join(words[next(r) % len(words)] for _ in range(2 + next(r) % 5))
            lines.append(b'<programme start="2026%04d%04d" channel="c%d"><title>%s</title><n>%d</n></programme>\n' % (k, i, next(r) % 300, t, next(r)))
        blocks.append(b"".join(lines))
    out = bytearray()
    while len(out) < size:
        out += blocks[next(r) % len(blocks)]
        out += b"%d\n" % next(r)
    return bytes(out[:size])

def run(args, data):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, check=True).stdout

small = open("../epg/sample.xml", "rb").read()
large = big()
print("large sha256", hashlib.sha256(large).hexdigest())

def put(name, data): open(name, "wb").write(data)

# Brotli
put("sample.br", run(["brotli", "-c", "-q", "6"], small))
put("large.br", run(["brotli", "-c", "-q", "9", "-w", "24"], large))
# Zstandard
put("sample.zst", run(["zstd", "-q", "-c", "-3"], small))
put("sample-19.zst", run(["zstd", "-q", "-c", "-19"], small))
put("large.zst", run(["zstd", "-q", "-c", "-19"], large))                 # window 8 MiB, content size known
put("large-nosize.zst", run(["zstd", "-q", "-c", "-6", "--no-content-size"], large))
put("sample-nocheck.zst", run(["zstd", "-q", "-c", "-3", "--no-check"], small))
put("sample-long.zst", run(["zstd", "-q", "-c", "-3", "--long=24", "--no-content-size"], small))  # a 16 MiB window
put("sample-toolong.zst", run(["zstd", "-q", "-c", "-3", "--long=27", "--no-content-size"], small))  # 128 MiB: refused
# raw blocks (noise) and RLE blocks (one byte repeated)
r = lcg(5)
noise = bytes(next(r) & 0xFF for _ in range(140_000))
put("noise.zst", run(["zstd", "-q", "-c", "-3"], noise))
put("runs.zst", run(["zstd", "-q", "-c", "-3"], b"A" * 400_000 + b"B" * 200_000))
# several frames, with a skippable one in between and an empty one at the end
skippable = struct.pack("<II", 0x184D2A53, 5) + b"hello"
put("multi.zst", run(["zstd", "-q", "-c", "-3"], small[:50000]) + skippable + run(["zstd", "-q", "-c", "-1"], small[50000:]) + run(["zstd", "-q", "-c"], b""))
