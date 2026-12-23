# -*- coding: utf-8 -*-
"""用 Pillow 从 design/icon-v6-512.png 生成 Android 启动图标（需 pillow）。

输出到 app/src/main/res/：
  mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png           传统图标（48/72/96/144/192）
  mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher_foreground.png 自适应图标前景（108dp 画布：108/162/216/324/432）
自适应图标背景由 res/values/colors.xml 的 ic_launcher_background = #FFFFFF 提供，
前景把原图近白底统一成纯白，与背景无缝衔接；星芒主体位于 66dp 安全区内。
"""
import os

from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "design", "icon-v6-512.png")
RES = os.path.join(ROOT, "app", "src", "main", "res")

DENSITIES = {
    "mdpi": 1.0,
    "hdpi": 1.5,
    "xhdpi": 2.0,
    "xxhdpi": 3.0,
    "xxxhdpi": 4.0,
}
LEGACY_DP = 48
FOREGROUND_DP = 108
WHITE_CUTOFF = 236  # 三个通道都 >= 236 视为背景白，统一成纯白 (255,255,255)


def build_foreground(src: Image.Image, canvas: int = 432, content_ratio: float = 0.90) -> Image.Image:
    """108dp 满版画布（432px 基准）：原图铺平到纯白底，近白背景改成纯白，露出一致的 #FFFFFF。
    星芒主体缩到画布的 90% 居中，四尖落在 66dp 安全区内，圆形/圆角方形裁切都不切边。"""
    rgba = src.convert("RGBA")
    base = Image.new("RGBA", rgba.size, (255, 255, 255, 255))
    flat = Image.alpha_composite(base, rgba).convert("RGB")
    px = flat.load()
    w, h = flat.size
    for y in range(h):
        for x in range(w):
            r, g, b = px[x, y]
            if r >= WHITE_CUTOFF and g >= WHITE_CUTOFF and b >= WHITE_CUTOFF:
                px[x, y] = (255, 255, 255)
    inner = int(round(canvas * content_ratio))
    out = Image.new("RGB", (canvas, canvas), (255, 255, 255))
    out.paste(flat.resize((inner, inner), Image.LANCZOS), ((canvas - inner) // 2, (canvas - inner) // 2))
    return out


def main():
    src = Image.open(SRC)
    fg = build_foreground(src)

    for name, scale in DENSITIES.items():
        out_dir = os.path.join(RES, "mipmap-" + name)
        os.makedirs(out_dir, exist_ok=True)

        size = int(round(LEGACY_DP * scale))
        icon = src.convert("RGBA").resize((size, size), Image.LANCZOS)
        icon.save(os.path.join(out_dir, "ic_launcher.png"), "PNG", optimize=True)

        fg_size = int(round(FOREGROUND_DP * scale))
        foreground = fg.resize((fg_size, fg_size), Image.LANCZOS)
        foreground.save(os.path.join(out_dir, "ic_launcher_foreground.png"), "PNG", optimize=True)

        print("mipmap-%-7s ic_launcher %3dpx  foreground %3dpx" % (name, size, fg_size))


if __name__ == "__main__":
    main()
