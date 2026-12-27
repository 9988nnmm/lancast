#!/usr/bin/env python3
"""检查截图是否“黑屏/几乎无内容”（纯标准库 PNG 解码，不依赖 Pillow）。

用法: python3 scripts/check_screenshot.py SHOT.png [--min-bright 0.02]
退出码 0 = 通过，1 = 过暗/格式错误。用于 CI 中验证 App 启动后确实绘制了首屏。
"""
from __future__ import annotations

import argparse
import struct
import sys
import zlib
from typing import Tuple


class PngError(Exception):
    pass


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def decode_png_rgb(path: str) -> Tuple[int, int, int, bytearray]:
    """解码 8-bit 非隔行 PNG（灰度/RGB/灰度+alpha/RGBA），返回 (w,h,channels,rgb_bytes)。"""
    with open(path, "rb") as f:
        blob = f.read()
    if blob[:8] != b"\x89PNG\r\n\x1a\n":
        raise PngError("not a PNG")
    pos = 8
    width = height = bit_depth = color_type = interlace = 0
    idat = bytearray()
    while pos + 8 <= len(blob):
        length, ctype = struct.unpack(">I4s", blob[pos:pos + 8])
        pos += 8
        data = blob[pos:pos + length]
        pos += length + 4  # skip CRC
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(">IIBBBBB", data)
            if comp != 0 or filt != 0:
                raise PngError("unsupported compression/filter method")
        elif ctype == b"IDAT":
            idat.extend(data)
        elif ctype == b"IEND":
            break
    if width <= 0 or height <= 0:
        raise PngError("missing IHDR")
    if bit_depth != 8 or interlace != 0:
        raise PngError(f"unsupported PNG bit_depth={bit_depth} interlace={interlace}")
    channels_map = {0: 1, 2: 3, 4: 2, 6: 4}
    if color_type not in channels_map:
        raise PngError(f"unsupported PNG color_type={color_type} (indexed palette not supported)")
    channels = channels_map[color_type]
    stride = width * channels
    raw = zlib.decompress(bytes(idat))
    if len(raw) < (stride + 1) * height:
        raise PngError("truncated PNG data")
    rows = bytearray(height * stride)
    prev = bytearray(stride)
    off = 0
    for y in range(height):
        ftype = raw[off]
        off += 1
        line = bytearray(raw[off:off + stride])
        off += stride
        if ftype == 1:  # Sub
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif ftype == 2:  # Up
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif ftype == 3:  # Average
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif ftype == 4:  # Paeth
            for i in range(stride):
                left = line[i - channels] if i >= channels else 0
                up = prev[i]
                upleft = prev[i - channels] if i >= channels else 0
                line[i] = (line[i] + _paeth(left, up, upleft)) & 0xFF
        elif ftype != 0:
            raise PngError(f"unknown PNG filter {ftype}")
        rows[y * stride:(y + 1) * stride] = line
        prev = line

    # 统一转换成 RGB（丢弃 alpha；截图一般为不透明）。
    if channels == 3:
        rgb = bytearray(rows)
    else:
        rgb = bytearray(width * height * 3)
        o = 0
        i = 0
        if channels == 1:
            for _ in range(width * height):
                v = rows[i]; i += 1
                rgb[o] = rgb[o + 1] = rgb[o + 2] = v; o += 3
        elif channels == 2:
            for _ in range(width * height):
                v = rows[i]; i += 2
                rgb[o] = rgb[o + 1] = rgb[o + 2] = v; o += 3
        else:
            for _ in range(width * height):
                rgb[o:o + 3] = rows[i:i + 3]; i += 4; o += 3
    return width, height, channels, rgb


def stats(path: str) -> dict:
    w, h, _ch, rgb = decode_png_rgb(path)
    n = w * h
    bright = 0
    lum_sum = 0.0
    # 抽样以控制大图耗时；每 3 个像素取 1 个
    step = 3
    count = 0
    for i in range(0, n, step):
        p = i * 3
        r, g, b = rgb[p], rgb[p + 1], rgb[p + 2]
        lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
        lum_sum += lum
        count += 1
        if lum >= 40.0:
            bright += 1
    return {"width": w, "height": h, "bright_ratio": bright / count, "mean_luma": lum_sum / count}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("image")
    ap.add_argument("--min-bright", type=float, default=0.02, help="亮像素比例下限（默认 2%%）")
    ap.add_argument("--min-luma", type=float, default=0.0, help="平均亮度下限（默认不检查）")
    args = ap.parse_args()
    try:
        s = stats(args.image)
    except (OSError, PngError, zlib.error) as e:
        print(f"SCREENSHOT CHECK FAIL: {e}")
        return 1
    ok = s["bright_ratio"] >= args.min_bright and s["mean_luma"] >= args.min_luma
    print(f"SCREENSHOT CHECK {'PASS' if ok else 'FAIL'}: {args.image} "
          f"{s['width']}x{s['height']} bright_ratio={s['bright_ratio']:.4f} "
          f"mean_luma={s['mean_luma']:.2f} (required bright>={args.min_bright:.2%})")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
