#!/usr/bin/env python3
"""Generates the 16:9 Android TV / Fire TV launcher banner set with Pillow.

Outputs opaque 16:9 PNG banners matching LeanCast's current branding:
  - app/src/main/res/drawable-xhdpi/tv_banner.png   (320x180)
  - app/src/main/res/drawable-xxhdpi/tv_banner.png  (480x270)
  - app/src/main/res/drawable-xxxhdpi/tv_banner.png (640x360)

Regenerate: python3 tools/gen_banner.py
"""
from pathlib import Path
import math
import sys

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
FOREGROUND_PATH = RES / "mipmap-xxxhdpi/ic_launcher_foreground.png"

# Render at 2x xxxhdpi (1280x720) and downsample with LANCZOS for crisp edges.
CANVAS_W = 1280
CANVAS_H = 720

TARGETS = {
    "drawable-xhdpi": (320, 180),
    "drawable-xxhdpi": (480, 270),
    "drawable-xxxhdpi": (640, 360),
}

# Matches app/src/main/res/drawable/ic_launcher_background.xml (angle=315).
GRAD_START = (11, 17, 32)   # #0B1120 (top-left)
GRAD_MID = (17, 24, 39)     # #111827 (center)
GRAD_END = (30, 27, 75)     # #1E1B4B (bottom-right)
TEXT_COLOR = (241, 245, 249, 255)  # #F1F5F9

FONT_CANDIDATES = [
    ("/System/Library/Fonts/Avenir Next.ttc", 0),   # macOS: Avenir Next Bold
    ("/System/Library/Fonts/HelveticaNeue.ttc", 1), # macOS: Helvetica Neue Bold
    ("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 0),
    ("/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf", 0),
    ("/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf", 0),
]


def lerp_rgb(c0: tuple[int, int, int], c1: tuple[int, int, int], t: float) -> tuple[int, int, int]:
    return (
        int(round(c0[0] + (c1[0] - c0[0]) * t)),
        int(round(c0[1] + (c1[1] - c0[1]) * t)),
        int(round(c0[2] + (c1[2] - c0[2]) * t)),
    )


def make_background(width: int, height: int) -> Image.Image:
    """Create the diagonal gradient background (315 deg: top-left -> bottom-right)."""
    bg = Image.new("RGBA", (width, height))
    pixels = bg.load()
    denom = float((width - 1) + (height - 1))
    for y in range(height):
        for x in range(width):
            t = (x + y) / denom
            if t <= 0.5:
                r, g, b = lerp_rgb(GRAD_START, GRAD_MID, t * 2.0)
            else:
                r, g, b = lerp_rgb(GRAD_MID, GRAD_END, (t - 0.5) * 2.0)
            pixels[x, y] = (r, g, b, 255)
    return bg


def add_ambient_glow(
    img: Image.Image,
    cx: float,
    cy: float,
    radius: float,
    color: tuple[int, int, int],
    max_alpha: int,
) -> None:
    """Composite a subtle radial glow behind the brand mark."""
    glow = Image.new("RGBA", img.size, (0, 0, 0, 0))
    px = glow.load()
    x0 = max(0, int(cx - radius))
    x1 = min(img.width, int(cx + radius) + 1)
    y0 = max(0, int(cy - radius))
    y1 = min(img.height, int(cy + radius) + 1)
    r_sq = radius * radius
    for y in range(y0, y1):
        dy = y - cy
        dy_sq = dy * dy
        for x in range(x0, x1):
            dx = x - cx
            d_sq = dx * dx + dy_sq
            if d_sq < r_sq:
                falloff = 1.0 - math.sqrt(d_sq) / radius
                alpha = int(round(max_alpha * (falloff * falloff)))
                if alpha > 0:
                    px[x, y] = (color[0], color[1], color[2], alpha)
    img.alpha_composite(glow)


def load_bold_font(size: int) -> ImageFont.FreeTypeFont:
    for path, index in FONT_CANDIDATES:
        if Path(path).exists():
            font = ImageFont.truetype(path, size, index=index)
            return font
    raise RuntimeError("No bold sans-serif system font found for banner rendering")


def extract_mark(target_height: int) -> Image.Image:
    """Crop the launcher foreground around its non-transparent artwork with glow margin."""
    fg = Image.open(FOREGROUND_PATH).convert("RGBA")
    bbox = fg.getbbox()
    if bbox is None:
        raise RuntimeError(f"Empty foreground image: {FOREGROUND_PATH}")
    pad = 14
    crop_box = (
        max(0, bbox[0] - pad),
        max(0, bbox[1] - pad),
        min(fg.width, bbox[2] + pad),
        min(fg.height, bbox[3] + pad),
    )
    cropped = fg.crop(crop_box)
    scale = target_height / cropped.height
    target_width = int(round(cropped.width * scale))
    return cropped.resize((target_width, target_height), Image.Resampling.LANCZOS)


def render_master() -> Image.Image:
    canvas = make_background(CANVAS_W, CANVAS_H)

    mark = extract_mark(target_height=276)
    font = load_bold_font(size=132)
    text = "LeanCast"

    probe = ImageDraw.Draw(canvas)
    tb = probe.textbbox((0, 0), text, font=font)
    text_w = tb[2] - tb[0]
    text_h = tb[3] - tb[1]

    gap = 38
    total_w = mark.width + gap + text_w
    start_x = (CANVAS_W - total_w) // 2

    mark_x = start_x
    mark_y = (CANVAS_H - mark.height) // 2

    # Subtle radial glow behind the icon mark
    add_ambient_glow(
        canvas,
        cx=mark_x + mark.width * 0.48,
        cy=mark_y + mark.height * 0.52,
        radius=260.0,
        color=(56, 189, 248),  # sky-400 cyan glow
        max_alpha=38,
    )

    canvas.alpha_composite(mark, (mark_x, mark_y))

    # Align visual vertical center of the wordmark with the canvas center
    text_x = mark_x + mark.width + gap - tb[0]
    text_y = int(round((CANVAS_H - text_h) / 2.0 - tb[1]))

    draw = ImageDraw.Draw(canvas)
    draw.text((text_x, text_y), text, font=font, fill=TEXT_COLOR)

    return canvas.convert("RGB")


def main() -> int:
    master = render_master()
    for folder, size in TARGETS.items():
        out_dir = RES / folder
        out_dir.mkdir(parents=True, exist_ok=True)
        out_path = out_dir / "tv_banner.png"
        resized = master.resize(size, Image.Resampling.LANCZOS)
        resized.save(out_path, format="PNG", optimize=True)
        print(f"wrote {out_path.relative_to(ROOT)} ({size[0]}x{size[1]})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
