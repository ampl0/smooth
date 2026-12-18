#!/usr/bin/env python3
"""Generate Play-style promo cards from raw guest captures (docs/screenshots/raw-*.jpg).

Layout mirrors the CleanVoice promos: teal gradient, kicker pill, headline,
subcopy, phone frame with soft shadow, footer stat pill. Requires Pillow and
the raw captures (re-capture per docs/AI-REPRODUCE-GUIDE.md).
"""
import os
from PIL import Image, ImageDraw, ImageFont, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RAW = os.path.join(ROOT, "docs", "screenshots")
OUT = os.path.join(ROOT, "docs", "promo")
os.makedirs(OUT, exist_ok=True)

FONT_R = "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf"
FONT_B = "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf"


def vertical_gradient(w, h, top, bottom):
    img = Image.new("RGB", (w, h))
    px = img.load()
    for y in range(h):
        t = y / max(1, h - 1)
        c = tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3))
        for x in range(0, w, 8):
            for dx in range(min(8, w - x)):
                px[x + dx, y] = c
    return img


def rr(draw, box, radius, fill):
    draw.rounded_rectangle(box, radius=radius, fill=fill)


def make_promo(raw_name, out_name, kicker, headline_lines, subcopy, footer):
    raw = Image.open(os.path.join(RAW, raw_name)).convert("RGB")
    W, H = 720, 1280
    canvas = vertical_gradient(W, H, (17, 152, 184), (8, 63, 82)).convert("RGBA")

    # phone frame shadow
    shadow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    sd.rounded_rectangle([150, 420, 570, 1140], radius=44, fill=(0, 0, 0, 110))
    shadow = shadow.filter(ImageFilter.GaussianBlur(18))
    canvas.alpha_composite(shadow)

    d = ImageDraw.Draw(canvas)
    # kicker pill
    f_k = ImageFont.truetype(FONT_B, 21)
    kw = d.textlength(kicker, font=f_k) + 36
    rr(d, [(W - kw) / 2, 56, (W + kw) / 2, 56 + 44], 22, (255, 255, 255, 46))
    d.text(((W - kw) / 2 + 18, 64), kicker, font=f_k, fill=(191, 233, 245, 255))

    # headline
    f_h = ImageFont.truetype(FONT_B, 52)
    y = 128
    for line in headline_lines:
        w = d.textlength(line, font=f_h)
        d.text(((W - w) / 2, y), line, font=f_h, fill=(255, 255, 255, 255))
        y += 62

    f_s = ImageFont.truetype(FONT_R, 27)
    y += 2
    for line in subcopy:
        w = d.textlength(line, font=f_s)
        d.text(((W - w) / 2, y), line, font=f_s, fill=(215, 240, 247, 255))
        y += 36

    # phone with screenshot
    phone = Image.new("RGBA", (396, 696), (255, 255, 255, 255))
    pd = ImageDraw.Draw(phone)
    pd.rounded_rectangle([0, 0, 395, 695], radius=44, outline=(255, 255, 255, 255), width=6)
    shot = raw.copy()
    # fit into 372x660 interior
    shot.thumbnail((372, 660))
    mask = Image.new("L", shot.size, 0)
    md = ImageDraw.Draw(mask)
    md.rounded_rectangle([0, 0, shot.width - 1, shot.height - 1], radius=30, fill=255)
    canvas.paste(shot, (174, 432), mask)

    # footer pill
    f_f = ImageFont.truetype(FONT_B, 26)
    fw = d.textlength(footer, font=f_f) + 44
    rr(d, [(W - fw) / 2, 1170, (W + fw) / 2, 1170 + 56], 28, (255, 255, 255, 255))
    d.text(((W - fw) / 2 + 22, 1184), footer, font=f_f, fill=(8, 63, 82, 255))

    out = os.path.join(OUT, out_name)
    canvas.convert("RGB").save(out, quality=86)
    print("wrote", out, os.path.getsize(out), "bytes")


def make_social():
    raw = Image.open(os.path.join(RAW, "raw-home.jpg")).convert("RGB")
    W, H = 1200, 630
    canvas = vertical_gradient(W, H, (17, 152, 184), (8, 63, 82)).convert("RGBA")
    d = ImageDraw.Draw(canvas)
    f_t = ImageFont.truetype(FONT_B, 84)
    d.text((70, 150), "Smooth", font=f_t, fill=(255, 255, 255, 255))
    f_s = ImageFont.truetype(FONT_R, 34)
    d.text((72, 256), "Big downloads, half the size.", font=f_s, fill=(215, 240, 247, 255))
    d.text((72, 304), "Background video shrinker for Android.", font=f_s, fill=(215, 240, 247, 255))
    f_p = ImageFont.truetype(FONT_B, 26)
    pill = "OFFLINE · NO ACCOUNT · REPLACES ORIGINALS"
    pw = d.textlength(pill, font=f_p) + 40
    rr(d, [70, 380, 70 + pw, 380 + 52], 26, (255, 255, 255, 255))
    d.text((90, 393), pill, font=f_p, fill=(8, 63, 82, 255))
    shot = raw.copy()
    shot.thumbnail((330, 560))
    mask = Image.new("L", shot.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, shot.width - 1, shot.height - 1], radius=28, fill=255)
    canvas.paste(shot, (800, 40), mask)
    out = os.path.join(ROOT, "docs", "social-preview.jpg")
    canvas.convert("RGB").convert("RGB").save(out, quality=86)
    print("wrote", out, os.path.getsize(out), "bytes")


if __name__ == "__main__":
    make_promo("raw-home.jpg", "promo-1-home.jpg",
               "SMOOTH · BACKGROUND VIDEO SHRINKER",
               ["Big downloads,", "half the size"],
               ["Large videos shrink in place,", "in the background."],
               "Demo clip: 5.8 MB → ~3.0 MB")
    make_promo("raw-detail.jpg", "promo-2-plan.jpg",
               "PROBE + PLAN BEFORE YOU SHRINK",
               ["Know before", "you shrink"],
               ["Duration, dimensions, bitrate", "and the estimated result."],
               "720p · 3.0 Mbps · ~3.0 MB")
    make_promo("raw-folders.jpg", "promo-3-folders.jpg",
               "WATCH THE FOLDERS THAT FILL UP",
               ["Download. Movies.", "Any folder."],
               ["Preset folders or the", "system picker — your choice."],
               "2 large · 11.7 MB waiting")
    make_social()
