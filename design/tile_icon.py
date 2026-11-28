#!/usr/bin/env python3
"""磁贴图标预览工具。

图标本体是矢量：`app/src/main/res/drawable/ic_tile.xml` 与 `ic_tile_off.xml`，
XML 是唯一事实来源，改图形只改那两个文件。本脚本只做两件事：

  1. 把 VectorDrawable 的 pathData 抠出来，用 cairosvg 按真实设备像素渲染；
  2. 拼成「App 图标 / 运行 / 停止」的对比图，方便肉眼验收 24dp 下的辨识度。

彩虹桥（sfa）的结论：24dp 只留粗弧 + 核心块；位图缩放弧线会发虚，所以走矢量。
"""
import io
import re
import sys

import cairosvg
from PIL import Image, ImageDraw

RES = "/root/workspace/mcp-gateway/app/src/main/res"
DP = 3                      # 目标设备像素密度（一加15 约 450dpi）
TILE_DP = 48
ICON_DP = 24
Z = 3                       # 预览放大倍数


def render(xml_path, px=288):
    src = open(xml_path, encoding="utf-8").read()
    frame = re.search(r'pathData="(M7\.6[^"]+)"', src).group(1)
    sword = re.search(r'pathData="(M12,4\.4[^"]+)"', src).group(1)
    alpha = 0.62 if 'alpha="0.62"' in src else 1.0
    svg = (
        '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" '
        'viewBox="0 0 24 24">'
        f'<g opacity="{alpha}">'
        f'<path d="{frame}" fill="none" stroke="#fff" stroke-width="1.7" '
        'stroke-linejoin="round"/>'
        f'<path d="{sword}" fill="#fff"/></g></svg>'
    )
    png = cairosvg.svg2png(bytestring=svg.encode(), output_width=px, output_height=px)
    return Image.open(io.BytesIO(png)).convert("RGBA")


def card(icon, bg):
    tile = TILE_DP * DP
    c = Image.new("RGBA", (tile, tile), (0, 0, 0, 0))
    ImageDraw.Draw(c).rounded_rectangle(
        [0, 0, tile - 1, tile - 1], radius=tile // 4, fill=bg)
    n = ICON_DP * DP
    c.alpha_composite(icon.resize((n, n), Image.LANCZOS), ((tile - n) // 2, (tile - n) // 2))
    return c


def main():
    on = render(f"{RES}/drawable/ic_tile.xml")
    off = render(f"{RES}/drawable/ic_tile_off.xml")
    tile = TILE_DP * DP
    cells = [
        ("运行", card(on, (38, 44, 56, 255))),
        ("停止", card(off, (30, 32, 38, 255))),
        ("原图", on.resize((tile, tile), Image.LANCZOS)),
    ]
    app = Image.open(f"{RES}/mipmap-xxxhdpi/ic_launcher.png").convert("RGBA")

    pad, label = 18, 24
    w = pad + (len(cells) + 1) * (tile * Z + pad)
    h = pad + label + tile * Z + pad
    out = Image.new("RGBA", (w, h), (22, 24, 30, 255))
    d = ImageDraw.Draw(out)

    out.alpha_composite(app.resize((tile * Z, tile * Z), Image.LANCZOS), (pad, pad + label))
    d.text((pad + 3, pad + 5), "App 图标", fill=(228, 231, 238, 255))
    for i, (name, c) in enumerate(cells):
        x = pad + (i + 1) * (tile * Z + pad)
        out.alpha_composite(c.resize((tile * Z, tile * Z), Image.LANCZOS), (x, pad + label))
        d.text((x + 3, pad + 5), name, fill=(228, 231, 238, 255))

    dst = "/sdcard/Download/DSH-Go/tile-design-preview.png"
    out.save(dst)
    print(dst, out.size)


if __name__ == "__main__":
    sys.exit(main())
