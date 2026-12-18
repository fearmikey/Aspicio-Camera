#!/usr/bin/env python3
"""Converts MediaPipe's hand landmark model (hand_landmark_full.tflite, Apache-2.0) to ONNX.

The palm timer runs it with the ONNX Runtime the app already ships (HandLandmarks.cpp) on the
hands the palm detector found, to tell an open hand from a peace sign, a pointing finger or a
thumbs-up. It reuses tools/palm-detector/convert_palm.py's op-by-op converter and adds the
three operators this graph has on top of the palm detector's: MEAN (global average pooling),
FULLY_CONNECTED and LOGISTIC. Nothing but the `tflite` flatbuffer reader, `onnx` and NumPy; the
output is deterministic (the same input file gives the same bytes).

  python3 convert_hand_landmark.py hand_landmark_full.tflite hand_landmark_full.onnx [--check]

--check also runs both files on random and image-like inputs (ai-edge-litert for the TFLite
file, onnxruntime for the ONNX one) and prints the largest differences per output.

Graph facts: input `input_1` [1, 224, 224, 3] float RGB in [0, 1] (a rotated hand crop);
outputs `Identity` [1, 63] (21 landmarks x, y, z in input pixels; z relative to the wrist, about
the scale of x), `Identity_1` [1, 1] (hand presence, after a sigmoid), `Identity_2` [1, 1]
(handedness, after a sigmoid) and `Identity_3` [1, 63] (world landmarks in meters, unused by the
app). The ONNX file keeps those names, shapes and the NHWC input.
"""
import argparse
import hashlib
import os
import sys

import numpy as np
import onnx
import tflite

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "palm-detector"))
from convert_palm import NHWC_TO_NCHW, Converter  # noqa: E402


class HandLandmarkConverter(Converter):
    def op_MEAN(self, op, ins, out):
        o = self.options(op, tflite.ReducerOptions)
        axes = [int(a) for a in np.asarray(self.const(ins[1])).reshape(-1)]
        rank = len(self.shape(ins[0]))
        if rank == 4:
            axes = [NHWC_TO_NCHW.index(a % 4) for a in axes]
        keep = 1 if o.KeepDims() else 0
        if keep and rank == 4:
            raise NotImplementedError("MEAN with keep_dims on a 4-D tensor")
        self.names[out] = self.node("ReduceMean", [self.names[ins[0]]], "mean", axes=sorted(axes), keepdims=keep)

    def op_FULLY_CONNECTED(self, op, ins, out):
        o = self.options(op, tflite.FullyConnectedOptions)
        if len(self.shape(ins[0])) != 2 or o.KeepNumDims():
            raise NotImplementedError("FULLY_CONNECTED on a non 2-D input")
        w = self.const(ins[1]).astype(np.float32)  # [out, in]
        args = [self.names[ins[0]], self.add_init(w, "fc_w")]
        if len(ins) > 2 and ins[2] >= 0:
            args.append(self.add_init(self.const(ins[2]).astype(np.float32), "fc_b"))
        y = self.node("Gemm", args, "fc", transB=1)
        self.names[out] = self.activation(y, o.FusedActivationFunction())

    def op_LOGISTIC(self, op, ins, out):
        self.names[out] = self.node("Sigmoid", [self.names[ins[0]]], "sigmoid")

    def convert(self):
        model = super().convert()
        model.graph.name = "hand_landmark"
        model.producer_name = "aspicio tools/hand-landmark/convert_hand_landmark.py"
        onnx.checker.check_model(model, full_check=True)
        return model


def check(tflite_path, onnx_path):
    import onnxruntime as ort
    from ai_edge_litert.interpreter import Interpreter

    interp = Interpreter(model_path=tflite_path)
    interp.allocate_tensors()
    tin = interp.get_input_details()[0]
    touts = {d["name"]: d["index"] for d in interp.get_output_details()}
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    worst = {}
    for trial in range(4):
        if trial < 2:
            x = rng.random((1, 224, 224, 3), dtype=np.float32)
        else:  # smooth, image-like input
            yy, xx = np.mgrid[0:224, 0:224] / 223.0
            x = np.stack([yy, xx, (yy + xx) / 2], -1)[None].astype(np.float32) * (0.5 + 0.25 * trial)
        interp.set_tensor(tin["index"], x)
        interp.invoke()
        got = dict(zip([o.name for o in sess.get_outputs()], sess.run(None, {"input_1": x})))
        for name, idx in touts.items():
            ref = interp.get_tensor(idx)
            diff = float(np.abs(ref - got[name]).max())
            worst[name] = max(worst.get(name, 0.0), diff)
            print(f"  trial {trial} {name}: max |tflite - onnx| = {diff:.2e} (range {ref.min():.3f}..{ref.max():.3f})")
    for name, diff in sorted(worst.items()):
        print(f"worst difference {name}: {diff:.2e}")
    return worst


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()
    model = HandLandmarkConverter(args.src).convert()
    data = model.SerializeToString()
    with open(args.dst, "wb") as f:
        f.write(data)
    for path in (args.src, args.dst):
        print(f"{path}: {hashlib.sha256(open(path, 'rb').read()).hexdigest()}")
    if args.check:
        worst = check(args.src, args.dst)
        # Landmarks are in pixels of the 224 px crop: 0.05 px is far below anything the app uses.
        # Presence and handedness are probabilities.
        limits = {"Identity": 0.05, "Identity_3": 1e-3, "Identity_1": 1e-3, "Identity_2": 1e-3}
        bad = [n for n, d in worst.items() if d > limits.get(n, 1e-3)]
        if bad:
            sys.exit(f"ONNX output differs from the TFLite model: {bad}")


if __name__ == "__main__":
    main()
