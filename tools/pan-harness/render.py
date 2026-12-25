"""Renders one simulated pan (run.sh export) as real video frames, stabilized or not, so motion.py measures
the picture itself instead of the formula. Usage: render.py path.csv raw|stab out.mp4"""
import csv, subprocess, sys
import cv2, numpy as np

rows = list(csv.DictReader(open(sys.argv[1])))
stab = sys.argv[2] == "stab"
W, H, F, CROP = 1920, 1080, 13333.0, 0.12
rng = np.random.default_rng(1)
tex = np.zeros((2048, 4096), np.float32)
for s in (4, 16, 64, 256):
    n = rng.random((2048 // s, 4096 // s), np.float32)
    tex += cv2.resize(n, (4096, 2048), interpolation=cv2.INTER_CUBIC) * (s ** 0.4)
tex = cv2.normalize(tex, None, 20, 235, cv2.NORM_MINMAX).astype(np.uint8)
ff = subprocess.Popen(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "gray", "-s", f"{W}x{H}", "-r", "30", "-i", "-",
                       "-c:v", "libx264", "-preset", "veryfast", "-crf", "16", "-threads", "2", "-pix_fmt", "yuv420p", sys.argv[3]], stdin=subprocess.PIPE)
y, x = np.mgrid[0:H, 0:W].astype(np.float32)
for r in rows:
    # What the camera saw, then the app's crop and shift of it.
    cam = float(r["picture"]) * F
    shift = (float(r["planned"]) - float(r["gyro"])) * F * float(r["focal"]) if stab else 0.0
    k = 1 - CROP if stab else 1.0
    sx = (x - W / 2) * k + shift
    if stab: assert abs(sx[0, 0]) <= W / 2 + 0.5 and abs(sx[0, -1]) <= W / 2 + 0.5, "border"
    ff.stdin.write(cv2.remap(tex, np.mod(sx + cam, 4096), (y - H / 2) * k + 1024, cv2.INTER_LINEAR, borderMode=cv2.BORDER_WRAP).tobytes())
ff.stdin.close(); ff.wait()
