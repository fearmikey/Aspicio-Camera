"""Per-frame global motion (dx, dy px at 1920 wide; rotation deg; log2 scale) of a video, and how well the picture
shows sideways and up/down motion (seex, seey: detail that pins it down; stripes show only one of the two). Usage: motion.py in.mp4 out.csv"""
import csv, sys
import cv2, numpy as np

cap = cv2.VideoCapture(sys.argv[1])
prev, rows, i = None, [], 0
while True:
    ok, f = cap.read()
    if not ok:
        break
    t = cap.get(cv2.CAP_PROP_POS_MSEC) / 1000
    h, w = f.shape[:2]
    k = 960 / max(h, w)
    g = cv2.cvtColor(cv2.resize(f, None, fx=k, fy=k, interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2GRAY)
    sharp = cv2.Laplacian(g, cv2.CV_64F).var()
    lum = float(g.mean())
    dx = dy = rot = ls = seex = seey = float("nan"); inl = 0
    diff = float("nan")
    if prev is not None:
        diff = float(cv2.absdiff(g, prev).mean())
        p = cv2.goodFeaturesToTrack(prev, 600, 0.005, 8)
        if p is not None and len(p) > 12:
            q, st, _ = cv2.calcOpticalFlowPyrLK(prev, g, p, None, winSize=(31, 31), maxLevel=5)
            b, st2, _ = cv2.calcOpticalFlowPyrLK(g, prev, q, None, winSize=(31, 31), maxLevel=5)
            good = (st.ravel() == 1) & (st2.ravel() == 1) & (np.linalg.norm((p - b).reshape(-1, 2), axis=1) < 1.0)
            if good.sum() > 10:
                ix, iy = cv2.Sobel(prev, cv2.CV_32F, 1, 0), cv2.Sobel(prev, cv2.CV_32F, 0, 1)
                a, b2, c2 = (cv2.boxFilter(v, -1, (31, 31)) for v in (ix * ix, iy * iy, ix * iy))
                u = p[good].reshape(-1, 2).astype(int); a, b2, c2 = (v[u[:, 1], u[:, 0]] + 1e-3 for v in (a, b2, c2))
                # What is left to see of one direction once the other is unknown (a window's structure tensor).
                seex, seey = float(np.median(np.maximum(a - c2 * c2 / b2, 0))), float(np.median(np.maximum(b2 - c2 * c2 / a, 0)))
                c = np.array([g.shape[1] / 2, g.shape[0] / 2], np.float32)
                M, mask = cv2.estimateAffinePartial2D(p[good].reshape(-1, 2) - c, q[good].reshape(-1, 2) - c,
                                                      ransacReprojThreshold=1.5)
                if M is not None:
                    s = float(np.hypot(M[0, 0], M[1, 0]))
                    dx, dy = M[0, 2] / k, M[1, 2] / k
                    rot = float(np.degrees(np.arctan2(M[1, 0], M[0, 0]))); ls = float(np.log2(s)); inl = int(mask.sum())
    rows.append([i, round(t, 4), dx, dy, rot, ls, inl, round(diff, 2), round(sharp, 1), round(lum, 1), round(seex, 1), round(seey, 1)])
    prev = g; i += 1
with open(sys.argv[2], "w", newline="") as o:
    csv.writer(o).writerows([["i", "t", "dx", "dy", "rot", "log2scale", "inliers", "diff", "sharp", "lum", "seex", "seey"]] + rows)
print("frames", i, "size", w, h)
