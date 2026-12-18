# Hand landmark model

`convert_hand_landmark.py` builds `app/src/main/assets/models/hand_landmark_full.onnx`, the palm
timer's second network (`app/src/main/cpp/HandLandmarks.cpp`), from MediaPipe's official hand
landmark model (Apache-2.0; the landmark half of MediaPipe Hands, same
[model card](https://storage.googleapis.com/mediapipe-assets/Model%20Card%20Hand%20Tracking%20(Lite_Full)%20with%20Fairness%20Oct%202021.pdf)
as the palm detector):

| File | SHA-256 |
|---|---|
| `hand_landmark_full.tflite` (input, from Google's MediaPipe model storage) | `11c272b891e1a99ab034208e23937a8008388cf11ed2a9d776ed3d01d0ba00e3` |
| `hand_landmark_full.onnx` (output, in the app, 10,875,888 bytes) | `f1be11a514ed164f3161bde3472a1db2b7f578b40e2c8bbcab3b682da32ccc87` |

The owner approved this fifth model on 2026-12-18 (in chat), to stop peace signs, crossed fingers,
pointing fingers and thumbs-up from starting the palm timer. The same network is inside
MediaPipe's `hand_landmarker.task` bundle (`hand_landmarks_detector.tflite` there differs only in
its metadata).

```sh
python3 -m venv venv
venv/bin/pip install tflite onnx numpy           # conversion
venv/bin/pip install onnxruntime ai-edge-litert  # only for --check
curl -LO https://storage.googleapis.com/mediapipe-assets/hand_landmark_full.tflite
venv/bin/python convert_hand_landmark.py hand_landmark_full.tflite hand_landmark_full.onnx --check
```

It reuses `tools/palm-detector/convert_palm.py`'s op-by-op converter (see there why) and adds the
three operators this graph has on top of the palm detector's: MEAN (global average pooling),
FULLY_CONNECTED and LOGISTIC. Float16 weights are stored as float32 (ONNX Runtime's float16 path is
slow on phone CPUs). `--check` runs both files on random and image-like inputs (LiteRT for the
TFLite file): the largest differences were 2.3e-4 px on landmarks ranging 0..224 and under 5e-6 on
the presence and handedness scores. Built with tflite 2.18.0, onnx 1.23.2 and NumPy 2.5 under
Python 3.13; two runs gave the same file.

The ONNX file keeps the TFLite input (`input_1`, 1x224x224x3 RGB in [0, 1]: the hand cut out of the
frame, turned fingers-up) and outputs: `Identity` 1x63 (21 landmarks x, y, z in input pixels),
`Identity_1` 1x1 (hand presence, after a sigmoid), `Identity_2` 1x1 (handedness, after a sigmoid)
and `Identity_3` 1x63 (world landmarks, unused). The crop (MediaPipe's palm-to-hand rectangle:
rotated by wrist -> middle finger base, shifted half a palm box toward the fingers, squared,
enlarged 2.6x) and the mapping back are in `HandLandmarks.cpp`; the open-hand rule is
`HandPose.kt` (JVM tests in `HandPoseTest`).

## Full or lite

The lite variant (`hand_landmark_lite.tflite`, SHA-256
`d7fde8ac11f8ce03f8663775bfc323f4fc9f2a38062b4f4efa142874ef5b2a48`, 4.1 MB as ONNX) converts the
same way. On `tools/palm-harness` it took 2.8 ms per hand against 4.8 ms for full (two threads,
this server), but recognized fewer open hands (40 / 37 / 22 of 48 near / mid / far, against 44 /
39 / 23), let more closed-hand poses through (2 / 1 / 0 of 75, against 1 / 0 / 0) and told palm
from back less reliably (palm side on 114 of 118 checked open palms and on 4 of 11 backs of hands,
against 118 of 118 and 2 of 11), so the app ships the full one. The palm timer checks at most two
hands per analyzed frame, and only palms that could trigger, so the extra 2 ms only count while a
hand is up.
