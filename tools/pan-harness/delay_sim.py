"""Renders handheld small frames with a known gyro delay, for Delay.kt's estimator: delay_sim.py OUT_DIR [photo.jpg ...]

Each case writes NAME.gray (320 x 180), NAME.times, NAME.size and NAME.gz (test data as the app writes it), and a line in
cases.txt: name, true delay ms, what should happen. Exposure blur, rolling shutter, picture noise, gyro noise and bias are
in; so are moving people, stripes, repeating patterns, a hand that also moves sideways, optical and electronic stabilization
and wrongly described gyro axes. Without photos a random texture is used. Needs NumPy and OpenCV.
"""
import gzip
import multiprocessing
import os
import sys

import cv2
import numpy as np

W, H, SMALL = 320, 180, 6
F1 = 1353.0 / SMALL  # small pixels per radian at 1x
RAD = np.pi / 180


def texture(kind, rng, photos):
    n = 2048
    if kind == "photo" and photos:
        im = cv2.imread(photos[rng.integers(len(photos))], 0)
        s = 1100 / min(im.shape)
        im = cv2.resize(im, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)
        return cv2.copyMakeBorder(im, 500, 500, 500, 500, cv2.BORDER_REFLECT).astype(np.float32)
    if kind == "stripes":
        x = np.arange(n) + 0.02 * np.arange(n)[:, None]
        return (110 + 60 * np.sign(np.sin(x / 9.0))).astype(np.float32)
    if kind == "grid":
        x, y = np.meshgrid(np.arange(n), np.arange(n))
        return (110 + 45 * np.sign(np.sin(x / 2.6)) * np.sign(np.sin(y / 2.6))).astype(np.float32)
    f = np.hypot(*np.meshgrid(np.fft.fftfreq(n), np.fft.fftfreq(n)))
    f[0, 0] = 1
    z = np.fft.ifft2(np.fft.fft2(rng.normal(size=(n, n))) / f**1.1).real
    z = (z - z.mean()) / z.std()
    if kind == "flat":  # a wall
        return cv2.GaussianBlur((120 + 3 * z).astype(np.float32), (0, 0), 4)
    return np.clip(115 + 38 * z, 0, 255).astype(np.float32)


class Hand:
    """Angles (up/down, sideways, roll) of a held phone: DEG degrees per second rms, more of it at 8 Hz with a higher bump."""

    def __init__(self, rng, deg, bump=0.5, pan=0.0):
        f = np.linspace(0.15, 14, 400)
        amp = 1 / (1 + (f / 2.5) ** 2) ** 0.5 + bump * np.exp(-(((f - 8) / 1.5) ** 2))
        self.w = 2 * np.pi * f
        self.a, self.p = [], []
        for size in (deg, deg, deg / 2):
            a = amp * rng.rayleigh(size=f.size)
            self.a.append(a * size * RAD / np.sqrt((a**2).sum() / 2))
            self.p.append(rng.uniform(0, 2 * np.pi, f.size))
        self.pan = pan * RAD

    def tilt(self, rng, size, hz):
        """On top: tilting on purpose, SIZE degrees HZ times a second, up and down more and then sideways more, never clean."""
        self.big = (size * RAD, hz, rng.uniform(0, 6.28, 3))
        return self

    def tilted(self, t):
        size, hz, p = self.big
        share = 0.5 + 0.5 * np.sin(2 * np.pi * t / 5 + p[2])
        way = lambda k: 2 * np.pi * hz * t + 0.9 * np.sin(2 * np.pi * 0.21 * t + p[k]) + 0.6 * np.sin(2 * np.pi * 0.37 * t + p[1 - k])
        return np.stack([size * np.sin(way(0)) * (0.15 + 0.85 * share), size * np.sin(way(1)) * (1 - 0.85 * share), 0 * t], -1)

    def rate(self, t):
        t = np.asarray(t, float)
        r = np.stack([(a * np.sin(self.w * t[..., None] + p)).sum(-1) for a, p in zip(self.a, self.p)], -1)
        r[..., 1] += self.pan
        return r + (self.tilted(t + 5e-5) - self.tilted(t - 5e-5)) / 1e-4 if hasattr(self, "big") else r

    def angle(self, t):
        t = np.asarray(t, float)
        r = np.stack([(-a / self.w * np.cos(self.w * t[..., None] + p)).sum(-1) for a, p in zip(self.a, self.p)], -1)
        r[..., 1] += self.pan * t
        return r + self.tilted(t) if hasattr(self, "big") else r


def case(out, name, late, want, rng, photos, *, scene="photo", zoom=1.0, deg=1.3, bump=0.5, pan=0.0, seconds=6.0, exposure=8.0, skew=16.0, noise=1.5,
         mover=0.0, axes="ok", fps=30, ois=0.0, ois_seen=False, lens_lag=0.012, pivot=0.0, glide=False, hz=200, gain=1.0, tilt=None):
    hand = Hand(rng, deg, bump, pan)
    if tilt:
        hand.tilt(rng, *tilt)
    big = texture(scene, rng, photos)
    cy, cx = np.array(big.shape) / 2
    grid_x, grid_y = np.meshgrid(np.arange(W) - (W - 1) / 2, np.arange(H) - (H - 1) / 2)
    t0 = 10**12
    lines = [f"# simulated, late {late}"]
    ts = np.arange(-0.3, seconds + 0.4, 1 / hz)
    ts = ts + rng.normal(0, 2e-5, len(ts))
    r = hand.rate(ts) + rng.normal(0, 0.07 * RAD, (len(ts), 3)) + rng.normal(0, 0.2 * RAD, 3)
    dev = np.stack([r[:, 0], -r[:, 1], -r[:, 2]], 1)  # device axes of an upright phone, as Delay.kt undoes them
    if axes == "turned":
        dev = np.stack([dev[:, 1], -dev[:, 0], dev[:, 2]], 1)
    elif axes == "mirrored":
        dev = dev * [1, -1, 1]
    elif axes == "opposite":
        dev = -dev
    for t, v in zip(ts, dev):
        lines.append(f"G {t0 + int((t + late / 1e3) * 1e9)} {v[0]:.7f} {v[1]:.7f} {v[2]:.7f}")
    frames, times = open(f"{out}/{name}.gray", "wb"), open(f"{out}/{name}.times", "w")
    person = texture("random", rng, photos)
    n = int(seconds * fps)
    for i in range(n):
        start = i / fps
        z = zoom * (2 ** (2.5 * np.clip((start - 2) / 2, 0, 1))) if glide else zoom
        f = F1 * z * gain
        acc = np.zeros((H, W), np.float32)
        for k in range(5):
            row = start + (k + 0.5) / 5 * exposure / 1e3 + skew / 1e3 * (np.arange(H) + 0.5) / H
            a = hand.angle(row)
            if ois:  # the lens follows late and only part of the way, and lets slow movement through
                b = hand.angle(row - lens_lag)
                slow = hand.angle(np.full(1, start - 0.25))
                a = a - ois * (b - slow)
            yaw, pitch, roll = a[:, 1:2], a[:, 0:1], a[:, 2:3]
            x = grid_x - roll * grid_y + f * yaw * (1 + pivot)
            y = grid_y + roll * grid_x - f * pitch * (1 + pivot)
            layer = cv2.remap(big, (x + cx).astype(np.float32), (y + cy).astype(np.float32), cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
            if mover:
                px = (start * 60) % (W * 1.3) - W * 0.65
                inside = np.abs(grid_x - px) < W * mover / 2
                body = cv2.remap(person, (x - px * 1.0 + cx).astype(np.float32), (y + 6 * np.sin(start * 9) + cy).astype(np.float32), cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
                layer = np.where(inside, body, layer)
            acc += layer / 5
        acc += rng.normal(0, noise, acc.shape)
        np.clip(acc + 0.5, 0, 255).astype(np.uint8).tofile(frames)
        stamp = t0 + int(start * 1e9)
        times.write(f"{i} {stamp}\n")
        lines.append(f"F {stamp} {int(exposure * 1e6)} {int(skew * 1e6)} {F1 * z * SMALL:.2f} 0.0 1.0 {z:.4f} 2 {'false' if ois_seen else 'true'}")
    open(f"{out}/{name}.size", "w").write(f"{W} {H} {SMALL}")
    with gzip.open(f"{out}/{name}.gz", "wt", compresslevel=1) as g:
        g.write("\n".join(lines) + "\n")
    return f"{name} {late} {want}"


def main():
    out, photos = sys.argv[1], sys.argv[2:]
    os.makedirs(out, exist_ok=True)
    jobs = []

    def add(name, late, want, **k):
        rng = np.random.default_rng(sum(ord(c) * 31**i for i, c in enumerate(name)) % 2**32)
        jobs.append(pool.apply_async(case, (out, name, late, want, rng, photos), k))

    pool = multiprocessing.Pool(initializer=cv2.setNumThreads, initargs=(1,))
    if photos and photos[0] == "guided":  # delay_sim.py OUT guided N photos...: whole sessions of the guided calibration
        count = int(photos[1])
        del photos[:2]
        for i in range(count):
            g = np.random.default_rng(5000 + i)
            kind = ("good", "good", "good", "person", "dim", "steadied")[i % 6]
            add(f"{kind}_{i}", round(float(g.uniform(-30, 60)), 1), "find", seconds=22.0, tilt=(float(g.uniform(3, 9)), float(g.uniform(0.7, 1.6))),
                exposure=float(g.uniform(1, 20)) if kind != "dim" else 24.0, skew=float(g.uniform(5, 30)), noise=float(g.uniform(1, 4)) if kind != "dim" else 10.0,
                pivot=float(g.uniform(-0.03, 0.03)), mover=0.4 if kind == "person" else 0.0, fps=int(g.choice([24, 30])),
                ois=0.8 if kind == "steadied" else 0.0)
        open(f"{out}/cases.txt", "w").write("\n".join(j.get() for j in jobs) + "\n")
        return
    if photos and photos[0] == "random":  # delay_sim.py OUT random N photos...
        count = int(photos[1])
        del photos[:2]
        for i in range(count):
            g = np.random.default_rng(1000 + i)
            steadied = i % 4 == 3
            add(f"{'steadied' if steadied else 'free'}_{i}", round(float(g.uniform(-40, 70)), 1), "refuse" if steadied else "either",
                zoom=float(g.choice([0.5, 1, 1, 2, 5, 10])), deg=float(np.exp(g.uniform(np.log(0.3), np.log(5)))), bump=float(g.choice([0, 0.5, 4])),
                pan=float(g.choice([0, 0, 5, 20])), exposure=float(g.uniform(1, 20)), skew=float(g.uniform(5, 30)), noise=float(g.uniform(1, 8)),
                mover=float(g.choice([0, 0, 0, 0.2, 0.4])), pivot=float(g.choice([0, 0, 0.05, 0.12, 0.25])), fps=int(g.choice([15, 24, 30])), seconds=8.0,
                ois=float(g.uniform(0.2, 1)) if steadied else 0.0, lens_lag=float(g.uniform(0, 0.03)))
        open(f"{out}/cases.txt", "w").write("\n".join(j.get() for j in jobs) + "\n")
        return
    for zoom in (0.5, 1.0, 2.0, 10.0):
        for late in (-30, -10, 0, 2.6, 8, 20, 40, 60):
            add(f"offset_{zoom}x_{late}", late, "find", zoom=zoom)
    for s in range(4):
        add(f"slow15_{s}", 5, "find", fps=15, seconds=10)
        add(f"still_{s}", 5, "either", deg=0.05)
        add(f"calm_{s}", 5, "either", deg=0.4)
        add(f"shaky_{s}", 5, "find", deg=4.5, bump=4.0)
        add(f"panning_{s}", 5, "find", pan=15)
        add(f"dim_{s}", 5, "either", exposure=30, noise=8)
        add(f"dark_{s}", 5, "either", exposure=33, noise=18)
        add(f"blur10x_{s}", 5, "either", exposure=33, noise=5, zoom=10.0)
        add(f"wall_{s}", 5, "refuse", scene="flat")
        add(f"stripes_{s}", 5, "refuse", scene="stripes")
        add(f"grid1x_{s}", 5, "either", scene="grid")
        add(f"grid10x_{s}", 5, "either", scene="grid", zoom=10.0, deg=3)
        add(f"person30_{s}", 5, "either", mover=0.3)
        add(f"person60_{s}", 5, "either", mover=0.6)
        add(f"person90_{s}", 5, "either", mover=0.9)
        add(f"near_{s}", 5, "either", pivot=0.1)
        add(f"nearer_{s}", 5, "either", pivot=0.3)
        add(f"glide_{s}", 5, "find", glide=True, seconds=8)
        add(f"gyro100_{s}", 5, "find", hz=100)
        add(f"gyro50_{s}", 5, "either", hz=50)
        add(f"eis_{s}", 5, "refuse", ois=1.0, lens_lag=0.0)
        add(f"ois90_{s}", 5, "refuse", ois=0.9)
        add(f"ois70_{s}", 5, "refuse", ois=0.7)
        add(f"ois30_{s}", 5, "refuse", ois=0.3)
        add(f"turned_{s}", 5, "axes", axes="turned")
        add(f"mirrored_{s}", 5, "axes", axes="mirrored")
        add(f"opposite_{s}", 5, "axes", axes="opposite")
    rows = [j.get() for j in jobs]
    open(f"{out}/cases.txt", "w").write("\n".join(rows) + "\n")
    print(len(rows), "cases")


if __name__ == "__main__":
    main()
