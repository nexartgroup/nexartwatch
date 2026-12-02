#!/usr/bin/env python3
"""Erzeugt die PNG-Icons (weiß auf transparent) für das Watchface.

Gefüllte Symbole (besser lesbar als Konturen) in der doppelten Anzeigegröße: Das Watchface zeigt sie mit 28-30 Einheiten
(= 30-32 Pixel auf der 480er-Uhr), die PNGs sind 60-64 Pixel groß, so wird beim Verkleinern sauber gemittelt.

Das Watch Face Format kennt nur Rastergrafiken, daher werden Symbole hier gezeichnet:
Formen als Masken, Kontur = Maske minus verkleinerte Maske (Supersampling für glatte Kanten).
"""
import math
import re
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

OUT = Path(__file__).resolve().parent.parent / "watchface/src/main/res/drawable-nodpi"
SS = 4            # Supersampling
N = 96 * SS       # Arbeitsgröße
STROKE = 6.5      # Strichstärke in 96er-Pixeln (nur für Konturen)
FILLED = True     # gefüllte statt umrandete Symbole
SIZE_COUNTER = 64
SIZE_WEATHER = 60
WHITE = (255, 255, 255)

PHONE = ("M6.62,10.79c1.44,2.83 3.76,5.14 6.59,6.59l2.2,-2.2c0.27,-0.27 0.67,-0.36 1.02,-0.24 "
         "1.12,0.37 2.33,0.57 3.57,0.57 0.55,0 1,0.45 1,1V20c0,0.55 -0.45,1 -1,1 "
         "-9.39,0 -17,-7.61 -17,-17 0,-0.55 0.45,-1 1,-1h3.5c0.55,0 1,0.45 1,1 "
         "0,1.25 0.2,2.45 0.57,3.57 0.11,0.35 0.03,0.74 -0.25,1.02l-2.2,2.2z")


def parse_path(d, steps=14):
    """Minimaler SVG-Pfad-Parser (M m L l H h V v C c Z z) -> Polygonpunkte."""
    tokens = re.findall(r"[MmLlHhVvCcZz]|-?\d*\.?\d+(?:e-?\d+)?", d)
    pts, i, cmd = [], 0, None
    x = y = sx = sy = 0.0

    def num():
        nonlocal i
        v = float(tokens[i]); i += 1
        return v

    while i < len(tokens):
        if re.match(r"[A-Za-z]", tokens[i]):
            cmd = tokens[i]; i += 1
            if cmd in "Zz":
                x, y = sx, sy
                continue
        if cmd in "Mm":
            nx, ny = num(), num()
            x, y = (x + nx, y + ny) if cmd == "m" else (nx, ny)
            sx, sy = x, y
            pts.append((x, y))
            cmd = "l" if cmd == "m" else "L"
        elif cmd in "Ll":
            nx, ny = num(), num()
            x, y = (x + nx, y + ny) if cmd == "l" else (nx, ny)
            pts.append((x, y))
        elif cmd in "Hh":
            nx = num(); x = x + nx if cmd == "h" else nx; pts.append((x, y))
        elif cmd in "Vv":
            ny = num(); y = y + ny if cmd == "v" else ny; pts.append((x, y))
        elif cmd in "Cc":
            c = [num() for _ in range(6)]
            if cmd == "c":
                c = [x + c[0], y + c[1], x + c[2], y + c[3], x + c[4], y + c[5]]
            p0 = (x, y)
            for s in range(1, steps + 1):
                t = s / steps
                u = 1 - t
                bx = u**3 * p0[0] + 3 * u * u * t * c[0] + 3 * u * t * t * c[2] + t**3 * c[4]
                by = u**3 * p0[1] + 3 * u * u * t * c[1] + 3 * u * t * t * c[3] + t**3 * c[5]
                pts.append((bx, by))
            x, y = c[4], c[5]
    return pts


def canvas():
    return Image.new("L", (N, N), 0)


def to_px(v):
    return v * N / 24.0  # Koordinaten im 24er-Raster


def outline(mask, stroke=STROKE):
    if FILLED:
        return mask
    r = int(stroke * SS / 2)
    eroded = mask.filter(ImageFilter.MinFilter(2 * r + 1))
    return ImageChops.subtract(mask, eroded)


def finish(mask, name, size=SIZE_WEATHER):
    img = Image.new("RGBA", (N, N), WHITE + (0,))
    img.putalpha(mask)
    img = img.resize((size, size), Image.LANCZOS)
    OUT.mkdir(parents=True, exist_ok=True)
    img.save(OUT / f"{name}.png", optimize=True)


def poly_mask(points, scale=1.0, dx=0.0, dy=0.0):
    m = canvas()
    pp = [(to_px((px * scale) + dx), to_px((py * scale) + dy)) for px, py in points]
    ImageDraw.Draw(m).polygon(pp, fill=255)
    return m


def circle(m, cx, cy, r):
    d = ImageDraw.Draw(m)
    d.ellipse([to_px(cx - r), to_px(cy - r), to_px(cx + r), to_px(cy + r)], fill=255)


def line(m, x0, y0, x1, y1, w=2.1):
    d = ImageDraw.Draw(m)
    d.line([to_px(x0), to_px(y0), to_px(x1), to_px(y1)], fill=255, width=int(to_px(w)))
    r = to_px(w) / 2
    for (x, y) in ((x0, y0), (x1, y1)):
        d.ellipse([to_px(x) - r, to_px(y) - r, to_px(x) + r, to_px(y) + r], fill=255)


# ----------------------------------------------------------------- Benachrichtigungs-Icons

def icon_phone():
    pts = parse_path(PHONE)
    finish(poly_mask(pts, 0.98, 0.25, 0.25), "ic_phone", SIZE_COUNTER)


def icon_whatsapp():
    m = canvas()
    circle(m, 12.2, 11.8, 9.8)
    d = ImageDraw.Draw(m)       # Schwanz unten links
    d.polygon([(to_px(11.2), to_px(21.4)), (to_px(2.2), to_px(22.6)), (to_px(5.4), to_px(17.0))], fill=255)
    handset = poly_mask(parse_path(PHONE), 0.56, 5.6, 5.2)     # Hörer ausgespart
    finish(ImageChops.subtract(m, handset), "ic_whatsapp", SIZE_COUNTER)


def icon_mail():
    m = canvas()
    d = ImageDraw.Draw(m)
    d.rounded_rectangle([to_px(1.6), to_px(4.2), to_px(22.4), to_px(19.8)], radius=to_px(2.6), fill=255)
    v = canvas()
    line(v, 3.4, 6.8, 12, 13.2, 2.2)
    line(v, 12, 13.2, 20.6, 6.8, 2.2)
    finish(ImageChops.subtract(m, v), "ic_mail", SIZE_COUNTER)


# ----------------------------------------------------------------- Wetter-Icons

def cloud_mask(cx=12, cy=14, s=1.0):
    m = canvas()
    for (x, y, r) in ((-4.4, 1.4, 3.6), (-0.6, -1.4, 4.8), (3.8, 0.6, 4.0)):
        circle(m, cx + x * s, cy + y * s, r * s)
    d = ImageDraw.Draw(m)
    d.rectangle([to_px(cx - 4.4 * s), to_px(cy + 0.4 * s), to_px(cx + 3.8 * s), to_px(cy + 5.0 * s)], fill=255)
    return m


def sun_mask(cx, cy, r, rays=True):
    m = canvas()
    circle(m, cx, cy, r)
    body = outline(m)
    if rays:
        for k in range(8):
            a = math.radians(45 * k)
            line(body, cx + math.cos(a) * (r + 1.9), cy + math.sin(a) * (r + 1.9),
                 cx + math.cos(a) * (r + 3.9), cy + math.sin(a) * (r + 3.9), 2.2)
    return body


def moon_mask():
    m = canvas()
    circle(m, 12, 12, 8.2)
    cut = canvas()
    circle(cut, 16.2, 9.0, 7.2)
    return outline(ImageChops.subtract(m, cut))


def icon_weather():
    # Sonne
    finish(sun_mask(12, 12, 5.0), "wx_sun")
    # Mond
    finish(moon_mask(), "wx_moon")
    # Wolke
    finish(outline(cloud_mask(12, 12.5, 1.15)), "wx_cloud")
    # Wolke mit Sonne (Tag / Nacht)
    for name, back in (("wx_partly_day", True), ("wx_partly_night", False)):
        c = cloud_mask(14, 15, 0.82)
        cdil = c.filter(ImageFilter.MaxFilter(2 * int(1.4 * SS) + 1))
        if back:
            sm = sun_mask(8.2, 8.2, 3.6)
        else:
            sm = canvas()
            circle(sm, 8.4, 8.2, 4.4)
            cut = canvas(); circle(cut, 11.0, 6.4, 3.8)
            sm = outline(ImageChops.subtract(sm, cut), 5.5)
        sm = ImageChops.subtract(sm, cdil)
        finish(ImageChops.lighter(sm, outline(c)), name)
    # Regen
    c = outline(cloud_mask(12, 9.5, 0.95))
    for x in (7.5, 12, 16.5):
        line(c, x, 16.8, x - 1.5, 20.8, 2.1)
    finish(c, "wx_rain")
    # Schnee
    c = outline(cloud_mask(12, 9.5, 0.95))
    for x, y in ((7.5, 18.8), (12, 20.3), (16.5, 18.8)):
        circle(c, x, y, 1.5)
    finish(c, "wx_snow")
    # Gewitter
    c = outline(cloud_mask(12, 8.6, 0.95))
    bolt = poly_mask([(13.4, 14.2), (8.4, 19.8), (11.6, 19.8), (10.2, 23.6), (15.8, 17.6), (12.4, 17.6), (14.2, 14.2)])
    gap = bolt.filter(ImageFilter.MaxFilter(2 * int(0.9 * SS) + 1))
    finish(ImageChops.lighter(ImageChops.subtract(c, gap), bolt), "wx_thunder")
    # Nebel
    m = canvas()
    for y, x0, x1 in ((8, 4, 20), (12, 2.5, 21.5), (16, 5, 19), (20, 8, 16)):
        line(m, x0, y, x1, y, 2.3)
    finish(m, "wx_fog")
    # Wind
    m = canvas()
    d = ImageDraw.Draw(m)
    line(m, 3, 9, 15, 9, 2.2); line(m, 3, 14, 19, 14, 2.2); line(m, 3, 19, 11, 19, 2.2)
    for (cx, cy, a0, a1) in ((15, 6.2, -90, 90), (19, 11.2, -90, 90), (11, 16.2, -90, 90)):
        pass
    d.arc([to_px(12.2), to_px(5), to_px(18.4), to_px(11.2)], 270, 120, fill=255, width=int(to_px(2.2)))
    d.arc([to_px(15.8), to_px(10.4), to_px(22), to_px(16.6)], 270, 120, fill=255, width=int(to_px(2.2)))
    finish(m, "wx_wind")
    # Unbekannt
    m = canvas()
    d = ImageDraw.Draw(m)
    d.arc([to_px(7.5), to_px(4.5), to_px(16.5), to_px(13.5)], 160, 60, fill=255, width=int(to_px(2.3)))
    line(m, 12, 13, 12, 15.5, 2.3)
    circle(m, 12, 19.2, 1.5)
    finish(m, "wx_unknown")


if __name__ == "__main__":
    icon_phone(); icon_whatsapp(); icon_mail(); icon_weather()
    print("Icons geschrieben nach", OUT)
