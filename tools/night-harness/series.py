"""Ranks the test pictures a phone takes after a Night photo ("Save Night test data", NightTestSeries.kt).

Used by replay.py. Every picture shows the same view, so the same edges are measured in all of them: how
many pixels a step from dark to bright takes (10-90 %). `python3 series.py selftest` checks the report
on made-up pictures with a known cause. Needs numpy and Pillow.
"""
import io
import re
import sys
import zipfile
import zlib

import numpy as np

REACH = 16  # px to each side of an edge
STEP = 0.25


def smooth(a, sigma):
    r = int(3 * sigma + 0.5)
    k = np.exp(-0.5 * (np.arange(-r, r + 1) / sigma) ** 2)
    k /= k.sum()
    for axis in (0, 1):
        pad = [(0, 0), (0, 0)]
        pad[axis] = (r, r)
        a = np.apply_along_axis(np.convolve, axis, np.pad(a, pad, mode="edge"), k, "valid")
    return a


def decode_luma(data, width, height):
    """The Y plane of an .i420d picture: each byte is stored minus the mean of its left and upper neighbor."""
    d = np.frombuffer(zlib.decompress(data), np.uint8)[: width * height].reshape(height, width)
    out = np.zeros((height, width), np.uint8)
    up = [0] * width
    for y in range(height):
        left = 0
        row = d[y].tolist()
        for x in range(width):
            left = (row[x] + ((left + up[x]) >> 1)) & 255
            row[x] = left
        up = row
        out[y] = row
    return out.astype(np.float32)


def shift_between(a, b):
    """Where b shows what a shows at (0, 0): (dx, dy), whole pixels."""
    w = np.outer(np.hanning(a.shape[0]), np.hanning(a.shape[1]))
    fa, fb = (np.fft.rfft2((z - z.mean()) * w) for z in (a, b))
    c = fb * np.conj(fa)
    c = np.fft.irfft2(c / (np.abs(c) + 1e-3 * np.abs(c).max()), a.shape)
    y, x = np.unravel_index(np.argmax(c), c.shape)
    return (x + a.shape[1] // 2) % a.shape[1] - a.shape[1] // 2, (y + a.shape[0] // 2) % a.shape[0] - a.shape[0] // 2


def find_edges(picture, cell=20):
    """Straight, clear edges: (x, y, direction of the normal)."""
    g = smooth(picture, 3)
    gy, gx = np.gradient(g)
    mag = np.hypot(gx, gy)
    jxx, jyy, jxy = smooth(gx * gx, 4), smooth(gy * gy, 4), smooth(gx * gy, 4)
    straight = np.hypot(jxx - jyy, 2 * jxy) / (jxx + jyy + 1e-6)
    out = []
    m = REACH + 12
    for y0 in range(m, picture.shape[0] - m - cell, cell):
        for x0 in range(m, picture.shape[1] - m - cell, cell):
            c = mag[y0:y0 + cell, x0:x0 + cell]
            y, x = np.unravel_index(np.argmax(c), c.shape)
            y, x = y + y0, x + x0
            if mag[y, x] > 1.5 and straight[y, x] > 0.93:
                out.append((x, y, 0.5 * np.arctan2(2 * jxy[y, x], jxx[y, x] - jyy[y, x])))
    return out


def edge_width(picture, x, y, angle):
    """10-90 % width in px of the edge at (x, y), None when it isn't a clean one there."""
    t = np.arange(-REACH - 6, REACH + 6 + STEP, STEP)
    along = np.arange(-7, 8)[:, None]
    px = x + t * np.cos(angle) - along * np.sin(angle)
    py = y + t * np.sin(angle) + along * np.cos(angle)
    if px.min() < 0 or py.min() < 0 or px.max() >= picture.shape[1] - 1 or py.max() >= picture.shape[0] - 1:
        return None
    ix, iy = px.astype(int), py.astype(int)
    fx, fy = px - ix, py - iy
    p = (picture[iy, ix] * (1 - fx) * (1 - fy) + picture[iy, ix + 1] * fx * (1 - fy) + picture[iy + 1, ix] * (1 - fx) * fy + picture[iy + 1, ix + 1] * fx * fy).mean(0)
    p = np.convolve(np.pad(p, 2, mode="edge"), np.ones(5) / 5, "valid")
    if p[-20:].mean() < p[:20].mean():
        p = p[::-1]
    d = np.convolve(np.diff(p), np.ones(9), "same")
    middle = len(p) // 2
    near = int(7 / STEP)
    c = middle - near + int(np.argmax(d[middle - near:middle + near]))
    lo, hi = p[max(c - int(REACH / STEP), 0):c - int(9 / STEP)], p[c + int(9 / STEP):c + int(REACH / STEP)]
    if len(lo) < 8 or len(hi) < 8:
        return None
    a, b = np.median(lo), np.median(hi)
    if b - a < 25 or max(np.ptp(lo), np.ptp(hi)) > 0.3 * (b - a):
        return None
    n = (p - a) / (b - a)
    i = j = c
    while i > 0 and n[i] > 0.1:
        i -= 1
    while j < len(n) - 1 and n[j] < 0.9:
        j += 1
    return (j - i) * STEP


def grain(picture):
    """Noise: the calmest places' fluctuation finer than 2 px."""
    fine = picture - smooth(picture, 2)
    h, w = (n // 32 * 32 for n in fine.shape)
    blocks = fine[:h, :w].reshape(h // 32, 32, w // 32, 32).std((1, 3))
    return float(np.percentile(blocks, 20))


def read(z, info):
    crops = {k: tuple(int(n) for n in v.split(",")) for k, v in re.findall(r"^replay\.series_crop\.(\w+)=(.*)$", info, re.M)}
    shots = []
    for index, line in re.findall(r"^replay\.series\.(\d+)=(.*)$", info, re.M):
        shot = dict(p.split("=", 1) for p in line.split(" ") if "=" in p)
        shot["pictures"] = {c: decode_luma(z.read(f"series_{index}_{c}.i420d"), box[2], box[3]) for c, box in crops.items() if f"series_{index}_{c}.i420d" in z.namelist()}
        if shot["pictures"]:
            shots.append(shot)
    return shots


def measure(shots):
    """Adds width, edges and noise to every shot."""
    photo = next((s for s in shots if s["kind"] == "processing"), shots[0])
    for s in shots:
        s["widths"], s["noise"] = [], np.median([grain(p) for p in s["pictures"].values()])
    for crop, base in photo["pictures"].items():
        steady = smooth(base, 4)
        spots = find_edges(base)
        table = np.full((len(shots), len(spots)), np.nan)
        for i, s in enumerate(shots):
            if crop not in s["pictures"]:
                continue
            p = s["pictures"][crop]
            dx, dy = shift_between(steady, smooth(p, 4))
            for j, (x, y, angle) in enumerate(spots):
                w = edge_width(p, x + dx, y + dy, angle)
                if w is not None:
                    table[i, j] = w
        # The same edges for all: one that only shows when it is sharp would count for that picture alone.
        shared = np.isfinite(table).mean(0) >= 0.6 if len(spots) else np.zeros(0, bool)
        for i, s in enumerate(shots):
            s["widths"] += [(w, abs(np.cos(spots[j][2])) > 0.7) for j, w in enumerate(table[i]) if shared[j] and np.isfinite(w)]
    for s in shots:
        s["edges"] = len(s["widths"])
        # The lower quartile: most views also have soft shadows. Movement only shows across its direction.
        ways = [[w for w, sideways in s["widths"] if sideways == way] for way in (True, False)]
        s["width"] = max((float(np.percentile(w, 25)) for w in ways if len(w) >= 5), default=None)


def number(text):
    try:
        return float(text)
    except (TypeError, ValueError):
        return None


def best_focus(shots):
    """Lens position with the narrowest edges and the width there. Blurs add up as squares, so width² is a parabola."""
    at = [(number(s["focus_dpt"]), s["width"]) for s in shots if s["kind"] == "focus" and s["width"] and number(s["focus_dpt"]) is not None]
    if len(at) < 3:
        return None
    at.sort()
    k = min(range(len(at)), key=lambda i: at[i][1])
    if k in (0, len(at) - 1):
        return at[k][0], at[k][1], True
    x, y = (np.array([p[i] for p in at[k - 1:k + 2]]) for i in (0, 1))
    a, b, c = np.polyfit(x - x[1], y ** 2, 2)
    offset = float(np.clip(-b / (2 * a), x[0] - x[1], x[2] - x[1])) if a > 0 else 0.0
    return float(x[1] + offset), float(np.sqrt(max(a * offset ** 2 + b * offset + c, 0.01))), False


def report(shots):
    """Prints the ranking and what it says; returns the cause: focus, noise_reduction, shake, other or unknown."""
    measure(shots)
    print("Test pictures, sharpest first (width of the same edges, 10-90 %):")
    for s in sorted(shots, key=lambda s: s["width"] or 1e9):
        width = f"{s['width']:5.1f} px" if s["width"] else "    ? px"
        there = "" if s.get("arrived") == "true" else "  LENS NOT THERE"
        print(
            f"  {width}  {s['label']:28} lens at {s['focus_dpt']} dpt (wanted {s['wanted_dpt']}), noise {s['noise']:.1f}, "
            f"{int(number(s['exposure_ns']) or 0) / 1e6:.0f} ms ISO {s['iso']}, NR {s['noise_reduction']} edge {s['edge']}, {s['edges']} edges{there}"
        )
    photo_mode = next((s["noise_reduction"] for s in shots if s["kind"] in ("focus", "short")), None)
    by = {s["label"]: s for s in shots}
    photo = next((s for s in shots if s["kind"] == "processing" and s["noise_reduction"] == photo_mode and s["edge"] == "0"), None)
    if photo is None or not photo["width"]:
        print("Not enough clear edges in the crops: repeat with a picture frame, a book shelf or print in the middle.")
        return "unknown"
    w = photo["width"]
    print(f"As the photo was taken: {w:.1f} px at {photo['focus_dpt']} dpt.")
    found = {}
    best = best_focus(shots)
    if best:
        here = number(photo["focus_dpt"])
        if best[1] > 0.95 * w:
            print("- Focus: no lens position is clearly sharper than the photo's.")
        else:
            print(f"- Focus: sharpest at {best[0]:.3f} dpt{' or beyond' if best[2] else ''} with {best[1]:.1f} px; the photo's position is off by {here - best[0]:+.3f} dpt.")
        found["focus"] = best[1]
    af = by.get("autofocus")
    if af and af["width"]:
        state = {"4": "focused", "5": "failed"}.get(af["af_state"], "state " + af["af_state"])
        print(f"- Autofocus, asked again: {state} at {af['focus_dpt']} dpt with {af['width']:.1f} px.")
    off = by.get("noise_reduction_off")
    if off and off["width"]:
        print(f"- Noise reduction off: {off['width']:.1f} px, noise {off['noise']:.1f} instead of {photo['noise']:.1f}.")
        found["noise_reduction"] = off["width"]
    sharpened = by.get("edge_fast")
    if sharpened and sharpened["width"]:
        print(f"- The camera's edge enhancement: {sharpened['width']:.1f} px, noise {sharpened['noise']:.1f}.")
    short = by.get("short_exposure")
    if short and short["width"]:
        print(f"- A quarter of the exposure time: {short['width']:.1f} px.")
        found["shake"] = short["width"]
    # Blurs add up as squares: a cause that takes an eighth of the width with it is a quarter of the blur.
    causes = sorted((v, k) for k, v in found.items() if v < 0.875 * w)
    if not causes:
        print("=> None of these changes much: it is the lens or the stream itself.")
        return "other"
    names = {"focus": "the lens position", "noise_reduction": "the camera's noise reduction", "shake": "movement during the exposure"}
    print("=> Main cause: " + names[causes[0][1]] + "".join(f"; also {names[k]}" for _, k in causes[1:]) + ".")
    return causes[0][1]


def encode(picture):
    y = np.clip(np.rint(picture), 0, 255).astype(int)
    h, w = y.shape
    left = np.pad(y, ((0, 0), (1, 0)))[:, :w]
    up = np.pad(y, ((1, 0), (0, 0)))[:h]
    data = ((y - ((left + up) >> 1)) & 255).astype(np.uint8).tobytes()
    return zlib.compress(data + bytes(2 * (w // 2) * (h // 2)), 1)


def selftest():
    rng = np.random.default_rng(3)
    w, h = 480, 360

    def scene(blur, noise, dx, dy, smear=0, clean=0.0):
        yy, xx = np.mgrid[0:h, 0:w].astype(float)
        p = np.full((h, w), 70.0)
        for x0, y0, x1, y1, level, turn in ((60, 50, 190, 300, 150, 0.05), (250, 60, 420, 150, 30, -0.04), (260, 200, 410, 310, 190, 0.03)):
            u = (xx - dx - x0) * np.cos(turn) + (yy - dy - y0) * np.sin(turn)
            v = (yy - dy - y0) * np.cos(turn) - (xx - dx - x0) * np.sin(turn)
            p[(u > 0) & (v > 0) & (u < x1 - x0) & (v < y1 - y0)] = level
        p = smooth(p, max(blur, 0.4))
        if smear:
            p = np.mean([np.roll(p, s, 1) for s in range(smear)], 0)
        p = p + rng.normal(0, noise, p.shape)
        return smooth(p, clean) if clean else p

    def check(cause, focus_at, clean, smear, noise=8.0):
        lines, z = [], io.BytesIO()
        shots = [("focus", "focus", d) for d in (0.005, 0.065, 0.125, 0.185, 0.245, 0.365, 0.605)]
        shots += [("autofocus", "autofocus", focus_at)] + [("processing", "noise_reduction_" + n, 0.125) for n in ("off", "fast", "high_quality")]
        shots += [("processing", "edge_fast", 0.125), ("short", "short_exposure", 0.125)]
        modes = {"noise_reduction_off": 0, "noise_reduction_high_quality": 2}
        with zipfile.ZipFile(z, "w") as out:
            for i, (kind, label, d) in enumerate(shots):
                mode = modes.get(label, 1)
                blur = np.hypot(0.8, 84 * abs(d - focus_at) / 4)
                p = scene(blur, noise, *rng.integers(-15, 16, 2), smear=smear // (4 if kind == "short" else 1), clean=clean if mode else 0)
                out.writestr(f"series_{i:02}_center.i420d", encode(p))
                lines.append(
                    f"replay.series.{i:02}=kind={kind} label={label} wanted_dpt={d} focus_dpt={d} arrived=true lens_state=0 af_state=4 noise_reduction={mode} "
                    f"edge={int(label == 'edge_fast')} exposure_ns=42000000 iso=3200 took_ms=300"
                )
        info = f"replay.series_crop.center=0,0,{w},{h}\n" + "\n".join(lines)
        with zipfile.ZipFile(z) as back:
            shots = read(back, info)
        assert len(shots) == 13
        print(f"--- made up: {cause}")
        got = report(shots)
        assert got == cause, f"{cause} was taken for {got}"
        if cause == "focus":
            assert abs(best_focus(shots)[0] - focus_at) < 0.02

    p = scene(1.5, 8, 0, 0)
    assert np.array_equal(decode_luma(encode(p), w, h), np.clip(np.rint(p), 0, 255))
    check("focus", 0.22, 0.5, 0)
    check("noise_reduction", 0.125, 2.4, 0)
    check("shake", 0.125, 0.5, 9)
    check("other", 0.125, 0.3, 0, noise=2.0)
    print("series.py: ok")


if __name__ == "__main__":
    if sys.argv[1:] != ["selftest"]:
        sys.exit("The report is part of replay.py; here: series.py selftest")
    selftest()
