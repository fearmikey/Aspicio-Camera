#!/usr/bin/env bash
# Builds the palm timer's desktop harness and runs it on the test photos (see README.md):
#   1. photos/*.jpg -> frames at the app's analysis size ("near") plus two simulated farther
#      views ("mid", "far"), with faces from OpenCV's Haar cascade (a stand-in for
#      android.media.FaceDetector);
#   2. for each frame: the old skin heuristic (PalmHeuristic.cpp, as GestureAnalyzer called it),
#      the palm detection network + its open-hand check (PalmDetector.cpp) with the app's model,
#      and the hand landmark network (HandLandmarks.cpp) on the palms it found;
#   3. a table per label from photos/labels.txt: how often each path would fire on a single
#      frame ("old", "net" = palm detector alone, "lm" = the app: palm detector + landmarks
#      judged by HandPose), plus per-frame times. PALM_SHOW_MISSES=1 lists the app path's mistakes.
#
# Needs cmake, a C++17 compiler, OpenCV 4 core + imgproc (Debian/Ubuntu: libopencv-dev, or
# OpenCV_DIR pointing at a build), the ONNX Runtime headers from ./gradlew :app:unpackOnnxRuntime
# (or ORT_INCLUDE_DIR), and a python3 (PYTHON) with onnxruntime==1.32.0, numpy, pillow and
# opencv-python-headless<5 (OpenCV 5 dropped the Haar cascades).
#   PALM_MODEL / HAND_MODEL (default: the app's assets; HAND_MODEL= skips the landmarks),
#   PALM_REPS (timing repetitions, default 3).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
py="${PYTHON:-python3}"
model="${PALM_MODEL:-$here/../../app/src/main/assets/models/palm_detection_full.onnx}"
export HAND_MODEL="${HAND_MODEL-$here/../../app/src/main/assets/models/hand_landmark_full.onnx}"
if [[ -z "${ORT_LIBRARY:-}" ]]; then
    ORT_LIBRARY="$("$py" -c 'import glob, os, onnxruntime
print(sorted(glob.glob(os.path.join(os.path.dirname(onnxruntime.__file__), "capi", "libonnxruntime.so*")))[0])' 2> /dev/null || true)"
fi
cmake -S "$here" -B "$here/build" -DCMAKE_BUILD_TYPE=Release -DORT_LIBRARY="$ORT_LIBRARY" \
    ${OpenCV_DIR:+-DOpenCV_DIR="$OpenCV_DIR"} ${ORT_INCLUDE_DIR:+-DORT_INCLUDE_DIR="$ORT_INCLUDE_DIR"} > /dev/null
cmake --build "$here/build" -j > /dev/null
mkdir -p "$here/photos" "$here/out"

shopt -s nullglob nocaseglob
photos=("$here"/photos/*.jpg "$here"/photos/*.jpeg "$here"/photos/*.png)
if (( ${#photos[@]} == 0 )); then
    echo "No photos in $here/photos: run ./fetch.sh (or add your own and list them in photos/labels.txt)"
    exit 1
fi
"$py" "$here/palm.py" selftest "$here/../../app/src/test/resources/palm/hand_landmarks.txt"
"$py" "$here/palm.py" prepare "$here/photos" "$here/build/frames" --far
PALM_REPS="${PALM_REPS:-3}" "$py" "$here/palm.py" run "$here/build/palm_bench" "$model" "$here/build/frames" "$here/out/results.jsonl"
"$py" "$here/palm.py" report "$here/out/results.jsonl" "$here/photos/labels.txt" | tee "$here/out/report.txt"
