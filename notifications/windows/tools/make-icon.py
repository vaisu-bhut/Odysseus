"""Draws icon-source.png (1024 x 1024): an inbox tray with an arrow, on a dark rounded square.
No libraries needed. Then run  npm run icons  to make every size Windows needs."""

import os
import struct
import zlib

SIZE = 1024
SS = 2  # 2 x 2 samples per pixel for smooth edges
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "icon-source.png")

PANEL = (23, 25, 28)
INK = (231, 230, 226)
ACCENT = (157, 180, 166)


def in_round_rect(x, y, x0, y0, x1, y1, r):
    if x < x0 or x > x1 or y < y0 or y > y1:
        return False
    cx = min(max(x, x0 + r), x1 - r)
    cy = min(max(y, y0 + r), y1 - r)
    return (x - cx) ** 2 + (y - cy) ** 2 <= r * r


def in_polygon(x, y, pts):
    inside = False
    j = len(pts) - 1
    for i in range(len(pts)):
        xi, yi = pts[i]
        xj, yj = pts[j]
        if (yi > y) != (yj > y) and x < (xj - xi) * (y - yi) / (yj - yi) + xi:
            inside = not inside
        j = i
    return inside


ARROW = [(512, 520), (382, 390), (452, 390), (452, 210), (572, 210), (572, 390), (642, 390)]


def color_at(x, y):
    if not in_round_rect(x, y, 0, 0, SIZE, SIZE, 230):
        return None
    if in_polygon(x, y, ARROW):
        return ACCENT
    # The tray: a light band with a slot cut into its top edge.
    if in_round_rect(x, y, 222, 560, 802, 810, 48) and not in_round_rect(x, y, 362, 520, 662, 652, 30):
        return INK
    return PANEL


rows = []
for py in range(SIZE):
    row = bytearray([0])  # PNG filter type 0
    for px in range(SIZE):
        acc = [0, 0, 0, 0]
        for sy in range(SS):
            for sx in range(SS):
                c = color_at(px + (sx + 0.5) / SS, py + (sy + 0.5) / SS)
                if c is not None:
                    acc[0] += c[0]
                    acc[1] += c[1]
                    acc[2] += c[2]
                    acc[3] += 255
        n = SS * SS
        covered = acc[3] // 255
        if covered:
            row += bytes([acc[0] // covered, acc[1] // covered, acc[2] // covered, acc[3] // n])
        else:
            row += b"\x00\x00\x00\x00"
    rows.append(bytes(row))


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)


png = b"\x89PNG\r\n\x1a\n"
png += chunk(b"IHDR", struct.pack(">IIBBBBB", SIZE, SIZE, 8, 6, 0, 0, 0))
png += chunk(b"IDAT", zlib.compress(b"".join(rows), 9))
png += chunk(b"IEND", b"")
with open(OUT, "wb") as f:
    f.write(png)
print("wrote", os.path.normpath(OUT))
