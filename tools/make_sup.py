#!/usr/bin/env python3
"""Text cues -> raw PGS (.sup) bitmap subtitles, so ffmpeg can turn them into DVB subtitles (bitmap to bitmap).

Usage: python3 -I make_sup.py OUT.sup WIDTH HEIGHT "TEXT {n}" SECONDS_PER_CUE COUNT
Cue n is shown from n * SECONDS_PER_CUE for SECONDS_PER_CUE - 0.5 s, "{n}" is replaced by its number.
Needs Pillow (PIL) for the text rendering.
"""
import struct, sys
from PIL import Image, ImageDraw, ImageFont


def font(size):
    for name in ("DejaVuSans-Bold.ttf", "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf", "/usr/share/fonts/noto/NotoSans-Bold.ttf"):
        try: return ImageFont.truetype(name, size)
        except OSError: pass
    return ImageFont.load_default()


def rle(pixels, w, h):
    """PGS run-length encoding of palette indexes, line by line."""
    out = bytearray()
    for y in range(h):
        row = pixels[y * w:(y + 1) * w]; x = 0
        while x < w:
            c = row[x]; n = 1
            while x + n < w and row[x + n] == c and n < 16383: n += 1
            if c == 0:
                out += bytes([0, n]) if n < 64 else bytes([0, 0x40 | (n >> 8), n & 0xFF])
            elif n < 3:
                out += bytes([c]) * n
            else:
                out += bytes([0, 0x80 | n, c]) if n < 64 else bytes([0, 0xC0 | (n >> 8), n & 0xFF, c])
            x += n
        out += b"\x00\x00"
    return bytes(out)


def seg(pts, kind, body):
    return b"PG" + struct.pack(">IIBH", pts, 0, kind, len(body)) + body


def display_set(pts, num, w, h, obj=None):
    """obj = (x, y, ow, oh, rle bytes) to show, None to clear the screen."""
    if obj is None:
        pcs = struct.pack(">HHBHBBBB", w, h, 0x10, num, 0x00, 0, 0, 0)
        wds = bytes([1]) + struct.pack(">BHHHH", 0, 0, 0, w, 1)
        return seg(pts, 0x16, pcs) + seg(pts, 0x17, wds) + seg(pts, 0x80, b"")
    x, y, ow, oh, data = obj
    pcs = struct.pack(">HHBHBBBB", w, h, 0x10, num, 0x80, 0, 0, 1) + struct.pack(">HBBHH", 0, 0, 0, x, y)
    wds = bytes([1]) + struct.pack(">BHHHH", 0, x, y, ow, oh)
    # palette: 0 transparent, 1 white, 2 black outline (Y Cr Cb A)
    pds = bytes([0, 0]) + bytes([0, 16, 128, 128, 0]) + bytes([1, 235, 128, 128, 255]) + bytes([2, 16, 128, 128, 255])
    ods_head = struct.pack(">HBB", 0, 0, 0xC0) + struct.pack(">I", len(data) + 4)[1:] + struct.pack(">HH", ow, oh)
    return seg(pts, 0x16, pcs) + seg(pts, 0x17, wds) + seg(pts, 0x14, pds) + seg(pts, 0x15, ods_head + data) + seg(pts, 0x80, b"")


def main():
    out, w, h, text, step, count = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4], float(sys.argv[5]), int(sys.argv[6])
    f = font(h // 18)
    buf = bytearray(); num = 0
    for n in range(count):
        t = text.replace("{n}", str(n + 1))
        box = f.getbbox(t)
        ow, oh = box[2] - box[0] + 12, box[3] - box[1] + 12
        im = Image.new("L", (ow, oh), 0)
        d = ImageDraw.Draw(im)
        d.text((6 - box[0], 6 - box[1]), t, font=f, fill=255, stroke_width=3, stroke_fill=128)
        px = [0 if v < 40 else (2 if v < 190 else 1) for v in im.get_flattened_data()]
        x, y = (w - ow) // 2, h - oh - h // 12
        start = int(n * step * 90000); end = int((n * step + step - 0.5) * 90000)
        buf += display_set(start, num, w, h, (x, y, ow, oh, rle(px, ow, oh))); num += 1
        buf += display_set(end, num, w, h); num += 1
    open(out, "wb").write(buf)


if __name__ == "__main__":
    main()
