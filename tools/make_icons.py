#!/usr/bin/env python3
"""从 1536x1536 源图生成 Android 启动图标资源（legacy + adaptive）。"""
import os
from PIL import Image

SRC = "/root/.dsh/attachments/v1/objects/1d/1d792c91c2ed62f92f9416557f1f0165e0f3821a9c7cb9351d67d13e66f2cc36"
RES = "/root/workspace/mcp-gateway/app/src/main/res"

# legacy: 48dp
LEGACY = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
# adaptive foreground: 108dp 画布，内容按 66dp 缩放居中
ADAPTIVE = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
BG = (255, 252, 243, 255)  # 新图标浅底，取自源图角落

src = Image.open(SRC).convert("RGBA")
side = min(src.size)
src = src.crop(((src.width - side) // 2, (src.height - side) // 2,
                (src.width + side) // 2, (src.height + side) // 2))

for d, px in LEGACY.items():
    d1 = os.path.join(RES, f"mipmap-{d}")
    os.makedirs(d1, exist_ok=True)
    src.resize((px, px), Image.LANCZOS).save(os.path.join(d1, "ic_launcher.png"))

for d, px in ADAPTIVE.items():
    d1 = os.path.join(RES, f"mipmap-{d}")
    os.makedirs(d1, exist_ok=True)
    canvas = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    inner = int(px * 66 / 108)
    art = src.resize((inner, inner), Image.LANCZOS)
    off = (px - inner) // 2
    canvas.alpha_composite(art, (off, off))
    canvas.save(os.path.join(d1, "ic_launcher_foreground.png"))

anydpi = os.path.join(RES, "mipmap-anydpi-v26")
os.makedirs(anydpi, exist_ok=True)
xml = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""
for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
    with open(os.path.join(anydpi, name), "w", encoding="utf-8") as f:
        f.write(xml)

colors = os.path.join(RES, "values", "colors.xml")
if not os.path.exists(colors):
    with open(colors, "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                '    <color name="ic_launcher_background">#17253A</color>\n</resources>\n')

print("ok")
