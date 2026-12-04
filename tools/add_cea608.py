#!/usr/bin/env python3
"""Adds CEA-608 closed captions (CC1, pop-on) to a raw H.264 Annex B stream, in SEI user data (ATSC A/53 "GA94").

Usage: python3 -I add_cea608.py IN.h264 OUT.h264 FPS "TEXT {n}" SECONDS_PER_CUE COUNT
Expects one slice per picture (libx264 default) and no B-frames, so every VCL NAL unit is one frame in display order.
"""
import re, sys


def parity(b):
    return b | 0x80 if bin(b).count("1") % 2 == 0 else b


def pair(a, b):
    return (parity(a), parity(b))


RCL, ENM, EOC, EDM = (0x14, 0x20), (0x14, 0x2E), (0x14, 0x2F), (0x14, 0x2C)
PAC_ROW15 = (0x14, 0x70)  # row 15, indent 0, white


def caption(text):
    """Pairs that load [text] off screen then show it (control codes doubled, as broadcasters do)."""
    out = [RCL, RCL, ENM, ENM, PAC_ROW15, PAC_ROW15]
    chars = [ord(c) if 0x20 <= ord(c) < 0x7F else 0x20 for c in text]
    if len(chars) % 2: chars.append(0)
    out += [(chars[i], chars[i + 1]) for i in range(0, len(chars), 2)]
    out += [EOC, EOC]
    return [pair(a, b) if a or b else (0x80, 0x80) for a, b in out]


def sei(cc):
    """SEI NAL unit with one cc_data pair (or padding)."""
    a, b = cc
    payload = bytes([0xB5, 0x00, 0x31]) + b"GA94" + bytes([0x03, 0x40 | 1, 0xFF, 0xFC, a, b, 0xFF])
    rbsp = bytes([4, len(payload)]) + payload + b"\x80"
    out = bytearray(); zeros = 0
    for x in rbsp:  # emulation prevention
        if zeros >= 2 and x <= 3: out.append(3); zeros = 0
        out.append(x); zeros = zeros + 1 if x == 0 else 0
    return b"\x00\x00\x00\x01\x06" + bytes(out)


def main():
    src, dst, fps, text, step, count = sys.argv[1], sys.argv[2], float(sys.argv[3]), sys.argv[4], float(sys.argv[5]), int(sys.argv[6])
    data = open(src, "rb").read()
    starts = [m.start() for m in re.finditer(b"\x00\x00\x01", data)]
    nals = []
    for i, s in enumerate(starts):
        e = starts[i + 1] if i + 1 < len(starts) else len(data)
        while e > s and data[e - 1] == 0 and i + 1 < len(starts): e -= 1
        nals.append(data[s + 3:e])
    # frame -> pair to send
    plan = {}
    for n in range(count):
        f0 = int(n * step * fps)
        for k, p in enumerate(caption(text.replace("{n}", str(n + 1)))): plan[f0 + k] = p
        clear = int((n * step + step - 0.5) * fps)
        plan[clear] = pair(*EDM); plan[clear + 1] = pair(*EDM)
    out = bytearray(); frame = 0
    for nal in nals:
        if nal and nal[0] & 0x1F in (1, 5):
            out += sei(plan.get(frame, (0x80, 0x80))); frame += 1
        out += b"\x00\x00\x00\x01" + nal
    open(dst, "wb").write(out)
    print(f"{frame} frames, {count} captions")


if __name__ == "__main__":
    main()
