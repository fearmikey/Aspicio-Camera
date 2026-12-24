#!/usr/bin/env bash
# Builds the Zoom Enhance burst harness and runs burst.py's benchmark on every photo in
# photos/ (sharp photos used as the ground truth; JPEG or PNG) plus a synthetic chart with
# house numbers. Prints PSNR/SSIM tables and timings (see README.md); crops go to out/.
#
# Needs cmake, a C++17 compiler, OpenCV 4 core + imgproc (Debian/Ubuntu: libopencv-dev, or
# OpenCV_DIR pointing at a build), ONNX Runtime 1.32.0 (ORT_LIBRARY=/path/to/libonnxruntime.so.1.32.0,
# else the one in the onnxruntime Python package python3 imports) with the headers the app's
# build unpacks (./gradlew :app:unpackOnnxRuntime, or ORT_INCLUDE_DIR), python3 with Pillow
# and NumPy. Extra arguments go to burst.py bench (e.g. --zoom 4,6,8 --noise day,dim).
#
# "run.sh handheld [args]" runs handheld.py instead: realistic hand motion, a moving subject and
# 10x to 30x cases on full 12 MP frames (needs opencv-python and photos of 4080x3072 or more).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
if [[ -z "${ORT_LIBRARY:-}" ]]; then
    ORT_LIBRARY="$(python3 -c 'import glob, os, onnxruntime
print(sorted(glob.glob(os.path.join(os.path.dirname(onnxruntime.__file__), "capi", "libonnxruntime.so*")))[0])' 2> /dev/null || true)"
fi
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release -DORT_LIBRARY="$ORT_LIBRARY" \
    ${ORT_INCLUDE_DIR:+-DORT_INCLUDE_DIR="$ORT_INCLUDE_DIR"} ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/out" "$here/photos"
"$here/build/zoom_burst" selftest
python3 "$here/burst.py" chart "$here/build/chart.png"

shopt -s nullglob nocaseglob
photos=("$here"/photos/*.jpg "$here"/photos/*.jpeg "$here"/photos/*.png)
if [[ "${1:-}" == handheld ]]; then
    shift
    [[ ${#photos[@]} -gt 0 ]] || { echo "Put sharp photos of at least 4080x3072 in $here/photos" >&2; exit 1; }
    exec python3 "$here/handheld.py" "$here/build/zoom_burst" \
        "$repo/app/src/main/assets/models/realesr_general_x4v3_dni.onnx" "$here/out" "${photos[@]}" "$@"
fi
photos+=("$here/build/chart.png")
python3 "$here/burst.py" bench "$here/build/zoom_burst" "$repo/app/src/main/assets/models/realesr_general_x4v3_dni.onnx" \
    "$here/out" "${photos[@]}" "$@"
