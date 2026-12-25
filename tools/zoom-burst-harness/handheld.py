#!/usr/bin/env python3
"""Handheld-burst realism for the zoom burst harness (needs NumPy, opencv-python, Pillow).

burst.py shifts whole frames by a few sensor pixels. A real hand at 10x and up does more, and
this models it on a full 12 MP photo (4080x3072, the scene and the ground truth):
  - sway: a smooth random walk of the pointing direction, given in photo pixels per second;
  - roll, and rolling shutter (every sensor row sees the pose of its own moment);
  - blur inside a frame (the pose moves during the exposure);
  - an object that moves by itself, blurred by its own speed;
  - a sensor with `sensor` times fewer pixels per side than the photo (1: the crop of a
    high-resolution telephoto still fills 12 MP; 2: a binned 12 MP sensor at 2x digital zoom)
    behind an RGGB filter, with noise on the raw samples.
Frame 0 of each burst is also what a plain single capture would have been.
"""
import argparse
import json
import math
import subprocess
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
W, H = 4080, 3072
FRAME_S = 1 / 30
READOUT_S = 0.012
MAX_GRID_PIXELS = 2_000_000
# sigma(v) = sqrt(read^2 + shot v), 8-bit levels.
NOISE = {"sun": (0.7, 0.015), "day": (1.0, 0.03), "dim": (2.5, 0.15)}


def load_scene(path, w=W, h=H):
    img = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if img is None:
        raise SystemExit(f"cannot read {path}")
    if img.shape[0] > img.shape[1]:
        # A portrait photo: its middle as a landscape crop.
        ch = round(img.shape[1] * h / w)
        y = (img.shape[0] - ch) // 2
        img = img[y:y + ch]
    sh, sw = img.shape[:2]
    s = min(sw / w, sh / h)
    if s < 1:
        raise SystemExit(f"{path} is smaller than {w}x{h}")
    cw, ch = round(w * s), round(h * s)
    x, y = (sw - cw) // 2, (sh - ch) // 2
    return cv2.resize(img[y:y + ch, x:x + cw], (w, h), interpolation=cv2.INTER_AREA)[..., ::-1].copy()


class Hand:
    """Pointing error (photo pixels) and roll (degrees) over time: a few slow sines per axis,
    scaled so the RMS speed is [speed] px/s (x and y shares set by [direction]) and the RMS roll
    rate [roll] deg/s."""

    def __init__(self, rng, speed, roll, direction=None):
        def track(rms):
            f = rng.uniform(0.7, 9.0, 6)
            a = rng.uniform(0.5, 1, 6) / f
            p = rng.uniform(0, 2 * math.pi, 6)
            v = math.sqrt(np.sum((2 * math.pi * f * a) ** 2) / 2)
            k = rms / v if v else 0
            return lambda t: k * np.sum(a * np.sin(2 * math.pi * f * t + p) - a * np.sin(p))
        ang = rng.uniform(0, 2 * math.pi) if direction is None else direction
        self.x = track(speed * abs(math.cos(ang)))
        self.y = track(speed * abs(math.sin(ang)))
        self.r = track(roll)

    def pose(self, t):
        return self.x(t), self.y(t), self.r(t)


def bayer_noise_demosaic(rgb, noise, rng):
    """RGGB mosaic of float RGB, noise on the samples, edge-aware demosaic (OpenCV EA)."""
    read, shot = NOISE[noise]
    raw = np.empty(rgb.shape[:2], np.float32)
    raw[0::2, 0::2] = rgb[0::2, 0::2, 0]
    raw[0::2, 1::2] = rgb[0::2, 1::2, 1]
    raw[1::2, 0::2] = rgb[1::2, 0::2, 1]
    raw[1::2, 1::2] = rgb[1::2, 1::2, 2]
    raw += rng.standard_normal(raw.shape, np.float32) * np.sqrt(read ** 2 + shot * np.clip(raw, 0, None))
    raw16 = np.clip(raw * 128 + 0.5, 0, 65535).astype(np.uint16)
    out = cv2.demosaicing(raw16, cv2.COLOR_BayerBG2BGR_EA)  # OpenCV's BG = RGGB; BGR order
    return out[..., ::-1].astype(np.float32) / 128


def frame(scene, hand, t0, exposure, sensor, noise, rng, mover=None, readout=READOUT_S):
    """The sensor crop (8-bit RGB, (W/sensor) x (H/sensor)) of one exposure starting at t0."""
    sw, sh = round(W / sensor), round(H / sensor)
    # Sub-exposures: about one per photo pixel of travel.
    p0, p1 = hand.pose(t0), hand.pose(t0 + exposure)
    travel = math.hypot(p1[0] - p0[0], p1[1] - p0[1])
    if mover:
        travel = max(travel, abs(mover["v"]) * exposure)
    n = int(np.clip(math.ceil(travel), 1, 24))
    acc = np.zeros((H, W, 3), np.float32)
    rows = np.arange(H, dtype=np.float32)
    knots = np.linspace(0, H - 1, 9)
    xs = np.arange(W, dtype=np.float32)
    for i in range(n):
        te = t0 + exposure * (i + 0.5) / n
        poses = np.array([hand.pose(te + readout * k / H) for k in knots])
        dx = np.interp(rows, knots, poses[:, 0]).astype(np.float32)[:, None]
        dy = np.interp(rows, knots, poses[:, 1]).astype(np.float32)[:, None]
        a = np.radians(np.interp(rows, knots, poses[:, 2])).astype(np.float32)[:, None]
        X, Y = xs[None, :] - W / 2, rows[:, None] - H / 2
        mx = X - a * Y + dx + W / 2
        my = Y + a * X + dy + H / 2
        view = cv2.remap(scene, mx, np.broadcast_to(my, mx.shape).astype(np.float32), cv2.INTER_CUBIC,
                         borderMode=cv2.BORDER_REFLECT)
        if mover:
            ox = mover["x"] + mover["v"] * te
            m = np.float32([[1, 0, ox - poses[4, 0]], [0, 1, mover["y"] - poses[4, 1]]])
            obj = cv2.warpAffine(mover["rgb"], m, (W, H), flags=cv2.INTER_LINEAR)
            alpha = cv2.warpAffine(mover["alpha"], m, (W, H), flags=cv2.INTER_LINEAR)[..., None]
            view = view * (1 - alpha) + obj * alpha
        acc += view
    acc /= n
    # Lens and pixel aperture: 0.45 sensor pixels of blur, then box pixels.
    acc = cv2.GaussianBlur(acc, (0, 0), 0.45 * max(sensor, 1.0))
    if sensor > 1:
        acc = cv2.resize(acc, (sw, sh), interpolation=cv2.INTER_AREA)
    rgb = bayer_noise_demosaic(acc, noise, rng)
    return np.clip(rgb + 0.5, 0, 255).astype(np.uint8)


def make_mover(photo, rng, v, height=1700):
    """A person-sized textured ellipse from another photo, moving sideways at [v] photo px/s."""
    src = load_scene(photo)
    w = height * 6 // 10
    x, y = (W - w) // 2, (H - height) // 2
    rgb = src[y:y + height, x:x + w].astype(np.float32)
    alpha = np.zeros((height, w), np.float32)
    cv2.ellipse(alpha, (w // 2, height // 2), (w // 2 - 6, height // 2 - 6), 0, 0, 360, 1.0, -1)
    alpha = cv2.GaussianBlur(alpha, (0, 0), 1.5)
    return {"rgb": rgb, "alpha": alpha, "v": v, "x": W * 0.3, "y": H * 0.35, "w": w, "h": height}


def grid_for(digital, w=W, h=H):
    s = min(1.0, 2.0 / max(digital, 1.0))
    if w * h * s * s > MAX_GRID_PIXELS:
        s *= math.sqrt(MAX_GRID_PIXELS / (w * h * s * s))
        return int(w * s), int(h * s)
    return round(w * s), round(h * s)


def write_ppm(path, rgb):
    cv2.imwrite(str(path), rgb[..., ::-1])


def read_ppm(path):
    return cv2.imread(str(path), cv2.IMREAD_COLOR)[..., ::-1].copy()


def luma(a):
    a = a.astype(np.float32)
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def register(img, truth, mask=None):
    """[img] moved onto [truth] (affine: takes roll and rolling-shutter shear out of the score),
    and the part of the truth it shows (the reference of a merge may have swayed on)."""
    s = 0.5
    a, b = (cv2.GaussianBlur(cv2.resize(luma(v), None, fx=s, fy=s, interpolation=cv2.INTER_AREA), (0, 0), 1.0) for v in (truth, img))
    m = None if mask is None else cv2.resize(mask, (a.shape[1], a.shape[0]), interpolation=cv2.INTER_NEAREST)
    (dx, dy), _ = cv2.phaseCorrelate(a, b, cv2.createHanningWindow((a.shape[1], a.shape[0]), cv2.CV_32F))
    warp = np.float32([[1, 0, dx], [0, 1, dy]])
    crit = (cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 60, 1e-6)
    try:
        _, warp = cv2.findTransformECC(a, b, warp, cv2.MOTION_AFFINE, crit, m, 5)
    except cv2.error:
        pass
    warp[:, 2] = warp[:, 2] / s + (0.5 / s - 0.5) * (1 - warp[:, :2].sum(1))
    size, inverse = (truth.shape[1], truth.shape[0]), cv2.WARP_INVERSE_MAP
    seen = cv2.warpAffine(np.full(img.shape[:2], 255, np.uint8), warp, size, flags=cv2.INTER_NEAREST | inverse)
    return cv2.warpAffine(img, warp, size, flags=cv2.INTER_CUBIC | inverse, borderMode=cv2.BORDER_REFLECT), seen


def ssim_map(a, b):
    g = lambda v: cv2.GaussianBlur(v, (11, 11), 1.5)
    c1, c2 = 6.5025, 58.5225
    ma, mb = g(a), g(b)
    saa, sbb, sab = g(a * a) - ma * ma, g(b * b) - mb * mb, g(a * b) - ma * mb
    return ((2 * ma * mb + c1) * (2 * sab + c2)) / ((ma * ma + mb * mb + c1) * (saa + sbb + c2))


def detail(img):
    """Energy of the finest detail (what 'sharp' looks like): RMS of luma minus its blur."""
    y = luma(img)
    return y - cv2.GaussianBlur(y, (0, 0), 2.0)


_lpips = None


def lpips(img, truth, boxes):
    """Mean LPIPS (AlexNet, lower is better) over the 1:1 crops [boxes]; NaN without torch."""
    global _lpips
    if _lpips is None:
        try:
            sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "zoom-enhance" / "harness"))
            from lpips_alex import Lpips
            _lpips = Lpips()
        except Exception as e:
            print(f"(no LPIPS: {e})", file=sys.stderr)
            _lpips = False
    if not _lpips:
        return float("nan")
    return float(np.mean([_lpips(img[y:y + s, x:x + s], truth[y:y + s, x:x + s]) for x, y, s in boxes]))


def busiest(truth, mask, n=4, size=512):
    """The [n] most detailed non-overlapping crops inside [mask]."""
    e = np.abs(detail(truth))
    c = []
    for y in range(64, truth.shape[0] - size - 64, size // 8):
        for x in range(64, truth.shape[1] - size - 64, size // 8):
            if mask[y:y + size, x:x + size].min() > 0:
                c.append((e[y:y + size, x:x + size].mean(), x, y))
    out = []
    for _, x, y in sorted(c, reverse=True):
        if all(abs(x - a) >= size or abs(y - b) >= size for a, b, _ in out):
            out.append((x, y, size))
        if len(out) == n:
            break
    return out


def score(img, truth, mask):
    reg, seen = register(img, truth, mask)
    boxes_from = mask.copy()  # the same LPIPS crops for every method
    keep = cv2.min(mask, cv2.erode(seen, np.ones((65, 65), np.uint8)))
    boxes_from[:300] = boxes_from[-300:] = 0
    boxes_from[:, :300] = boxes_from[:, -300:] = 0
    keep[:96] = keep[-96:] = 0
    keep[:, :96] = keep[:, -96:] = 0
    k = keep > 0
    d = (reg.astype(np.float32) - truth.astype(np.float32))[k]
    a, b = luma(reg), luma(truth)
    ha, hb = detail(reg)[k], detail(truth)[k]
    return {
        "psnr": 10 * math.log10(255 ** 2 / float(np.mean(d * d))),
        "ssim": float(ssim_map(a, b)[k].mean()),
        # Share of the truth's fine detail present (std ratio), and how much of it is real
        # (correlation): streaks raise the first and not the second.
        "sharp": float(ha.std() / hb.std()),
        "real": float(np.corrcoef(ha, hb)[0, 1]),
        "lpips": lpips(reg, truth, busiest(truth, boxes_from)),
    }, reg


# ---------------------------------------------------------------------------- benchmark

# sensor: photo pixels per sensor pixel (the real digital zoom); digital: the zoom past a lens
# stop that the app believes in (its grid and network input follow it); sway in photo px/s;
# exposure in s; noise; mover: the object's speed in photo px/s (0 = none).
CASES = {
    # 10x on a 48 MP 5x telephoto taken for a 12 MP one (the soft-photo report of 2026-12-21).
    "10x": dict(sensor=1, digital=2, sway=500, exposure=.001, noise="sun", mover=0),
    "10x-mover": dict(sensor=1, digital=2, sway=500, exposure=.001, noise="sun", mover=900),
    "d1.5": dict(sensor=1.5, digital=2, sway=750, exposure=.001, noise="sun", mover=0),
    "d2": dict(sensor=2, digital=2, sway=1000, exposure=.001, noise="sun", mover=0),
    "d2-mover": dict(sensor=2, digital=2, sway=1000, exposure=.001, noise="sun", mover=1500),
    "d2-dim": dict(sensor=2, digital=2, sway=1000, exposure=.003, noise="dim", mover=0),
    "d2.5": dict(sensor=2.5, digital=2.5, sway=1250, exposure=.001, noise="sun", mover=0),
    "d3": dict(sensor=3, digital=3, sway=1500, exposure=.001, noise="day", mover=0),
    "d4": dict(sensor=4, digital=4, sway=2000, exposure=.001, noise="day", mover=0),
    "d4-mover": dict(sensor=4, digital=4, sway=2000, exposure=.001, noise="day", mover=2500),
    "d6": dict(sensor=6, digital=6, sway=3000, exposure=.001, noise="day", mover=0),
}
STREAM = (1600, 1200)  # the camera's largest 4:3 YUV size within the 2 MP grid
FRAMES = 8


def simulate(job):
    photo, case, out, mover_photo, seed = job
    c = CASES[case]
    d = out / f"{Path(photo).stem}_{case}"
    if (d / "done").exists():
        return d
    d.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng([seed, list(CASES).index(case), sum(Path(photo).stem.encode())])
    scene = load_scene(photo)
    hand = Hand(rng, c["sway"], 0.5)
    mover = make_mover(mover_photo, rng, c["mover"]) if c["mover"] else None
    for k in range(FRAMES):
        f = frame(scene, hand, k * FRAME_S, c["exposure"], c["sensor"], c["noise"], rng, mover)
        if k == 0:
            write_ppm(d / "single.ppm", f if f.shape[:2] == (H, W) else cv2.resize(f, (W, H), interpolation=cv2.INTER_CUBIC))
        shrink = f.shape[1] > STREAM[0]
        write_ppm(d / f"frame{k}.ppm", cv2.resize(f, STREAM, interpolation=cv2.INTER_AREA if shrink else cv2.INTER_CUBIC))
    (d / "done").touch()
    return d


def background(case):
    """Where the score is taken: everything the moving object never covers."""
    m = np.full((H, W), 255, np.uint8)
    if CASES[case]["mover"]:
        m[:, int(W * .25):int(W * .72)] = 0
    return m


def run(*cmd):
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True)
    if r.returncode:
        raise SystemExit(f"{cmd[0]} failed: {r.stderr}")
    return r.stdout.strip()


def evaluate(job):
    photo, case, d, method, binaries, model = job
    c = CASES[case]
    base, ai = method.removesuffix("+AI"), method.endswith("+AI")
    src, info = d / f"{base}.ppm", ""
    fresh = lambda path, tool: path.exists() and path.stat().st_mtime > Path(tool).stat().st_mtime
    if base != "single" and not fresh(src, binaries[base]):
        gw, gh = grid_for(c["digital"])
        info = run(binaries[base], "merge", src, gw, gh, 1, 0.6, *[d / f"frame{k}.ppm" for k in range(FRAMES)])
    if ai:
        s = min(1 / c["digital"], math.sqrt(1e6 / (W * H)))
        denoise = 0.5 if c["noise"] == "dim" and base == "single" else 0.05
        # The code before the change had no last argument (it kept nothing of the photo).
        keep = [] if base == "old" else [c["digital"]]
        tool, dst = binaries.get(base, binaries["new"]), d / f"{method}.ppm"
        if not (fresh(dst, tool) and dst.stat().st_mtime > src.stat().st_mtime):
            info = run(tool, "enhance", model, src, round(W * s), round(H * s), W, H, denoise, dst, *keep)
        src = dst
    img = read_ppm(src)
    if img.shape[:2] != (H, W):
        img = cv2.resize(img, (W, H), interpolation=cv2.INTER_CUBIC)
    s, reg = score(img, load_scene(photo), background(case))
    write_ppm(d / f"{method}_registered.png", reg)
    return (Path(photo).stem, case, method), s, info


def sheet(out, photo, case, methods, size=420, crops=2):
    truth = load_scene(photo)
    d = out / f"{Path(photo).stem}_{case}"
    keep = background(case)
    keep[:300] = keep[-300:] = 0
    keep[:, :300] = keep[:, -300:] = 0
    boxes = [(x, y) for x, y, _ in busiest(truth, keep, crops, size + 92)]
    cols = [("truth", truth)] + [(m, read_ppm(d / f"{m}_registered.png")) for m in methods]
    canvas = np.full((crops * size + 28, len(cols) * size, 3), 255, np.uint8)
    for i, (name, img) in enumerate(cols):
        cv2.putText(canvas, name, (i * size + 6, 20), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 0, 0), 1, cv2.LINE_AA)
        for j, (x, y) in enumerate(boxes):
            canvas[28 + j * size:28 + (j + 1) * size, i * size:(i + 1) * size] = img[y:y + size, x:x + size]
    write_ppm(out / f"{Path(photo).stem}_{case}_sheet.png", canvas)


def main():
    p = argparse.ArgumentParser(description="Realistic handheld bursts: single photo vs merge vs Zoom Enhance")
    p.add_argument("harness", help="build/zoom_burst")
    p.add_argument("model", help="the upscaler's ONNX file, or x to skip Zoom Enhance")
    p.add_argument("out", type=Path)
    p.add_argument("photos", nargs="+", help="sharp photos of at least 4080x3072")
    p.add_argument("--old", help="a zoom_burst built from the code before a change, to compare with")
    p.add_argument("--mover", help="photo whose middle is the moving object (default: the last one)")
    p.add_argument("--cases", type=lambda s: s.split(","), default=list(CASES))
    p.add_argument("--jobs", type=int, default=4)
    p.add_argument("--seed", type=int, default=1)
    a = p.parse_args()
    cv2.setNumThreads(2)
    binaries = {"new": a.harness} | ({"old": a.old} if a.old else {})
    merges = ["single"] + sorted(binaries, reverse=True)
    methods = merges + ([] if a.model == "x" else [m + "+AI" for m in merges])
    pairs = [(ph, c) for c in a.cases for ph in a.photos]
    results, infos = {}, {}
    with ProcessPoolExecutor(a.jobs) as pool:
        dirs = dict(zip(pairs, pool.map(simulate, [(ph, c, a.out, a.mover or a.photos[-1], a.seed) for ph, c in pairs])))
        for group in (merges, methods[len(merges):]):  # the network runs on the merges' files
            for key, s, info in pool.map(evaluate, [(ph, c, dirs[ph, c], m, binaries, a.model) for ph, c in pairs for m in group]):
                results[key], infos[key] = s, info
                print(*key, info, file=sys.stderr, flush=True)
    for ph, c in pairs:
        sheet(a.out, ph, c, methods)
    print("PSNR dB / SSIM / LPIPS (lower is better) / fine detail present / share of it that is real, mean over the photos\n")
    print("| case | " + " | ".join(methods) + " |\n|---|" + "---|" * len(methods))
    for c in a.cases:
        cells = []
        for m in methods:
            v = {k: np.mean([results[Path(ph).stem, c, m][k] for ph in a.photos]) for k in ("psnr", "ssim", "lpips", "sharp", "real")}
            cells.append(f"{v['psnr']:.1f} / {v['ssim']:.3f} / {v['lpips']:.3f} / {v['sharp']:.2f} / {v['real']:.2f}")
        print(f"| {c} | " + " | ".join(cells) + " |")
    (a.out / "handheld.json").write_text(json.dumps({" ".join(k): v | {"info": infos[k]} for k, v in results.items()}, indent=1))


if __name__ == "__main__":
    main()
