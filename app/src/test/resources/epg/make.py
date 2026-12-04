#!/usr/bin/env python3
"""Regenerates the fixtures of UnpackTest (needs xz and gzip). Run from this directory."""
import subprocess, zipfile, gzip, io

def lcg(seed):
    x = seed
    while True:
        x = (x * 1103515245 + 12345) & 0x7FFFFFFF
        yield x >> 16

# a small XMLTV guide: 40 channels, 600 programmes
r = lcg(7)
words = "le la journal de vingt heures film série météo sport été magazine enquête à l'écran nuit cœur documentaire où ça".split()
out = ['<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE tv SYSTEM "xmltv.dtd">\n<tv generator-info-name="teluma-test">\n']
for c in range(40):
    out.append(f'  <channel id="ch{c}.fr">\n    <display-name>Chaîne {c}</display-name>\n  </channel>\n')
for i in range(600):
    c = next(r) % 40
    h = i % 24
    title = " ".join(words[next(r) % len(words)] for _ in range(2 + next(r) % 4))
    desc = " ".join(words[next(r) % len(words)] for _ in range(8 + next(r) % 30))
    out.append(f'  <programme start="202612{1 + i // 24 % 28:02d}{h:02d}0000 +0100" stop="202612{1 + i // 24 % 28:02d}{h:02d}5500 +0100" channel="ch{c}.fr">\n'
               f'    <title lang="fr">{title}</title>\n    <desc lang="fr">{desc}</desc>\n  </programme>\n')
out.append('</tv>\n')
xml = "".join(out).encode()
open("sample.xml", "wb").write(xml)

def xz(name, data, *args):
    open(name, "wb").write(subprocess.run(["xz", "--format=xz", "-c", *args], input=data, stdout=subprocess.PIPE, check=True).stdout)

open("sample.xml.gz", "wb").write(gzip.compress(xml, 9, mtime=0))
def zipped(name, entries):
    with zipfile.ZipFile(name, "w", zipfile.ZIP_DEFLATED) as z:
        for n, d in entries:
            z.writestr(zipfile.ZipInfo(n, (2026, 12, 2, 0, 0, 0)), d, zipfile.ZIP_DEFLATED)
zipped("sample.zip", [("readme.txt", b"not the guide\n"), ("guide/", b""), ("guide/sample.XML", xml)])
zipped("sample-noxml.zip", [("guide", xml), ("other", b"no")])
zipped("sample-gz.zip", [("sample.xml.gz", gzip.compress(xml, 9, mtime=0))])

xz("sample.xz", xml)                                             # -6, CRC64
xz("sample-9e.xz", xml, "-9e")
xz("sample-crc32.xz", xml, "--check=crc32")
xz("sample-sha256.xz", xml, "--check=sha256")
xz("sample-none.xz", xml, "--check=none")
xz("sample-blocks.xz", xml, "--block-size=16KiB", "-T1")         # several blocks, no sizes in their headers
xz("sample-blocks-mt.xz", xml, "--block-size=16KiB", "-T2")      # several blocks with their sizes
xz("sample-dict4k.xz", xml, "--lzma2=preset=6,dict=4KiB")        # the window wraps many times
xz("sample-lc0.xz", xml, "--lzma2=preset=3,lc=0,lp=2,pb=0")
xz("sample-delta.xz", xml, "--delta=dist=3", "--lzma2=preset=6")
xz("sample-x86.xz", xml, "--x86", "--lzma2=preset=6")            # refused
half = len(xml) // 2
a = subprocess.run(["xz", "-c"], input=xml[:half], stdout=subprocess.PIPE, check=True).stdout
b = subprocess.run(["xz", "-c", "--check=crc32"], input=xml[half:], stdout=subprocess.PIPE, check=True).stdout
open("sample-concat.xz", "wb").write(a + b"\0" * 8 + b + b"\0" * 4)   # two streams and padding

# what does not compress: LZMA2 stores it (uncompressed chunks), the same bytes are rebuilt by the test
r = lcg(42)
noise = bytes(next(r) & 0xFF for _ in range(20000))
xz("noise.xz", noise + xml[:3000] + noise[:5000])
