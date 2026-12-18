#!/usr/bin/env python3
"""Converts MediaPipe's palm detector (palm_detection_full.tflite, Apache-2.0) to ONNX.

The palm timer runs this with the ONNX Runtime the app already ships (PalmDetector.cpp).
Off-the-shelf converters either need TensorFlow (tf2onnx) or fail on this graph (tflite2onnx
0.4.1: its layout pass breaks on the channel-padding PADs), so this script translates the
graph's ten operator types itself, op by op, with nothing but the `tflite` flatbuffer reader,
`onnx` and NumPy. The output is deterministic: the same input file gives the same bytes.

  python3 convert_palm.py palm_detection_full.tflite palm_detection_full.onnx [--check]

--check also runs both files on random and image-like inputs (ai-edge-litert for the TFLite
file, onnxruntime for the ONNX one) and prints the largest differences.

Graph facts (MediaPipe hand_landmarker's detector): input `input_1` [1, 192, 192, 3] float RGB
in [0, 1]; outputs `Identity` [1, 2016, 18] (box cx, cy, w, h + 7 keypoints, in input pixels
relative to the anchor) and `Identity_1` [1, 2016, 1] (score logits). The ONNX file keeps
those names, shapes and the NHWC input; inside it works in NCHW. Float16 weights
(DEQUANTIZE) are stored as float32: ONNX Runtime's float16 path is slow on phone CPUs.
"""
import argparse
import hashlib
import sys

import numpy as np
import onnx
import tflite
from onnx import TensorProto, helper, numpy_helper

OPSET = 17
BUILTIN = {v: k for k, v in tflite.BuiltinOperator.__dict__.items() if not k.startswith("_")}
TFL_DTYPE = {
    tflite.TensorType.FLOAT32: np.float32,
    tflite.TensorType.FLOAT16: np.float16,
    tflite.TensorType.INT32: np.int32,
    tflite.TensorType.INT64: np.int64,
}
NHWC_TO_NCHW = [0, 3, 1, 2]
NCHW_TO_NHWC = [0, 2, 3, 1]


class Converter:
    def __init__(self, path):
        self.buf = open(path, "rb").read()
        self.model = tflite.Model.GetRootAsModel(self.buf, 0)
        self.graph = self.model.Subgraphs(0)
        self.nodes = []
        self.inits = {}
        self.consts = {}  # tensor index -> numpy array (weights, after DEQUANTIZE)
        self.names = {}   # tensor index -> ONNX value name (4-D activations are NCHW)
        self.uid = 0

    # ---- helpers -------------------------------------------------------------------------
    def tensor(self, i):
        return self.graph.Tensors(i)

    def shape(self, i):
        t = self.tensor(i)
        return [int(d) for d in t.ShapeAsNumpy()] if t.ShapeLength() else []

    def buffer_data(self, i):
        t = self.tensor(i)
        b = self.model.Buffers(t.Buffer())
        if b is None or b.DataLength() == 0:
            return None
        raw = b.DataAsNumpy().tobytes()
        return np.frombuffer(raw, dtype=TFL_DTYPE[t.Type()]).reshape(self.shape(i))

    def const(self, i):
        if i in self.consts:
            return self.consts[i]
        data = self.buffer_data(i)
        if data is None:
            raise ValueError(f"tensor {i} is not constant")
        self.consts[i] = data
        return data

    def fresh(self, stem):
        self.uid += 1
        return f"{stem}_{self.uid}"

    def add_init(self, array, stem):
        name = self.fresh(stem)
        self.inits[name] = numpy_helper.from_array(np.ascontiguousarray(array), name)
        return name

    def node(self, op, inputs, stem, **attrs):
        out = self.fresh(stem)
        self.nodes.append(helper.make_node(op, inputs, [out], name=out, **attrs))
        return out

    def activation(self, name, fused):
        if fused == tflite.ActivationFunctionType.NONE:
            return name
        if fused == tflite.ActivationFunctionType.RELU:
            return self.node("Relu", [name], "relu")
        if fused == tflite.ActivationFunctionType.RELU6:
            lo = self.add_init(np.array(0, np.float32), "zero")
            hi = self.add_init(np.array(6, np.float32), "six")
            return self.node("Clip", [name, lo, hi], "relu6")
        raise NotImplementedError(f"fused activation {fused}")

    @staticmethod
    def same_pads(in_hw, k_hw, s_hw, d_hw=(1, 1)):
        """TensorFlow SAME padding as ONNX pads [top, left, bottom, right] (extra at the end)."""
        pads_begin, pads_end = [], []
        for n, k, s, d in zip(in_hw, k_hw, s_hw, d_hw):
            out = -(-n // s)
            eff = (k - 1) * d + 1
            total = max((out - 1) * s + eff - n, 0)
            pads_begin.append(total // 2)
            pads_end.append(total - total // 2)
        return pads_begin + pads_end

    def options(self, op, cls):
        table = op.BuiltinOptions()
        o = cls()
        o.Init(table.Bytes, table.Pos)
        return o

    # ---- conversion ----------------------------------------------------------------------
    def convert(self):
        g = self.graph
        inputs, outputs = [], []
        for k in range(g.InputsLength()):
            i = g.Inputs(k)
            name = self.tensor(i).Name().decode()
            inputs.append(helper.make_tensor_value_info(name, TensorProto.FLOAT, self.shape(i)))
            self.names[i] = self.node("Transpose", [name], "input_nchw", perm=NHWC_TO_NCHW)

        for k in range(g.OperatorsLength()):
            op = g.Operators(k)
            code = self.model.OperatorCodes(op.OpcodeIndex())
            kind = BUILTIN[max(code.BuiltinCode(), code.DeprecatedBuiltinCode())]
            ins = [op.Inputs(j) for j in range(op.InputsLength())]
            out = op.Outputs(0)
            getattr(self, "op_" + kind)(op, ins, out)

        for k in range(g.OutputsLength()):
            i = g.Outputs(k)
            name = self.tensor(i).Name().decode()
            self.nodes.append(helper.make_node("Identity", [self.names[i]], [name], name=name))
            outputs.append(helper.make_tensor_value_info(name, TensorProto.FLOAT, self.shape(i)))

        graph = helper.make_graph(self.nodes, "palm_detection_full", inputs, outputs,
                                  initializer=list(self.inits.values()))
        model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", OPSET)],
                                  producer_name="aspicio tools/palm-detector/convert_palm.py")
        model.ir_version = 8  # readable by any ONNX Runtime from 1.10 on
        onnx.checker.check_model(model, full_check=True)
        return model

    def op_DEQUANTIZE(self, op, ins, out):
        self.consts[out] = self.const(ins[0]).astype(np.float32)

    def op_CONV_2D(self, op, ins, out):
        o = self.options(op, tflite.Conv2DOptions)
        w = self.const(ins[1]).astype(np.float32)  # O H W I
        b = self.const(ins[2]).astype(np.float32)
        x = self.names[ins[0]]
        _, h, wd, _ = self.shape(ins[0])
        kh, kw = w.shape[1], w.shape[2]
        s = (o.StrideH(), o.StrideW())
        d = (o.DilationHFactor(), o.DilationWFactor())
        pads = self.same_pads((h, wd), (kh, kw), s, d) if o.Padding() == tflite.Padding.SAME else [0, 0, 0, 0]
        y = self.node("Conv", [x, self.add_init(w.transpose(0, 3, 1, 2), "w"), self.add_init(b, "b")], "conv",
                      kernel_shape=[kh, kw], strides=list(s), dilations=list(d), pads=pads)
        self.names[out] = self.activation(y, o.FusedActivationFunction())

    def op_DEPTHWISE_CONV_2D(self, op, ins, out):
        o = self.options(op, tflite.DepthwiseConv2DOptions)
        w = self.const(ins[1]).astype(np.float32)  # 1 H W C*M
        b = self.const(ins[2]).astype(np.float32)
        x = self.names[ins[0]]
        _, h, wd, c = self.shape(ins[0])
        kh, kw, cm = w.shape[1], w.shape[2], w.shape[3]
        s = (o.StrideH(), o.StrideW())
        d = (o.DilationHFactor(), o.DilationWFactor())
        pads = self.same_pads((h, wd), (kh, kw), s, d) if o.Padding() == tflite.Padding.SAME else [0, 0, 0, 0]
        wo = w.reshape(kh, kw, cm).transpose(2, 0, 1)[:, None, :, :]  # C*M 1 H W
        y = self.node("Conv", [x, self.add_init(wo, "dw"), self.add_init(b, "b")], "dwconv",
                      kernel_shape=[kh, kw], strides=list(s), dilations=list(d), pads=pads, group=c)
        self.names[out] = self.activation(y, o.FusedActivationFunction())

    def op_PRELU(self, op, ins, out):
        alpha = self.const(ins[1]).astype(np.float32).reshape(-1)
        a = self.add_init(alpha.reshape(-1, 1, 1), "alpha")
        self.names[out] = self.node("PRelu", [self.names[ins[0]], a], "prelu")

    def op_ADD(self, op, ins, out):
        o = self.options(op, tflite.AddOptions)
        y = self.node("Add", [self.names[ins[0]], self.names[ins[1]]], "add")
        self.names[out] = self.activation(y, o.FusedActivationFunction())

    def op_MAX_POOL_2D(self, op, ins, out):
        o = self.options(op, tflite.Pool2DOptions)
        _, h, wd, _ = self.shape(ins[0])
        k = (o.FilterHeight(), o.FilterWidth())
        s = (o.StrideH(), o.StrideW())
        pads = self.same_pads((h, wd), k, s) if o.Padding() == tflite.Padding.SAME else [0, 0, 0, 0]
        y = self.node("MaxPool", [self.names[ins[0]]], "maxpool", kernel_shape=list(k), strides=list(s), pads=pads)
        self.names[out] = self.activation(y, o.FusedActivationFunction())

    def op_PAD(self, op, ins, out):
        p = self.const(ins[1]).astype(np.int64)  # rank x 2, NHWC
        if len(self.shape(ins[0])) == 4:
            p = p[NHWC_TO_NCHW]
        pads = np.concatenate([p[:, 0], p[:, 1]])
        self.names[out] = self.node("Pad", [self.names[ins[0]], self.add_init(pads, "pads")], "pad", mode="constant")

    def op_RESIZE_BILINEAR(self, op, ins, out):
        o = self.options(op, tflite.ResizeBilinearOptions)
        if o.AlignCorners():
            mode = "align_corners"
        elif o.HalfPixelCenters():
            mode = "pytorch_half_pixel"
        else:
            mode = "asymmetric"
        n, _, _, c = self.shape(ins[0])
        oh, ow = [int(v) for v in self.const(ins[1])]
        sizes = self.add_init(np.array([n, c, oh, ow], np.int64), "sizes")
        self.names[out] = self.node("Resize", [self.names[ins[0]], "", "", sizes], "resize",
                                    mode="linear", coordinate_transformation_mode=mode)

    def op_RESHAPE(self, op, ins, out):
        x = self.names[ins[0]]
        if len(self.shape(ins[0])) == 4:  # back to TFLite's element order first
            x = self.node("Transpose", [x], "to_nhwc", perm=NCHW_TO_NHWC)
        target = self.add_init(np.array(self.shape(out), np.int64), "shape")
        self.names[out] = self.node("Reshape", [x, target], "reshape")

    def op_CONCATENATION(self, op, ins, out):
        o = self.options(op, tflite.ConcatenationOptions)
        rank = len(self.shape(out))
        axis = o.Axis() % rank
        if rank == 4:
            axis = NHWC_TO_NCHW.index(axis)  # NHWC axis -> its position in NCHW
        y = self.node("Concat", [self.names[i] for i in ins], "concat", axis=axis)
        self.names[out] = self.activation(y, o.FusedActivationFunction())


def check(tflite_path, onnx_path):
    import onnxruntime as ort
    from ai_edge_litert.interpreter import Interpreter

    interp = Interpreter(model_path=tflite_path)
    interp.allocate_tensors()
    tin = interp.get_input_details()[0]
    touts = {d["name"]: d["index"] for d in interp.get_output_details()}
    sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    worst = 0.0
    for trial in range(4):
        if trial < 2:
            x = rng.random((1, 192, 192, 3), dtype=np.float32)
        else:  # smooth, image-like input
            yy, xx = np.mgrid[0:192, 0:192] / 191.0
            x = np.stack([yy, xx, (yy + xx) / 2], -1)[None].astype(np.float32) * (0.5 + 0.25 * trial)
        interp.set_tensor(tin["index"], x)
        interp.invoke()
        got = dict(zip([o.name for o in sess.get_outputs()], sess.run(None, {"input_1": x})))
        for name, idx in touts.items():
            ref = interp.get_tensor(idx)
            diff = float(np.abs(ref - got[name]).max())
            worst = max(worst, diff)
            print(f"  trial {trial} {name}: max |tflite - onnx| = {diff:.2e} (range {ref.min():.1f}..{ref.max():.1f})")
    print(f"worst difference {worst:.2e}")
    return worst


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()
    model = Converter(args.src).convert()
    data = model.SerializeToString()
    with open(args.dst, "wb") as f:
        f.write(data)
    for path in (args.src, args.dst):
        print(f"{path}: {hashlib.sha256(open(path, 'rb').read()).hexdigest()}")
    if args.check and check(args.src, args.dst) > 1e-3:
        sys.exit("ONNX output differs from the TFLite model")


if __name__ == "__main__":
    main()
