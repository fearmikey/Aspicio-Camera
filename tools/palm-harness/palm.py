#!/usr/bin/env python3
"""Palm timer harness driver (see README.md).

  palm.py prepare <photos dir> <frames dir>     frames (PPM, analysis size) + faces.json
  palm.py run <bench> <model> <frames dir> <out.jsonl>
  palm.py report <out.jsonl> <labels file>
  palm.py selftest <hand landmark cases>        checks the HandPose mirror below against HandPoseTest's file

prepare: every JPEG/PNG in <photos dir> becomes up to three frames: "near" (the photo shrunk to
1280 px on its long side, the app's analysis size) and, with --far, "mid" / "far" (the photo
shrunk to 50% / 30% of that and pasted onto a blurred, enlarged copy of itself, a stand-in for
the same scene seen from two and three times farther away). Faces come from OpenCV's frontal
Haar cascade (opencv-python) as a stand-in for android.media.FaceDetector, which only runs on
Android: searched at 480 px, then 960 px if none, faces under 45% of the largest dropped, boxes
widened to FaceLocator's head box proportions.

report: single-frame decisions per label (labels file: "<photo file name> <label>" per line,
label one of open / closed / back / none; '#' comments). "old" = the skin heuristic found a
palm. "net" = a palm the network found qualifies under PalmTriggerPolicy.qualifies with the
palm detector's own open-hand check (the app without the hand landmark model). "lm" = the
app's path: the palms PalmTriggerPolicy.toVerify picks (at most two) are judged open by their
hand landmarks (HandPose.kt). Mirrored below: keep MIRRORED_* in step with PalmTriggerPolicy.kt
and MIRRORED_HAND_* with HandPose.kt. A trigger in the app also needs the hand held for HOLD_MS
over several analyzed frames, which single photos cannot show.
"""
import json
import os
import subprocess
import sys
from collections import defaultdict

# ---- Mirror of PalmTriggerPolicy.kt (single-frame rules) --------------------------------------
MIRRORED_MIN_SCORE = 0.6
MIRRORED_MIN_PALM_PX = 10.0
MIRRORED_MIN_UPRIGHT = 0.5           # fingers within 60 degrees of straight up
MIRRORED_NO_FACE_MIN_SCORE = 0.75     # without a face, a clear hand ...
MIRRORED_NO_FACE_MIN_PALM_SHARE = 0.05  # ... at least 5% of the frame's short side long
MIRRORED_FACE_REACH_X = 4.0           # face widths sideways from the face center
MIRRORED_FACE_ABOVE = 3.0             # face heights above the face top
MIRRORED_FACE_BELOW = 2.0             # face heights below the face bottom
MIRRORED_PALM_TO_FACE_MIN = 0.25      # palm length vs face height
MIRRORED_PALM_TO_FACE_MAX = 3.0
MIRRORED_MAX_VERIFIED = 2             # palms per frame the hand landmark network checks


def qualifies(p, faces, w, h):
    return p["open"] and qualifies_if_open(p, faces, w, h)


def qualifies_if_open(p, faces, w, h):
    if p["score"] < MIRRORED_MIN_SCORE:
        return False
    if p["palm_px"] < MIRRORED_MIN_PALM_PX or p["upright"] < MIRRORED_MIN_UPRIGHT:
        return False
    kp = p["kp"]
    cx = sum(kp[0:10:2]) / 5  # wrist + finger bases
    cy = sum(kp[1:10:2]) / 5
    for f in faces:
        fl, ft, fr, fb = f
        fw, fh = fr - fl, fb - ft
        palm_rel = p["palm_px"] / (fh * h)
        if (abs(cx - (fl + fr) / 2) <= MIRRORED_FACE_REACH_X * fw
                and ft - MIRRORED_FACE_ABOVE * fh <= cy <= fb + MIRRORED_FACE_BELOW * fh
                and MIRRORED_PALM_TO_FACE_MIN <= palm_rel <= MIRRORED_PALM_TO_FACE_MAX):
            return True
    return (p["score"] >= MIRRORED_NO_FACE_MIN_SCORE
            and p["palm_px"] >= MIRRORED_NO_FACE_MIN_PALM_SHARE * min(w, h))


def to_verify(palms, faces, w, h):
    """PalmTriggerPolicy.toVerify: indices of the palms the hand landmark network checks."""
    picked = [i for i, p in enumerate(palms) if qualifies_if_open(p, faces, w, h)]
    picked.sort(key=lambda i: -palms[i]["score"])
    return picked[:MIRRORED_MAX_VERIFIED]


# ---- Mirror of HandPose.kt ---------------------------------------------------------------------
MIRRORED_HAND_MIN_PRESENCE = 0.5
MIRRORED_HAND_MIN_PIP_COS = 0.8
MIRRORED_HAND_MIN_DIP_COS = 0.6
MIRRORED_HAND_MIN_REACH = 1.15
MIRRORED_HAND_MIN_THUMB_OUT = 0.3
MIRRORED_HAND_MIN_THUMB_REACH = 1.05
FINGER_MCPS = (5, 9, 13, 17)


def _dist(a, b):
    return sum((a[i] - b[i]) ** 2 for i in range(3)) ** 0.5


def _bend_cos(a, b, c):
    u = [b[i] - a[i] for i in range(3)]
    v = [c[i] - b[i] for i in range(3)]
    n = _dist(a, b) * _dist(b, c)
    return sum(u[i] * v[i] for i in range(3)) / n if n > 0 else 0.0


def palm_facing(handedness, pts):
    """HandPose.palmFacing: winding wrist -> index base -> pinky base vs the handedness score."""
    ax, ay = pts[5][0] - pts[0][0], pts[5][1] - pts[0][1]
    bx, by = pts[17][0] - pts[0][0], pts[17][1] - pts[0][1]
    return (handedness > 0.5) != (ax * by - ay * bx > 0)


def hand_pose(presence, handedness, flat):
    """HandPose.judge -> (fingers, thumb out, palm facing, open). flat: 63 values x, y, z."""
    pts = [flat[3 * i:3 * i + 3] for i in range(21)]
    if presence < MIRRORED_HAND_MIN_PRESENCE:
        return 0, False, False, False
    palm = _dist(pts[0], pts[9])
    if palm <= 0:
        return 0, False, False, False
    fingers = sum(
        1 for m in FINGER_MCPS
        if _bend_cos(pts[m], pts[m + 1], pts[m + 2]) >= MIRRORED_HAND_MIN_PIP_COS
        and _bend_cos(pts[m + 1], pts[m + 2], pts[m + 3]) >= MIRRORED_HAND_MIN_DIP_COS
        and _dist(pts[0], pts[m + 3]) >= MIRRORED_HAND_MIN_REACH * _dist(pts[0], pts[m + 1]))
    thumb = (_dist(pts[5], pts[4]) >= MIRRORED_HAND_MIN_THUMB_OUT * palm
             and _dist(pts[0], pts[4]) >= MIRRORED_HAND_MIN_THUMB_REACH * _dist(pts[0], pts[3]))
    facing = palm_facing(handedness, pts)
    return fingers, thumb, facing, fingers == 4 and thumb and facing


def landmark_open(p):
    lm = p.get("lm")
    return bool(lm) and hand_pose(lm["presence"], lm["handedness"], lm["pts"])[3]


def selftest(cases):
    n = bad = 0
    for line in open(cases):
        t = line.split()
        if not t or t[0].startswith("#"):
            continue
        n += 1
        got = hand_pose(float(t[2]), float(t[3]), [float(v) for v in t[4:67]])[3]
        if got != (t[1] == "1"):
            bad += 1
            print(f"  mismatch: {t[0]} expected {t[1]}, mirror says {int(got)}")
    print(f"HandPose mirror: {n - bad}/{n} cases as in HandPoseTest")
    if bad or not n:
        sys.exit(1)


# ---- prepare ---------------------------------------------------------------------------------
def detect_faces(cv2, rgb):
    cascade = cv2.CascadeClassifier(os.path.join(cv2.data.haarcascades, "haarcascade_frontalface_default.xml"))
    h, w = rgb.shape[:2]
    gray_full = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    for side in (480, 960):
        s = min(1.0, side / max(w, h))
        gray = cv2.resize(gray_full, (max(1, round(w * s)), max(1, round(h * s))), interpolation=cv2.INTER_AREA)
        found = cascade.detectMultiScale(gray, scaleFactor=1.1, minNeighbors=6, minSize=(16, 16))
        if len(found):
            break
    if not len(found):
        return []
    largest = max(f[2] for f in found)
    faces = []
    for x, y, fw, fh in sorted(found, key=lambda f: -f[2]):
        if fw < 0.45 * largest:
            continue
        # Haar box (brows to chin) -> FaceLocator's head box (2.4 x 3.2 eye distances).
        x, y, fw, fh = (v / s for v in (x, y, fw, fh))
        l, r = x - 0.05 * fw, x + 1.05 * fw
        t, b = y - 0.15 * fh, y + 1.15 * fh
        faces.append([max(0, l / w), max(0, t / h), min(1, r / w), min(1, b / h)])
    return faces


def prepare(photos, frames, far):
    import cv2
    import numpy as np
    from PIL import Image, ImageFilter, ImageOps

    os.makedirs(frames, exist_ok=True)
    faces = {}
    names = sorted(f for f in os.listdir(photos) if f.lower().endswith((".jpg", ".jpeg", ".png")))
    for name in names:
        im = ImageOps.exif_transpose(Image.open(os.path.join(photos, name))).convert("RGB")
        s = 1280 / max(im.size)
        near = im.resize((round(im.width * s), round(im.height * s)), Image.Resampling.BILINEAR)
        variants = {"near": near}
        if far:
            bg = near.resize((near.width * 2, near.height * 2), Image.Resampling.BILINEAR).filter(ImageFilter.GaussianBlur(24))
            bg = bg.crop((near.width // 2, near.height // 2, near.width // 2 + near.width, near.height // 2 + near.height))
            for tag, k in (("mid", 0.5), ("far", 0.3)):
                small = near.resize((round(near.width * k), round(near.height * k)), Image.Resampling.BILINEAR)
                canvas = bg.copy()
                canvas.paste(small, ((near.width - small.width) // 2, (near.height - small.height) // 2))
                variants[tag] = canvas
        for tag, frame in variants.items():
            key = f"{tag}/{name}"
            path = os.path.join(frames, tag, os.path.splitext(name)[0] + ".ppm")
            os.makedirs(os.path.dirname(path), exist_ok=True)
            frame.save(path)
            faces[key] = {"ppm": path, "faces": detect_faces(cv2, np.asarray(frame))}
    with open(os.path.join(frames, "faces.json"), "w") as f:
        json.dump(faces, f, indent=1)
    print(f"{len(names)} photos -> {len(faces)} frames in {frames}")


# ---- run -------------------------------------------------------------------------------------
def run(bench, model, frames, out):
    faces = json.load(open(os.path.join(frames, "faces.json")))
    with open(out, "w") as f:
        for key, item in faces.items():
            args = [bench, model, item["ppm"]] + [",".join(f"{v:.5f}" for v in b) for b in item["faces"]]
            res = subprocess.run(args, capture_output=True, text=True, check=True)
            rec = json.loads(res.stdout)
            rec["key"] = key
            f.write(json.dumps(rec) + "\n")
    print(f"{len(faces)} frames -> {out}")


# ---- report ----------------------------------------------------------------------------------
def report(out, labels_file):
    labels = {}
    for line in open(labels_file):
        line = line.split("#")[0].split()
        if len(line) >= 2:
            labels[line[0]] = line[1]
    recs = [json.loads(l) for l in open(out)]
    with_lm = any("lm" in p for r in recs for p in r["palms"])
    table = defaultdict(lambda: defaultdict(lambda: [0, 0, 0, 0, 0]))  # tag -> label -> [n, old, net, lm, face]
    times = defaultdict(list)
    facing = defaultdict(lambda: [0, 0])  # label -> [palm facing, checked]
    misses = []
    for r in recs:
        tag, name = r["key"].split("/", 1)
        label = labels.get(name)
        if label is None:
            continue
        net = any(qualifies(p, r["faces"], r["w"], r["h"]) for p in r["palms"])
        picked = to_verify(r["palms"], r["faces"], r["w"], r["h"])
        lm = any(landmark_open(r["palms"][i]) for i in picked)
        row = table[tag][label]
        row[0] += 1
        row[1] += bool(r["old"])
        row[2] += net
        row[3] += lm
        row[4] += bool(r["faces"])
        times["old"].append(r["old_ms"])
        times["net"].append(r["new_ms"])
        times["palm network"].append(r["net_ms"])
        times[f"net, regions{r['regions']}"].append(r["new_ms"])
        if with_lm:
            hand_ms = [r["palms"][i]["lm"]["ms"] for i in picked if "lm" in r["palms"][i]]
            times["lm"].append(r["new_ms"] + sum(hand_ms))
            times["lm, hands checked"].append(len(hand_ms))
            times["landmarks per hand"].extend(hand_ms)
            for i in picked:
                h = r["palms"][i].get("lm")
                if h and label in ("open", "back"):
                    pts = [h["pts"][3 * k:3 * k + 3] for k in range(21)]
                    facing[label][0] += palm_facing(h["handedness"], pts)
                    facing[label][1] += 1
        decided = lm if with_lm else net
        if (label == "open") != decided:
            misses.append((tag, label, name, decided, [
                {k: (round(v, 2) if isinstance(v, float) else v) for k, v in p.items() if k not in ("kp", "box", "hand", "lm")}
                | ({"pose": hand_pose(p["lm"]["presence"], p["lm"]["handedness"], p["lm"]["pts"])} if "lm" in p else {})
                for p in r["palms"]]))
    cols = ["old", "net"] + (["lm"] if with_lm else [])
    for tag in ("near", "mid", "far"):
        if tag not in table:
            continue
        print(f"== {tag}")
        print(f"  {'label':7} {'photos':>6} {'face':>5} " + " ".join(f"{c:>9}" for c in cols))
        for label in ("open", "closed", "back", "none"):
            n, old, net, lmv, face = table[tag][label]
            if n:
                vals = [old, net, lmv][:len(cols)]
                print(f"  {label:7} {n:6d} {face:5d} " + " ".join(f"{v:4d} {100 * v / n:3.0f}%" for v in vals))

    def stats(v):
        v = sorted(v)
        return f"median {v[len(v) // 2]:.1f}, mean {sum(v) / len(v):.2f}, p90 {v[int(len(v) * 0.9)]:.1f}" if v else "-"
    print("\ntimes per frame in ms (best of PALM_REPS; lm = net + the landmark runs on the checked palms):")
    for k in sorted(times):
        print(f"  {k:20} {stats(times[k])} (n={len(times[k])})")
    if with_lm:
        print("\npalm facing (handedness vs winding) on the checked palms:")
        for label in ("open", "back"):
            f, n = facing[label]
            print(f"  {label:5} {f}/{n} say palm toward the camera")
    if os.environ.get("PALM_SHOW_MISSES"):
        print(f"\n{'landmark' if with_lm else 'network'} path mistakes (open photos without a trigger, others with one):")
        for m in misses:
            print("  ", m)


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "prepare":
        prepare(sys.argv[2], sys.argv[3], "--far" in sys.argv)
    elif cmd == "run":
        run(*sys.argv[2:6])
    elif cmd == "report":
        report(sys.argv[2], sys.argv[3])
    elif cmd == "selftest":
        selftest(sys.argv[2])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
