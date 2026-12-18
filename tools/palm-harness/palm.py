#!/usr/bin/env python3
"""Palm timer harness driver (see README.md).

  palm.py prepare <photos dir> <frames dir>     frames (PPM, analysis size) + faces.json
  palm.py run <bench> <model> <frames dir> <out.jsonl>
  palm.py report <out.jsonl> <labels file>

prepare: every JPEG/PNG in <photos dir> becomes up to three frames: "near" (the photo shrunk to
1280 px on its long side, the app's analysis size) and, with --far, "mid" / "far" (the photo
shrunk to 50% / 30% of that and pasted onto a blurred, enlarged copy of itself, a stand-in for
the same scene seen from two and three times farther away). Faces come from OpenCV's frontal
Haar cascade (opencv-python) as a stand-in for android.media.FaceDetector, which only runs on
Android: searched at 480 px, then 960 px if none, faces under 45% of the largest dropped, boxes
widened to FaceLocator's head box proportions.

report: single-frame decisions per label (labels file: "<photo file name> <label>" per line,
label one of open / closed / back / none; '#' comments). "old" = the skin heuristic found a
palm. "new" = a palm the network found qualifies under PalmTriggerPolicy.qualifies (mirrored
below: keep MIRRORED_* in step with PalmTriggerPolicy.kt). A trigger in the app also needs the
hand held for HOLD_MS over several analyzed frames, which single photos cannot show.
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


def qualifies(p, faces, w, h):
    if not p["open"] or p["score"] < MIRRORED_MIN_SCORE:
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
    table = defaultdict(lambda: defaultdict(lambda: [0, 0, 0, 0]))  # tag -> label -> [n, old, new, face]
    times = defaultdict(list)
    misses = []
    for r in recs:
        tag, name = r["key"].split("/", 1)
        label = labels.get(name)
        if label is None:
            continue
        new = any(qualifies(p, r["faces"], r["w"], r["h"]) for p in r["palms"])
        row = table[tag][label]
        row[0] += 1
        row[1] += bool(r["old"])
        row[2] += new
        row[3] += bool(r["faces"])
        times["old"].append(r["old_ms"])
        times["new"].append(r["new_ms"])
        times["net"].append(r["net_ms"])
        times[f"regions{r['regions']}"].append(r["new_ms"])
        if (label == "open") != new:
            misses.append((tag, label, name, new, [
                {k: (round(v, 2) if isinstance(v, float) else v) for k, v in p.items() if k not in ("kp", "box", "hand")}
                for p in r["palms"]]))
    for tag in ("near", "mid", "far"):
        if tag not in table:
            continue
        print(f"== {tag}")
        print(f"  {'label':7} {'photos':>6} {'face':>5} {'old':>9} {'new':>9}")
        for label in ("open", "closed", "back", "none"):
            n, old, new, face = table[tag][label]
            if n:
                print(f"  {label:7} {n:6d} {face:5d} {old:4d} {100 * old / n:3.0f}% {new:4d} {100 * new / n:3.0f}%")
    def stats(v):
        v = sorted(v)
        return f"median {v[len(v) // 2]:.1f} ms, p90 {v[int(len(v) * 0.9)]:.1f} ms" if v else "-"
    print("\ntimes per frame (best of PALM_REPS):")
    for k in sorted(times):
        print(f"  {k:9} {stats(times[k])} (n={len(times[k])})")
    if os.environ.get("PALM_SHOW_MISSES"):
        print("\nnew detector mistakes (open photos without a trigger, others with one):")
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
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
