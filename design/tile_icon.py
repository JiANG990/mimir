#!/usr/bin/env python3
"""控制中心磁贴图标：复用手游骑士 App 图标的识别特征，按彩虹桥踩坑重绘为
单色 / 透明底 / 几何化简形，输出 drawable-nodpi 单张 144px。

彩虹桥教训（sfa 仓库）：
  080ff8f 彩色 30KB 细节图被系统着色成一坨 -> 单色+透明底，压到 ~1KB
  24ec3c5 24dp 下细节糊 -> 只留「粗弧 + 核心块」
  e7e48ac 位图缩放边缘发虚 -> 几何重绘
  998d14a 单色图分不出开关 -> 运行/停止两套
  d05c... drawable-nodpi 单张 144px，不做多密度
"""
import os
from PIL import Image, ImageDraw

OUT = "/root/workspace/mcp-gateway/app/src/main/res/drawable-nodpi"
BASE = 144       # 几何坐标系（24dp 的设计网格）
S = 288          # 交付像素：24dp 的 12 倍，任何密度下都够

SS = 8           # 超采样倍数，保证圆角干净
W, H = BASE * SS, BASE * SS


def sc(x, y):
    return (x * SS, y * SS)


def draw_glyph(color):
    """144 坐标系。彩虹桥 24ec3c5 的结论：24dp 只留「粗弧 + 核心块」。

    复用手游图标里最有辨识度的那一个特征——两侧上挑的角 + 圆头盔，
    其余（肩甲、护手、剑格的碎细节）全部砍掉，否则缩到 24dp 就是一团白。
    """
    img = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # 双角：从盔侧向上外张，根部与穹顶重叠，保证不悬空
    d.polygon([sc(x, y) for x, y in [
        (52, 96), (40, 52), (30, 34), (44, 20), (58, 40), (58, 86),
    ]], fill=color)
    d.polygon([sc(x, y) for x, y in [
        (92, 96), (104, 52), (114, 34), (100, 20), (86, 40), (86, 86),
    ]], fill=color)

    # 头盔穹顶 + 面甲，下沿收成尖，整体是一个粗壮的 V
    d.pieslice([x * SS for x in (44, 44, 100, 104)], 180, 360, fill=color)
    d.rectangle([x * SS for x in (52, 72, 92, 100)], fill=color)
    d.polygon([sc(x, y) for x, y in [(52, 96), (72, 118), (92, 96)]], fill=color)

    # 面甲开口：两条竖缝，抠出「目视前方」的感觉（透明，不是画黑）
    for x0, x1 in ((62, 70), (74, 82)):
        d.rectangle([x0 * SS, 74 * SS, x1 * SS, 94 * SS], fill=(0, 0, 0, 0))
    return img


def main():
    os.makedirs(OUT, exist_ok=True)
    white = (255, 255, 255, 255)
    dim = (255, 255, 255, 160)

    run = draw_glyph(white).resize((S, S), Image.LANCZOS)
    off = draw_glyph(dim).resize((S, S), Image.LANCZOS)

    run.save(os.path.join(OUT, "ic_tile.png"), optimize=True)
    off.save(os.path.join(OUT, "ic_tile_off.png"), optimize=True)

    # 自检：缩到 24dp 后是否还认得出（同时铺深底/浅底）
    for name, icon in (("on", run), ("off", off)):
        for label, bg in (("dark", (40, 40, 40, 255)), ("light", (235, 235, 235, 255))):
            base = Image.new("RGBA", (24, 24), bg)
            base.alpha_composite(icon.resize((24, 24), Image.LANCZOS))
            base.resize((24 * 8, 24 * 8), Image.NEAREST).save(f"/tmp/tile_{name}_{label}.png")

    for f in ("ic_tile.png", "ic_tile_off.png"):
        p = os.path.join(OUT, f)
        print(f, os.path.getsize(p), "bytes")


if __name__ == "__main__":
    main()
