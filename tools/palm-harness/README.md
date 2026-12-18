# Palm timer harness

Desktop check of the palm timer's detectors on photos, with no phone: `run.sh` builds
`app/src/main/cpp/PalmDetector.cpp` (MediaPipe's palm detection network + its own open-hand
check), `HandLandmarks.cpp` (MediaPipe's hand landmark network) and `PalmHeuristic.cpp` (the old
skin-color detector, the fallback without the palm model) against a desktop OpenCV and ONNX
Runtime 1.32.0, and compares them on labeled photos.

```sh
./fetch.sh   # the photos listed in photos.txt -> photos/ (git-ignored) + photos/labels.txt
./run.sh     # build, run both detectors on every frame, print the table (also out/report.txt)
```

Setup: cmake, a C++17 compiler, OpenCV 4 core + imgproc (`libopencv-dev`, or `OpenCV_DIR` at a
build: `tools/hdr-harness` notes a minimal static one), the ONNX Runtime headers from
`./gradlew :app:unpackOnnxRuntime` (or `ORT_INCLUDE_DIR`), and a Python (`PYTHON`, default
`python3`) with `onnxruntime==1.32.0 numpy pillow "opencv-python-headless<5"`.

## What it does

* **Photos**: `photos.txt` lists 226 Unsplash photos (Unsplash License) labeled by hand: `open`
  (48: an open hand with the palm toward the camera: waving, "stop", showing five), `closed` (75:
  fists, thumbs up, peace signs, pointing, hands holding things or on the face), `back` (9: an
  open hand from the back) and `none` (94: people with no hand up). Any other photo works too:
  put it in `photos/` and add a `<file> <label>` line to `photos/labels.txt`.
* **Frames**: each photo is shrunk to 1280 px on its long side (the app's 1280 x 960 analysis
  stream) = `near`, and pasted at 50% / 30% onto a blurred, enlarged copy of itself = `mid` /
  `far`, a stand-in for the same scene two and three times farther away.
* **Faces**: OpenCV's frontal Haar cascade, as a stand-in for `android.media.FaceDetector`
  (Android only; it is also a frontal-only detector): searched at 480 px, then 960 px, faces
  under 45% of the largest dropped, widened to `FaceLocator`'s head box.
* **old**: `PalmHeuristic.cpp` exactly as `GestureAnalyzer` called it: only with a face, on a crop
  of +-4 face widths around it scaled so the face is ~110 px wide.
* **net**: `palm::detect` on the regions `PalmRegions` picks (the whole frame, plus a square
  around a small face), then `PalmTriggerPolicy.qualifies` (mirrored in `palm.py`, keep them in
  step): an open hand by the palm detector's color/edge check, score >= 0.6, fingers within 60
  degrees of up, within reach and of a plausible size for a visible face, or else clear on its
  own (score >= 0.75 and at least 5% of the frame's short side long). This is the app without
  the hand landmark model.
* **lm** (the app): the same palms, but the open verdict comes from the hand landmarks:
  `PalmTriggerPolicy.toVerify` picks the palms that would qualify if open (at most two, best
  score first), `hand::run` finds their 21 landmarks (`palm_bench` runs it on every palm with
  `HAND_MODEL` set; `run.sh` sets it to the app's asset) and `HandPose.judge` (mirrored in
  `palm.py` as `hand_pose`) wants all four fingers straight, the thumb out and the palm toward the
  camera. `palm.py selftest` checks that mirror against the landmark sets `HandPoseTest` uses
  (`app/src/test/resources/palm/hand_landmarks.txt`); `run.sh` runs it first.
* **Table**: per label and distance, how many photos have a face and how often each detector
  would fire on that single frame. In the app a trigger also needs the hand held for half a
  second over at least three analyzed frames (a missed frame or two allowed), which single
  photos cannot show: it removes one-frame flukes, so false triggers in use should be rarer than
  the single-frame rates here. `PALM_SHOW_MISSES=1` lists the app path's mistakes with their
  measurements and landmark verdicts (`palm.py`), `out/results.jsonl` has every palm and its
  landmarks.

## Results (2026-12-18, this repo's models, 12-core server)

| frames | detector | open (fires) | closed (false) | back | none (false) |
|---|---|---|---|---|---|
| near | old heuristic | 4 / 48 (8%) | 1 / 75 (1%) | 1 / 9 | 5 / 94 (5%) |
| near | net (palm detector alone) | 34 / 48 (71%) | 6 / 75 (8%) | 5 / 9 | 1 / 94 (1%) |
| near | **lm (the app)** | **44 / 48 (92%)** | **1 / 75 (1%)** | 1 / 9 | 2 / 94 (2%) |
| mid | old heuristic | 8 / 48 (17%) | 2 / 75 (3%) | 0 / 9 | 5 / 94 (5%) |
| mid | net | 33 / 48 (69%) | 5 / 75 (7%) | 1 / 9 | 3 / 94 (3%) |
| mid | **lm** | **39 / 48 (81%)** | **0 / 75** | 1 / 9 | 1 / 94 (1%) |
| far | old heuristic | 5 / 48 (10%) | 0 / 75 | 0 / 9 | 3 / 94 (3%) |
| far | net | 18 / 48 (38%) | 1 / 75 (1%) | 0 / 9 | 2 / 94 (2%) |
| far | **lm** | **23 / 48 (48%)** | **0 / 75** | 0 / 9 | 2 / 94 (2%) |

The palm detector's own check let hands with some fingers out through (`closed`, near + mid +
far, 12 frames of 9 photos: a thumbs-up, crossed fingers, two pointing fingers, an "OK" frame
gesture, a hand on the chin, hands on a face, curled hands, hands holding a paper heart): the landmark rule
rejects all of them and lets one other through (a hand holding a phone, near). It also finds more
open hands, mostly ones the color/edge check rejected (fingers together, edge-on-looking palms,
mixed light); the remaining far misses are hands the palm detector does not find at all. No
threshold of the rule was critical on this set: PIP cosine 0.7-0.9 and reach 1.1-1.2 changed
each cell by at most two photos. Two of the `none` frames that fire are photos of a wedding group
waving and a graduate shading her eyes: open hands the labels don't count.

Palm vs back of the hand (MediaPipe's handedness score against the landmarks' winding): all 118
checked palms in `open` photos say palm, 9 of 11 in `back` photos say back. Depth (z) did not
separate them.

Time per frame (best of 3, two threads): palm network + check median 12.8 ms (23.7 ms with a far
face's second region), hand landmarks 4.8 ms per checked hand (p90 5.3 ms); a frame checks 0.36
hands on average (at most two, only palms that could trigger), so the app's path took median
14.1 ms, mean 17.2 ms (net alone: 12.8 / 15.5 ms). The old heuristic 0.6 ms. With the depth
network's ratio (141 ms here, 0.17 s documented on a Pixel 10 Pro XL: x1.2) that is ~6 ms per
checked hand on that phone, ~21 ms for a frame with one hand up (~27 ms with two). The lite
landmark model (2.8 ms per hand) found fewer open hands (83 / 77 / 46%) and let 3 closed frames
through: see `tools/hand-landmark/README.md`.
