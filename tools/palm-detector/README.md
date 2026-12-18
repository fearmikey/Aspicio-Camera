# Palm detector model

`convert_palm.py` builds `app/src/main/assets/models/palm_detection_full.onnx`, the network behind
the palm timer (`app/src/main/cpp/PalmDetector.cpp`), from MediaPipe's official palm detector
(Apache-2.0; the detector half of MediaPipe Hands, see its
[model card](https://storage.googleapis.com/mediapipe-assets/Model%20Card%20Hand%20Tracking%20(Lite_Full)%20with%20Fairness%20Oct%202021.pdf)):

| File | SHA-256 |
|---|---|
| `palm_detection_full.tflite` (input, from Google's MediaPipe model storage) | `1b14e9422c6ad006cde6581a46c8b90dd573c07ab7f3934b5589e7cea3f89a54` |
| `palm_detection_full.onnx` (output, in the app) | `a88a05b5d2dcfab787baeb760fd6334f1e17b72ab533e87a91552165f292f634` |

The owner approved this fourth model on 2026-12-17 (in chat), to replace the palm timer's
skin-color heuristic that often missed a raised hand. MediaPipe's hand *landmark* model (finger joints)
followed as the fifth model on 2026-12-18, also owner-approved: see `tools/hand-landmark`.

```sh
python3 -m venv venv
venv/bin/pip install tflite onnx numpy           # conversion
venv/bin/pip install onnxruntime ai-edge-litert  # only for --check
curl -LO https://storage.googleapis.com/mediapipe-assets/palm_detection_full.tflite
venv/bin/python convert_palm.py palm_detection_full.tflite palm_detection_full.onnx --check
```

Why a hand-written converter: tf2onnx needs TensorFlow, and tflite2onnx 0.4.1 fails on this graph
(its layout pass breaks on the channel-padding PADs). The graph uses ten TFLite operators (CONV_2D,
DEPTHWISE_CONV_2D, ADD, PAD, MAX_POOL_2D, PRELU, RESIZE_BILINEAR, RESHAPE, CONCATENATION,
DEQUANTIZE), each translated one to one; float16 weights are stored as float32 (ONNX Runtime's
float16 path is slow on phone CPUs). `--check` runs both files on random and image-like inputs
(LiteRT for the TFLite file): the largest difference was 1.6e-4 on outputs ranging -77..130.
Built with tflite 2.18.0, onnx 1.23.2 and NumPy 2.5 under Python 3.13; two runs gave the same
file. The ONNX file keeps the TFLite input (`input_1`, 1x192x192x3 RGB in [0, 1]) and outputs
(`Identity` 1x2016x18 boxes + keypoints, `Identity_1` 1x2016x1 score logits); anchors, decoding
and non-maximum suppression are in `PalmDetector.cpp`.

The lite variant (`palm_detection_lite.tflite`, SHA-256
`e9a4aaddf90dda56a87235303cf00e4c2d3fb28725f68fd88772997dac905c18`) converts the same way. It was
only ~15% faster on this server (10.4 vs 12.2 ms with two threads) but found fewer open hands in
`tools/palm-harness` (62% / 48% / 29% of the near / mid / far open-hand photos against 71% / 69% /
38%), so the app ships the full one.
