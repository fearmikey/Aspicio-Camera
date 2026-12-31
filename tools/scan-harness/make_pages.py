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


if __name__ == "__main__":
    out = sys.argv[1]
    for name, page in {
        "dense": dense(1), "dense2": dense(2), "table": table(3), "table2": table(4),
        "rows": table(5, True), "letter": letter(6),
    }.items():
        page.save(f"{out}/{name}.ppm")
