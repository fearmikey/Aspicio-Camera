#!/usr/bin/env python3
"""Draws the test pages of the multi-shot harness (mosaic.cpp) with a real font: A4 at 500 dpi, as PPM files.

Usage: make_pages.py <out folder>. Needs Pillow with FreeType (its built-in font is used).
"""
import random
import sys

from PIL import Image, ImageDraw, ImageFont

W, H = 4134, 5846
MM = W / 210
WORDS = """page light river stone window market paper north letter signal winter garden under several measure
between account report where number figure simple because across company method result service without general
public current through example system quarter section and the of to in is it for on with as by at from or an""".split()


def font(points):
    return ImageFont.load_default(size=round(points * 500 / 72))


def new():
    page = Image.new("RGB", (W, H), (246, 245, 240))
    return page, ImageDraw.Draw(page)


def paragraph(draw, rng, box, points, leading=1.35, ink=(25, 25, 30)):
    f = font(points)
    x0, y, x1, y1 = [v * MM for v in box]
    step = points * 500 / 72 * leading
    while y + step < y1:
        line, width = [], 0
        while True:
            word = rng.choice(WORDS) if rng.random() > 0.06 else str(rng.randint(10, 9999))
            w = draw.textlength(word + " ", font=f)
            if width + w > x1 - x0:
                break
            line.append(word)
            width += w
        draw.text((x0, y), " ".join(line), font=f, fill=ink)
        y += step


def dense(seed):
    rng = random.Random(seed)
    page, d = new()
    d.text((20 * MM, 14 * MM), "Quarterly report", font=font(20), fill=(20, 20, 60))
    paragraph(d, rng, (18, 28, 102, 282), 8)
    paragraph(d, rng, (108, 28, 192, 150), 8)
    for i in range(60):
        d.rectangle([(108 + i * 1.4) * MM, (200 - 18 - 14 * rng.random()) * MM, (109 + i * 1.4) * MM, 200 * MM], fill=(60, 110, 170))
    paragraph(d, rng, (108, 206, 192, 282), 6)
    return page


def table(seed, same_rows=False):
    """A ruled form. [same_rows]: every row reads the same except its number and amount."""
    rng = random.Random(seed)
    page, d = new()
    d.text((20 * MM, 14 * MM), "Inventory", font=font(16), fill=(20, 20, 20))
    f = font(8)
    top, row = 30, 6.2
    columns = [18, 32, 92, 122, 152, 192]
    count = 40
    for r in range(count + 1):
        d.line([columns[0] * MM, (top + r * row) * MM, columns[-1] * MM, (top + r * row) * MM], fill=(90, 90, 90), width=5)
    for c in columns:
        d.line([c * MM, top * MM, c * MM, (top + count * row) * MM], fill=(90, 90, 90), width=5)
    for r in range(count):
        name = "Standard bracket, steel" if same_rows else " ".join(rng.choice(WORDS) for _ in range(4))
        cells = [str(r + 1), name, "pcs" if same_rows else rng.choice(["pcs", "box", "kg"]),
                 "12" if same_rows else str(rng.randint(1, 999)), f"{rng.randint(1000, 999999) / 100:.2f}"]
        for c, text in enumerate(cells):
            d.text(((columns[c] + 1.5) * MM, (top + r * row + 1.4) * MM), text, font=f, fill=(25, 25, 30))
    return page


def letter(seed):
    """Little text, wide white margins."""
    rng = random.Random(seed)
    page, d = new()
    paragraph(d, rng, (55, 60, 155, 130), 10, leading=1.6)
    d.text((55 * MM, 150 * MM), "Kind regards", font=font(10), fill=(25, 25, 30))
    return page


def leaflet(seed):
    """A leaflet with two folds: three columns with colored bars, a picture and small drawings."""
    rng = random.Random(seed)
    page = Image.new("RGB", (W, round(163 * MM)), (250, 250, 250))
    d = ImageDraw.Draw(page)
    blue = (0, 78, 140)
    d.polygon([(8 * MM, 6 * MM), (66 * MM, 6 * MM), (66 * MM, 66 * MM)], fill=(95, 85, 80))
    for _ in range(140):  # something like a photo
        x, y, r = rng.uniform(30, 62), rng.uniform(8, 50), rng.uniform(0.5, 4)
        if x - 8 > y + 4:
            d.ellipse([(x - r) * MM, (y - r) * MM, (x + r) * MM, (y + r) * MM], fill=tuple(rng.randint(20, 220) for _ in range(3)))
    d.text((8 * MM, 40 * MM), "YOUR\nPARTNER", font=font(15), fill=(25, 25, 30))
    paragraph(d, rng, (8, 70, 66, 92), 7)
    d.rectangle([0, 94 * MM, 67 * MM, 106 * MM], fill=blue)
    d.text((12 * MM, 97 * MM), "WHAT DO YOU NEED?", font=font(11), fill=(255, 255, 255))
    paragraph(d, rng, (8, 110, 66, 158), 7)
    d.text((77 * MM, 9 * MM), "MORE ABOUT US", font=font(14), fill=(25, 25, 30))
    d.rectangle([77 * MM, 19 * MM, 132 * MM, 20 * MM], fill=(250, 190, 30))
    paragraph(d, rng, (77, 25, 136, 108), 7, leading=1.9)
    d.rectangle([75 * MM, 114 * MM, 137 * MM, 153 * MM], fill=(150, 150, 145))
    for _ in range(160):
        x, y = rng.uniform(76, 135), rng.uniform(132, 145)
        d.rectangle([x * MM, y * MM, (x + 1.4) * MM, (y + 5) * MM], fill=tuple(rng.randint(10, 200) for _ in range(3)))
    d.polygon([(70 * MM, 146 * MM), (74 * MM, 155 * MM), (210 * MM, 160 * MM), (210 * MM, 163 * MM), (66 * MM, 163 * MM)], fill=blue)
    d.text((146 * MM, 9 * MM), "INDUSTRIES", font=font(14), fill=(25, 25, 30))
    for r in range(8):
        for c in range(4):
            x, y = 146 + c * 15.5, 20 + r * 16.5
            color = (25, 25, 30) if r < 4 else tuple(rng.randint(0, 200) for _ in range(3))
            for _ in range(4):
                a, b = sorted(rng.uniform(0, 9) for _ in range(2)), sorted(rng.uniform(0, 8) for _ in range(2))
                d.rectangle([(x + a[0]) * MM, (y + b[0]) * MM, (x + a[1]) * MM, (y + b[1]) * MM], outline=color, width=9)
            d.text((x * MM, (y + 9) * MM), rng.choice(WORDS).upper(), font=font(5), fill=(25, 25, 30))
    return page


if __name__ == "__main__":
    out = sys.argv[1]
    for name, page in {
        "dense": dense(1), "dense2": dense(2), "table": table(3), "table2": table(4),
        "rows": table(5, True), "letter": letter(6), "leaflet": leaflet(7),
    }.items():
        page.save(f"{out}/{name}.ppm")
