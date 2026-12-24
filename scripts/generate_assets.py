"""Generate Android launcher icons (legacy, round, adaptive foreground, monochrome)
and splash screen drawables directly from www/icons/icon-512.png.
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "www" / "icons" / "icon-512.png"
RES = ROOT / "android" / "app" / "src" / "main" / "res"

# Sample edge color directly from the book cloth edge so adaptive icons blend cleanly
src_img = Image.open(SRC).convert("RGBA")
w, h = src_img.size
samples = [
    src_img.getpixel((int(w * 0.5), int(h * 0.04))),
    src_img.getpixel((int(w * 0.5), int(h * 0.96))),
    src_img.getpixel((int(w * 0.04), int(h * 0.5))),
    src_img.getpixel((int(w * 0.96), int(h * 0.5))),
]
bg_r = sum(c[0] for c in samples) // len(samples)
bg_g = sum(c[1] for c in samples) // len(samples)
bg_b = sum(c[2] for c in samples) // len(samples)
ICON_BG_HEX = f"#{bg_r:02x}{bg_g:02x}{bg_b:02x}"
SPLASH_BG = (0xE6, 0xE3, 0xDB, 255)  # Folio's light wall (#e6e3db)
print(f"Sampled book cover edge color: {ICON_BG_HEX}")

def make_rounded(img: Image.Image, size: int, radius_frac: float = 0.18) -> Image.Image:
    im = img.resize((size, size), Image.Resampling.LANCZOS)
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    r = int(size * radius_frac)
    d.rounded_rectangle((0, 0, size - 1, size - 1), radius=r, fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(im, (0, 0), mask)
    return out

def make_circle(img: Image.Image, size: int) -> Image.Image:
    im = img.resize((size, size), Image.Resampling.LANCZOS)
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    d.ellipse((0, 0, size - 1, size - 1), fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(im, (0, 0), mask)
    return out

def make_adaptive_fg(img: Image.Image, size: int, scale: float = 0.64) -> Image.Image:
    # Adaptive icon canvas is 108dp; inner 66dp (61.1%) is the guaranteed safe zone.
    # Scaling the full book cover to 64% keeps the gold border & red ribbon intact on all masks.
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    inner = int(round(size * scale))
    im = img.resize((inner, inner), Image.Resampling.LANCZOS)
    # Softly round corners so it reads crisply even on custom OEM shapes
    mask = Image.new("L", (inner, inner), 0)
    d = ImageDraw.Draw(mask)
    d.rounded_rectangle((0, 0, inner - 1, inner - 1), radius=max(2, int(inner * 0.08)), fill=255)
    off = (size - inner) // 2
    canvas.paste(im, (off, off), mask)
    return canvas

def make_monochrome(img: Image.Image, size: int, scale: float = 0.62) -> Image.Image:
    # Generate a simple high-contrast monochrome emblem (gold medallion silhouette) for Android 13+ themed icons
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    inner = int(round(size * scale))
    im = img.resize((inner, inner), Image.Resampling.LANCZOS)
    px = im.load()
    mono = Image.new("RGBA", (inner, inner), (0, 0, 0, 0))
    mpx = mono.load()
    for y in range(inner):
        for x in range(inner):
            r, g, b, a = px[x, y]
            # Gold ornament & red bookmark stand out by luminance/warmth vs dark green cloth
            is_accent = (r > 135 and g > 100 and r > b + 35) or (r > 150 and g < 80 and b < 80)
            if is_accent and a > 128:
                mpx[x, y] = (255, 255, 255, 255)
    off = (size - inner) // 2
    canvas.paste(mono, (off, off), mono)
    return canvas

# Mipmap densities
MIPMAPS = {
    "mdpi": (48, 108),
    "hdpi": (72, 162),
    "xhdpi": (96, 216),
    "xxhdpi": (144, 324),
    "xxxhdpi": (192, 432),
}

for density, (legacy_sz, fg_sz) in MIPMAPS.items():
    out_dir = RES / f"mipmap-{density}"
    out_dir.mkdir(parents=True, exist_ok=True)
    make_rounded(src_img, legacy_sz).save(out_dir / "ic_launcher.png")
    make_circle(src_img, legacy_sz).save(out_dir / "ic_launcher_round.png")
    make_adaptive_fg(src_img, fg_sz).save(out_dir / "ic_launcher_foreground.png")
    make_monochrome(src_img, fg_sz).save(out_dir / "ic_launcher_monochrome.png")

# Adaptive icon XMLs (with monochrome for Android 13+)
anydpi = RES / "mipmap-anydpi-v26"
anydpi.mkdir(parents=True, exist_ok=True)
adaptive_xml = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
    <monochrome android:drawable="@mipmap/ic_launcher_monochrome" />
</adaptive-icon>
"""
(anydpi / "ic_launcher.xml").write_text(adaptive_xml, encoding="utf-8")
(anydpi / "ic_launcher_round.xml").write_text(adaptive_xml, encoding="utf-8")

# Splash screen drawables (warm paper background + subtle shadow under book icon)
def make_splash(w_px: int, h_px: int, icon_frac: float = 0.28) -> Image.Image:
    canvas = Image.new("RGBA", (w_px, h_px), SPLASH_BG)
    icon_sz = max(96, int(round(min(w_px, h_px) * icon_frac)))
    book = src_img.resize((icon_sz, icon_sz), Image.Resampling.LANCZOS)
    mask = Image.new("L", (icon_sz, icon_sz), 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, icon_sz - 1, icon_sz - 1), radius=max(6, int(icon_sz * 0.06)), fill=255)
    # Soft drop shadow
    pad = max(16, int(icon_sz * 0.16))
    shadow = Image.new("RGBA", (icon_sz + pad * 2, icon_sz + pad * 2), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle(
        (pad, pad + pad // 3, pad + icon_sz - 1, pad + icon_sz - 1 + pad // 3),
        radius=max(6, int(icon_sz * 0.06)),
        fill=(26, 25, 23, 52),
    )
    shadow = shadow.filter(ImageFilter.GaussianBlur(radius=pad * 0.45))
    ox = (w_px - icon_sz) // 2
    oy = (h_px - icon_sz) // 2
    canvas.alpha_composite(shadow, (ox - pad, oy - pad))
    canvas.paste(book, (ox, oy), mask)
    return canvas.convert("RGB")

SPLASHES = {
    "drawable": (480, 320),
    "drawable-port-mdpi": (320, 480),
    "drawable-port-hdpi": (480, 800),
    "drawable-port-xhdpi": (720, 1280),
    "drawable-port-xxhdpi": (960, 1600),
    "drawable-port-xxxhdpi": (1280, 1920),
    "drawable-land-mdpi": (480, 320),
    "drawable-land-hdpi": (800, 480),
    "drawable-land-xhdpi": (1280, 720),
    "drawable-land-xxhdpi": (1600, 960),
    "drawable-land-xxxhdpi": (1920, 1280),
}
for folder, (sw, sh) in SPLASHES.items():
    out_dir = RES / folder
    out_dir.mkdir(parents=True, exist_ok=True)
    make_splash(sw, sh).save(out_dir / "splash.png", optimize=True)

# Android 12+ SplashScreen API centered icon (288x288dp safe inner circle 192dp)
nodpi = RES / "drawable-nodpi"
nodpi.mkdir(parents=True, exist_ok=True)
s12 = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
inner = 236
book = src_img.resize((inner, inner), Image.Resampling.LANCZOS)
mask = Image.new("L", (inner, inner), 0)
ImageDraw.Draw(mask).rounded_rectangle((0, 0, inner - 1, inner - 1), radius=14, fill=255)
s12.paste(book, ((432 - inner) // 2, (432 - inner) // 2), mask)
s12.save(nodpi / "splash_icon.png")

# Write values/ic_launcher_background.xml
vals = RES / "values"
vals.mkdir(parents=True, exist_ok=True)
(vals / "ic_launcher_background.xml").write_text(
    f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">{ICON_BG_HEX}</color>\n    <color name="splash_background">#e6e3db</color>\n</resources>\n',
    encoding="utf-8",
)
print("Generated all icons and splash screens successfully.")
