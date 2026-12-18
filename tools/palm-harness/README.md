# Palm timer harness

Desktop check of the palm timer's detectors on photos, with no phone: `run.sh` builds
`app/src/main/cpp/PalmDetector.cpp` (MediaPipe's palm detection network + the open-hand check) and
`PalmHeuristic.cpp` (the old skin-color detector, now the fallback) against a desktop OpenCV and
ONNX Runtime 1.32.0, and compares them on labeled photos.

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
* **new**: `palm::detect` on the regions `PalmRegions` picks (the whole frame, plus a square
  around a small face), then `PalmTriggerPolicy.qualifies` (mirrored in `palm.py`, keep them in
  step): an open hand (native check), score >= 0.6, fingers within 60 degrees of up, within reach
  and of a plausible size for a visible face, or else clear on its own (score >= 0.75 and at
  least 5% of the frame's short side long).
* **Table**: per label and distance, how many photos have a face and how often each detector
  would fire on that single frame. In the app a trigger also needs the hand held for half a
  second over at least three analyzed frames (a missed frame or two allowed), which single
  photos cannot show: it removes one-frame flukes, so false triggers in use should be rarer than
  the single-frame rates here. `PALM_SHOW_MISSES=1` lists the network's mistakes with their
  measurements (`palm.py`), `out/results.jsonl` has every palm.

## Results (2026-12-17, this repo's model, 12-core server under other builds' load)

| frames | detector | open (fires) | closed (false) | back | none (false) |
|---|---|---|---|---|---|
| near | old heuristic | 4 / 48 (8%) | 1 / 75 (1%) | 1 / 9 | 5 / 94 (5%) |
| near | network | 34 / 48 (71%) | 6 / 75 (8%) | 5 / 9 | 1 / 94 (1%) |
| mid | old heuristic | 8 / 48 (17%) | 2 / 75 (3%) | 0 / 9 | 5 / 94 (5%) |
| mid | network | 33 / 48 (69%) | 5 / 75 (7%) | 1 / 9 | 3 / 94 (3%) |
| far | old heuristic | 5 / 48 (10%) | 0 / 75 | 0 / 9 | 3 / 94 (3%) |
| far | network | 18 / 48 (38%) | 1 / 75 (1%) | 0 / 9 | 2 / 94 (2%) |

The old heuristic needs a face first (the Haar stand-in found one in 32 of the 48 near open-hand
photos: hands in front of faces and close-ups without a face count as misses for it) and then a
skin blob with the posed shape; even with a face it found 4 of 32. The network's false triggers
on `closed` are hands with fingers out (peace signs, crossed fingers, a pointing finger, a thumbs
up with the fingers showing), not fists: no fist photo fires. An open hand seen from the back
also counts as open (the detector does not tell palm from back).

Time per frame: network + check median 14.2 ms (p90 24 ms) with two threads, 23.7 ms when a far
face adds the second region; the old heuristic 0.6 ms. On this server Depth Anything V2 at
266 px takes 141 ms with 4 threads, against 0.17 s documented on a Pixel 10 Pro XL
(`PortraitDepthNet.cpp`): a ratio of 1.2, so about 15 ms per analyzed frame on that phone (30 ms
with a far face), measured best-of-30 on a quiet moment as 12.2 ms with two threads here.
