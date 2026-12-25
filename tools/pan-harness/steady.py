"""Jitter in steady panning stretches, matched by pan speed; and where the big jumps sit."""
import csv, sys
import numpy as np
for a in sys.argv[1:]:
    name, p = a.split("=")
    r = list(csv.DictReader(open(p)))
    t = np.array([float(x["t"]) for x in r]); v = np.array([float(x["dx"]) for x in r])
    n = 15; W = []
    for i in range(1, len(v) - n, 5):
        s = v[i:i + n]
        if not np.isfinite(s).all(): continue
        fit = np.polyval(np.polyfit(np.arange(n), s, 1), np.arange(n))
        W.append((abs(s.mean()), np.std(s - fit), np.abs(np.diff(s)).max(), t[i]))
    W = np.array(W)
    print(name)
    for lo, hi in ((8, 16), (16, 26), (26, 60)):
        m = (W[:, 0] >= lo) & (W[:, 0] < hi)
        if m.sum(): print(f"   {lo}-{hi} px/frame: {m.sum():3d} windows, median jitter {np.median(W[m,1]):.2f} px, p90 {np.percentile(W[m,1],90):.2f}, windows with a >12 px jump {100*np.mean(W[m,2]>12):.0f}%")
    acc = np.abs(np.diff(v)); jt = t[1:][acc > 12]
    slow = [any(np.abs(v[(t > x - 0.35) & (t < x)]) < 4) for x in jt]
    print(f"   jumps {len(jt)}, of which {sum(slow)} start within 0.35 s of near-standstill (pan start or turn)")
