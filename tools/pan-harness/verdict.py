"""What went wrong with the stabilization of a clip? Reads its test data (Settings > Video > Share
stabilization test data) and, if given, the motion measured in its video, and prints a verdict.

    python3 motion.py clip.mp4 clip.csv
    python3 verdict.py clip.stabilizer.gz [clip.csv]

Works for the app stabilizer clips and for clips the phone stabilized itself. With the CSV it also says how much
of the hand's shake is left in the picture (1 = all of it) and, for the app stabilizer, how far the gyro's clock
is off. Sideways and up/down are judged separately; one the picture can't show (stripes) is left out. Needs NumPy.
"""
import csv
import gzip
import sys

import numpy as np

OUT = 1 / 0.88  # the app stabilizer's 12% crop, scaled back up
MODES = {0: "OFF", 1: "ON", 2: "PREVIEW", None: "?"}


def num(x, kind=float):
    return None if x in ("-", "null") else kind(x)


class Clip:
    def __init__(self, path):
        self.notes, g, f, p, self.direct, self.phases, self.times = [], [], [], [], [], [], []
        for line in gzip.open(path, "rt"):
            w = line.split()
            if w[0] == "G":
                g.append([float(x) for x in w[1:5]])
            elif w[0] == "F":
                r = w[10:]
                f.append(dict(n=int(w[1]), exp=int(w[2]), skew=int(w[3]), focal=float(w[4]), zoom=float(w[7]), lens=w[8], still=w[9] == "true",
                              active=float(r[0]) if r else None, main=float(r[2]) if r else None, source=r[3] if r else None,
                              ois=num(r[5], int) if r else (None if w[9] == "true" else 1), eis=num(r[6], int) if r else None,
                              ois_asked=num(r[7], int) if len(r) > 7 else None, eis_asked=num(r[8], int) if len(r) > 8 else None,
                              iso=(num(r[9], int) or 0) * (num(r[10], int) or 100) / 100 if len(r) > 10 and r[9] != "-" else None))
            elif w[0] == "P":
                p.append(dict(n=int(w[1]), cam=[float(x) for x in w[2:5]], shown=[float(x) for x in w[5:8]], applied=float(w[8]), known=w[9] == "true",
                              estimated=w[10] == "true" if len(w) > 10 else None))
            elif w[0] == "T":
                self.times.append([int(x) for x in w[1:7]])
            elif w[0] == "D":
                self.direct.append(int(w[1]))
            else:
                self.notes.append(line.strip())
                if w[1] == "phase":
                    self.phases.append((int(w[3]), w[2]))
                elif w[1:4] == ["gave", "up", "at"]:  # test data before 2026-12-22 evening
                    self.phases.append((int(w[4]), "EASING"))
        self.f, self.p = f, p
        self.t0 = f[0]["n"]
        self.gt = np.array([(x[0] - self.t0) / 1e9 for x in g])
        rate = np.array([x[1:] for x in g])
        self.rate = rate
        self.sum = np.vstack([np.zeros(3), np.cumsum((rate[1:] + rate[:-1]) / 2 * np.diff(self.gt)[:, None], 0)])
        self.late = next((float(n.split()[3]) / 1e3 for n in self.notes if n.startswith("# gyro late")), 0.0)

    def angle(self, s):
        """Device x and y rotation at [s] seconds."""
        return np.stack([np.interp(s, self.gt, self.sum[:, k]) for k in (0, 1)], 1)


# Picture right and down as device rotation (x, y), for the four ways to hold the phone (back camera).
HOLDS = {"upright": ((1, 0), (0, -1)), "turned left": ((0, -1), (-1, 0)), "turned right": ((0, 1), (1, 0)), "upside down": ((-1, 0), (0, 1))}


def motion(angle, hold, focal):
    """Picture motion in px per frame (dx, dy) if nothing were corrected."""
    a = angle @ np.array(HOLDS[hold], float).T
    d = np.diff(a, axis=0) * focal[1:, None]
    return np.stack([-d[:, 1], d[:, 0]], 1)


def fast(v):
    """The part of the motion that a pan doesn't have: minus its 9-frame average."""
    if len(v) < 12:
        return v * 0
    k = np.ones(9) / 9
    return np.stack([v[:, i] - np.convolve(np.pad(v[:, i], 4, mode="edge"), k, "valid") for i in (0, 1)], 1)


rms = lambda v: float(np.sqrt(np.mean(np.square(v)))) if len(v) else float("nan")


def match(times, vt):
    """Index of the first video frame: the recorder leaves some out at the start and the end."""
    ok = []
    for s in range(0, max(1, len(times) - len(vt) // 2)):
        i = np.clip(np.searchsorted(times, times[s] + vt - 0.004), 0, len(times) - 1)
        miss = np.abs(times[i] - times[s] - vt)
        if np.percentile(miss, 95) < 0.004:
            ok.append((s, i, rms(miss)))
    return ok


def main():
    c = Clip(sys.argv[1])
    print("\n".join(c.notes[:12]))
    f = c.f
    n = np.array([x["n"] for x in f])
    t = (n - c.t0) / 1e9
    mid = np.array([x["exp"] / 2e9 + x["skew"] / 2e9 for x in f])
    focal = np.array([x["focal"] for x in f])
    zoom = np.array([x["zoom"] for x in f])
    own = bool(c.p or c.direct)
    drawn = {x["n"]: x for x in c.p}
    # Pixels per radian per zoom step: the same on every lens, so a jump is an error.
    base = np.median((focal / zoom)[zoom < 4]) if (zoom < 4).sum() > 10 else np.median(focal / zoom)
    main_px = np.array([x["main"] or base * x["zoom"] for x in f])

    # ---- the video, if there is one
    pic = left = None
    axes = {}
    hold = "upright"
    if len(sys.argv) > 2:
        r = list(csv.DictReader(open(sys.argv[2])))
        vt = np.array([float(x["t"]) for x in r])
        vt -= vt[0]
        if "seex" in r[0]:
            see = np.nanmedian([[float(x["seex"]), float(x["seey"])] for x in r], axis=0)
            axes = {a: way for a, way in ((0, "sideways"), (1, "up/down")) if see[a] > 0.1 * see.max()}
            for a, way in ((0, "sideways"), (1, "up/down")):
                if a not in axes:
                    print(f"\nThe picture can't show {way} motion (it has {see[a] / see.max():.0%} of the other direction's detail): not judged.")
        else:
            axes = {0: "sideways", 1: "up/down"}
            print("\nThis CSV is from an older motion.py: a subject with stripes can give false alarms. Measure the video again.")
        m = np.array([[float(x["dx"]), float(x["dy"])] for x in r])
        sorted_keys = sorted(list(drawn) + c.direct)
        times = np.array([(k - c.t0) / 1e9 for k in sorted_keys]) if own else t
        fits = []
        for s, i, miss in match(times, vt):
            at = np.searchsorted(t, times[i] - 0.001).clip(0, len(t) - 1)
            good = np.isfinite(m[1:]).all(1) & (np.diff(i) > 0)
            for h in HOLDS:
                a = c.angle(t[at] + mid[at] + c.late) @ np.array(HOLDS[h], float).T
                if own:  # what the app drew tells the frames apart better than the hand's motion
                    fr = [drawn.get(sorted_keys[x]) for x in i]
                    a = a + np.array([np.subtract(x["shown"], x["cam"])[:2] if x else [0, 0] for x in fr])
                d = np.diff(a, axis=0) * main_px[at][1:, None]
                q = np.corrcoef(np.r_[-d[good, 1], d[good, 0]], np.r_[m[1:][good, 0], m[1:][good, 1]])[0, 1]
                if np.isfinite(q):
                    fits.append((q, s, i, at, h, miss))
        if not fits:
            print("\nThe video can't be lined up with this test data: another clip, or a phone that didn't move.")
        else:
            top = max(x[0] for x in fits)
            # Neighbors fit nearly as well in slow motion: the frames' own times decide between them.
            q, s, i, at, hold, _ = min((x for x in fits if x[0] > top - 0.005), key=lambda x: (round(x[5], 5), -x[0]))
            print(f"\nvideo: {len(vt)} frames, first one is frame {s} of {len(times)} in the data; phone held {hold}; picture and gyro correlate {q:.2f}")
            pic, left = m, (at, i, times)

    # ---- stretches at a resting zoom
    rest = np.r_[False, np.abs(np.diff(np.log2(zoom))) < 0.003]
    lens = [x["lens"] for x in f]
    print("\n stretch          zoom  lens | asked EIS/OIS  reported EIS/OIS | focal/main source | hand above ~3 Hz" + (" | shake left in the picture" if pic is not None else ""))
    verdicts, far, i = [], [], 0
    while i < len(f):
        j = i
        while j + 1 < len(f) and rest[j + 1] and lens[j + 1] == lens[i]:
            j += 1
        if t[j] - t[i] >= 1.0:
            k = np.arange(i, j + 1)
            most = lambda key: max({f[x][key] for x in k}, key=lambda v: sum(f[x][key] == v for x in k))
            share = lambda cond: float(np.mean([cond(f[x]) for x in k]))
            ratio = float(np.median(focal[k] / main_px[k]))
            hand = np.degrees(rms(fast(np.diff(c.angle(t[k] + mid[k] + c.late), axis=0)))) * 30
            line = (f" {t[i]:5.1f}-{t[j]:5.1f} s {zoom[j]:6.2f}  {lens[i]:>4s} | {MODES[most('eis_asked')]:>7s}/{MODES[most('ois_asked')]:<4s} "
                    f"{MODES[most('eis')]:>9s}/{MODES[most('ois')]:<4s}     | {ratio:5.2f} {str(most('source')):8s} | {hand:4.1f} deg/s, {np.radians(hand) / 30 * np.median(main_px[k]):5.1f} px")
            remaining = {}
            if pic is not None and left is not None:
                at, _, _ = left
                sel = np.where((at[1:] >= i + 1) & (at[1:] <= j) & np.isfinite(pic[1:]).all(1))[0]
                if len(sel) > 20:
                    raw = fast(motion(c.angle(t[at] + mid[at] + c.late), hold, main_px[at])[sel])
                    seen = fast(pic[1:][sel])
                    for a, way in axes.items():
                        x, y = raw[:, a], seen[:, a]
                        remaining[way] = float((x * y).sum() / (x * x).sum())
                        line += f" | {way} {remaining[way]:+.2f} of it, {rms(x):.1f} -> {rms(y):.1f} px"
            print(line)
            s = dict(a=t[i], b=t[j], zoom=zoom[j], lens=lens[i], ratio=ratio, left=remaining, eis=most("eis"), eis_asked=most("eis_asked"),
                     ois_on=share(lambda x: x["ois"] == 1), ois_asked=most("ois_asked"))
            if own:
                paused = [p for p in c.phases if p[1] == "EASING" and (p[0] - c.t0) / 1e9 < t[j]]
                back = [p for p in c.phases if p[1] == "STEADY"]
                inside = lambda x: t[i] <= (x - c.t0) / 1e9 <= t[j]
                straight, planned = sum(map(inside, c.direct)), sum(map(inside, drawn))
                s["direct"] = straight / max(1, straight + planned)
                s["paused"] = bool(paused) and not any(b[0] > paused[-1][0] for b in back)
                s["held"] = float(np.mean([drawn[f[x]["n"]]["applied"] < 1 for x in k if f[x]["n"] in drawn] or [0]))
            far.append(s)
        i = max(j, i + 1)

    iso = [x["iso"] for x in f if x.get("iso")]
    ex = np.percentile([x["exp"] / 1e6 for x in f], [5, 50, 95])
    print(f"\nexposure {ex[0]:.1f} / {ex[1]:.1f} / {ex[2]:.1f} ms (5%, median, 95%), ISO " + (f"{np.median(iso):.0f} (max {max(iso):.0f})" if iso else "not recorded"))
    if c.times:
        T = np.array(c.times, float)
        print("GL thread per frame, ms: fetch %.1f, copy %.1f, plan %.1f, draw %.1f; slowest frames:" % tuple(T[:, 2:].mean(0) / 1e3))
        for x in T[np.argsort(-T[:, 2:].sum(1))[:3]]:
            print("   at %.2f s: %s" % ((x[0] - c.t0) / 1e9, " ".join(f"{v / 1e3:.1f}" for v in x[2:])))
    say = verdicts.append
    if own:
        fs = set(n)
        lost = [x["n"] for x in c.p if (x["n"] not in fs if x["estimated"] is None else x["estimated"])]
        if len(lost) > 0.05 * len(c.p):
            say(f"RESULTS DON'T MATCH: {len(lost)} of {len(c.p)} frames had no camera data of their own (first at {(lost[0] - c.t0) / 1e9:.1f} s); before the fix the last matching zoom was used.")
    for s in far:
        where = f"{s['a']:.1f}-{s['b']:.1f} s ({s['zoom']:.1f}x, lens {s['lens']})"
        if own:
            if s["paused"] or s["direct"] > 0.2:
                say(f"LOAD PROTECTION: {where}: stabilizing was paused{'' if c.direct else ' for the rest of the clip'}.")
            if not 0.85 < s["ratio"] < 1.18:
                say(f"WRONG FOCAL LENGTH: {where}: {s['ratio']:.2f} times what main lens x zoom gives. {'Corrects too little' if s['ratio'] < 1 else 'Corrects too much: this adds shake'}.")
            if s["ois_on"] > 0.1:
                say(f"OPTICAL STABILIZATION ON: {where}: reported on in {s['ois_on'] * 100:.0f}% of the frames although asked to be off; the app stabilizer doesn't correct those.")
            if s["held"] > 0.05:
                say(f"CROP TOO SMALL: {where}: {s['held'] * 100:.0f}% of the frames were held back at the edge.")
        else:
            if s["eis_asked"] is not None and s["eis"] != s["eis_asked"]:
                say(f"MODE NOT KEPT: {where}: asked for {MODES[s['eis_asked']]}, the camera reports {MODES[s['eis']]}.")
            if s["left"] and max(s["left"].values()) > 0.6 and s["eis"] in (1, 2):
                say(f"REPORTED BUT NOT DONE: {where}: the camera reports {MODES[s['eis']]}, yet {max(s['left'].values()) * 100:.0f}% of the hand's shake is in the picture.")
        for way, v in s["left"].items():
            if v > 0.6:
                say(f"SHAKE NOT CORRECTED: {where}: {v * 100:.0f}% of the hand's shake is in the picture, {way}.")
            elif v < -0.3:
                say(f"OVERCORRECTED: {where}: the picture shakes against the hand, {way} ({v:+.2f}).")
    print("\nVERDICT")
    print("\n".join(" - " + v for v in dict.fromkeys(verdicts)) if verdicts else " - Nothing wrong found" + ("" if pic is not None else " in the data (the picture itself wasn't checked: no CSV)") + ".")
    if own and pic is not None and left is not None:
        clock(c, drawn, pic, left, hold, sorted(axes))


def clock(c, drawn, m, left, hold, axes):
    """One number, how much later than assumed the gyro is stamped: picture = -(f/0.88) d(angle(mid + tau) + shown - camera)."""
    at, ix, times = left
    keys = sorted(list(drawn) + c.direct)
    fr = [drawn.get(keys[i]) for i in ix]
    by = {x["n"]: x for x in c.f}
    ok = np.array([a is not None and b is not None and a["applied"] == 1 and a["n"] in by and b["n"] in by and abs(by[a["n"]]["zoom"] - by[b["n"]]["zoom"]) < 1e-3
                   for a, b in zip(fr, fr[1:])]) & np.isfinite(m[1:]).all(1)
    if ok.sum() < 90:
        return
    g = lambda key: np.array([by[a["n"]][key] if a and a["n"] in by else np.nan for a in fr], float)
    fo, mid = g("focal"), (np.array([a["n"] if a else np.nan for a in fr], float) - c.t0) / 1e9 + g("exp") / 2e9 + g("skew") / 2e9
    corr = np.array([np.subtract(a["shown"], a["cam"])[:2] if a else [np.nan] * 2 for a in fr])
    H = np.array(HOLDS[hold], float).T
    lens = np.array([by[a["n"]]["lens"] if a and a["n"] in by else "" for a in fr])
    taus = np.arange(-0.015, 0.01501, 0.0002)

    def off(tau):
        d = np.diff(c.angle(mid + c.late + tau) @ H + corr, axis=0) * fo[1:, None] * OUT
        return m[1:] - np.stack([-d[:, 1], d[:, 0]], 1)

    every = [np.square(off(x)[:, axes]).sum(1) for x in taus]
    print(f"\nGyro clock (the app took it to be {c.late * 1e3:.1f} ms late): how much later still, one number fitted, checked on the other half")
    for name in dict.fromkeys(lens):
        k = np.where(ok & (lens[1:] == name))[0]
        if len(k) < 60:
            continue
        fit = lambda s: float(taus[int(np.argmin([e[s].mean() for e in every]))])
        err = lambda s, x: float(np.sqrt(every[int(np.argmin(abs(taus - x)))][s].mean() / len(axes)))
        a, b = np.array_split(k, 2)
        blocks = np.array_split(k, max(4, len(k) // 15))
        rng = np.random.default_rng(1)
        boot = [fit(np.concatenate([blocks[i] for i in rng.integers(0, len(blocks), len(blocks))])) for _ in range(200)]
        lo, hi = np.percentile(boot, [2.5, 97.5]) * 1e3
        print(f"   lens {name}: {fit(k) * 1e3:+.1f} ms (95%: {lo:+.1f} to {hi:+.1f}), halves {fit(a) * 1e3:+.1f} / {fit(b) * 1e3:+.1f}; "
              f"leftover {err(k, 0):.2f} px now, on unseen halves {err(a, fit(b)):.2f} / {err(b, fit(a)):.2f} px ({len(k)} frames)")


main()
