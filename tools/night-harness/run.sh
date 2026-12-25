#!/usr/bin/env bash
# Builds the Night harness, runs its checks with known answers (checks.cpp) and then runs it on every photo in photos/ (git-ignored; sharp photos, used
# as the ground truth). Needs cmake, a C++17 compiler, OpenCV 4 core + imgproc + photo (or
# OpenCV_DIR), python3 with Pillow. Also builds night_replay, which replay.py uses, and checks its report on the test pictures (needs NumPy). Grayscale results go to out/ as PNG.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
"$here/build/night_checks"
if python3 -c "import numpy" 2> /dev/null; then python3 "$here/series.py" selftest | tail -1; else echo "series.py: not checked, NumPy is missing"; fi
mkdir -p "$here/photos" "$here/out"
python3 - "$here" <<'P'
import glob, os, subprocess, sys
from PIL import Image
here = sys.argv[1]
for path in sorted(glob.glob(f"{here}/photos/*.*")):
    name = os.path.splitext(os.path.basename(path))[0]
    im = Image.open(path).convert("RGB")
    raw = f"{here}/build/{name}.rgb"
    open(raw, "wb").write(im.tobytes())
    print(f"== {name} {im.size}", flush=True)
    subprocess.run([f"{here}/build/night_harness", str(im.width), str(im.height), raw, f"{here}/out/{name}"], check=True)
    for g in glob.glob(f"{here}/out/{name}_*.gray"):
        Image.frombytes("L", im.size, open(g, "rb").read()).save(g[:-5] + ".png")
        os.remove(g)
    os.remove(raw)
P
