#!/usr/bin/env python3
"""生成双重曝光 App 图标（两个交叠的半透明圆环，象征双重曝光）。"""
import os, struct, zlib, math

_HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(_HERE, "..", "app", "src", "main", "res"))
SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def write_png(path, pixels, size):
    raw = bytearray()
    for y in range(size):
        raw.append(0)
        raw.extend(pixels[y * size * 4:(y + 1) * size * 4])

    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    png += chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def render(size, round_mask):
    px = bytearray(size * size * 4)
    cx = cy = size / 2.0
    r_out = size * 0.5
    # 圆环参数
    ring_r = size * 0.20
    ring_w = size * 0.075
    c1 = (size * 0.38, size * 0.50)
    c2 = (size * 0.62, size * 0.50)

    bg1 = (243, 122, 69)   # 暖橙
    bg2 = (74, 60, 160)    # 深紫蓝

    for y in range(size):
        for x in range(size):
            dx, dy = x + 0.5 - cx, y + 0.5 - cy
            dist = math.sqrt(dx * dx + dy * dy)
            if round_mask and dist > r_out - 0.5:
                idx = (y * size + x) * 4
                px[idx:idx + 4] = bytes([0, 0, 0, 0])
                continue

            # 对角渐变底
            t = (x + y) / (2.0 * size)
            r = int(bg1[0] * (1 - t) + bg2[0] * t)
            g = int(bg1[1] * (1 - t) + bg2[1] * t)
            b = int(bg1[2] * (1 - t) + bg2[2] * t)

            # 两个圆环，交叠处更亮（模拟双重曝光叠加）
            a_acc = 0.0
            for (ccx, ccy) in (c1, c2):
                d = math.sqrt((x + 0.5 - ccx) ** 2 + (y + 0.5 - ccy) ** 2)
                ring = 1.0 - min(1.0, abs(d - ring_r) / ring_w)
                if ring > 0:
                    a_acc = min(1.0, a_acc + ring * 0.85)

            # 屏幕混合：环是白色叠加
            if a_acc > 0:
                r = int(255 - (255 - r) * (1 - a_acc))
                g = int(255 - (255 - g) * (1 - a_acc))
                b = int(255 - (255 - b) * (1 - a_acc))

            idx = (y * size + x) * 4
            px[idx:idx + 4] = bytes([r, g, b, 255])
    return px


for dpi, size in SIZES.items():
    folder = os.path.join(ROOT, "mipmap-" + dpi)
    write_png(os.path.join(folder, "ic_launcher.png"), render(size, False), size)
    write_png(os.path.join(folder, "ic_launcher_round.png"), render(size, True), size)
    print("ok", dpi, size)
