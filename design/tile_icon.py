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
    """144 坐标系。一把竖立的剑，取自 App 图标里的那把。

    彩虹桥的教训是「24dp 只留粗弧 + 核心块」，剑天生就符合：没有细节，
    只有一条主轴和一根横挡，任何尺寸都不会糊。剑尖朝上（方向感明确），
    剑身做宽到 14，缩到 72px 仍有 7px，不会断线。
    """
    img = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # 剑尖：三角收锋，顶部略钝一点，避免缩小时被削平
    d.polygon([sc(x, y) for x, y in [
        (66, 34), (72, 12), (78, 34),
    ]], fill=color)

    # 剑身
    d.rectangle([x * SS for x in (66, 30, 84, 96)], fill=color)

    # 剑格：横档，略向上翘
    d.polygon([sc(x, y) for x, y in [
        (36, 104), (40, 94), (108, 94), (112, 104), (108, 110), (40, 110),
    ]], fill=color)

    # 剑柄
    d.rectangle([x * SS for x in (67, 110, 85, 128)], fill=color)

    # 剑首
    d.ellipse([x * SS for x in (64, 126, 88, 144)], fill=color)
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
