#!/usr/bin/env python3
"""Offline conversion of Qualcomm's official QuickSRNet Small 2x INT8 checkpoint.

Inputs: pinned upstream checkpoint and per-channel AIMET parameter encodings.
No PyTorch pickle execution, retraining, or Gradle-time model processing.
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

TILE = 512
SCALE = np.float32(1.0 / 255.0)
CHECKPOINT_SHA = "c44018306bac901cd64e206c54af5f447205416c28778e0ebc09bf433f66b208"
ENCODINGS_SHA = "e2e5223c7d14dfdef5ba0c36c351008a1b219e5927b84d52dcb94bb29a51063b"
LAYERS = (("cnn.0", 32, 3), ("cnn.2", 32, 32), ("cnn.4", 32, 32), ("conv_last", 12, 32))


def load(checkpoint, encodings):
    assert hashlib.sha256(checkpoint.read_bytes()).hexdigest() == CHECKPOINT_SHA
    assert hashlib.sha256(encodings.read_bytes()).hexdigest() == ENCODINGS_SHA
    params = json.loads(encodings.read_text())
    result = []
    # This pinned archive contains eight little-endian contiguous float storages,
    # in order weight/bias for the four named convolution layers.
    with zipfile.ZipFile(checkpoint) as z:
        for i, (name, oc, ic) in enumerate(LAYERS):
            w = np.frombuffer(z.read(f"archive/data/{2*i}"), dtype="<f4").reshape(oc, ic, 3, 3)
            b = np.frombuffer(z.read(f"archive/data/{2*i+1}"), dtype="<f4").reshape(oc)
            es = params[name + ".weight"]
            assert len(es) == oc and all(e["bitwidth"] == 8 and e["offset"] == -128 for e in es)
            scales = np.array([e["scale"] for e in es], dtype=np.float32)
            qw = np.clip(np.rint(w / scales[:, None, None, None]), -128, 127).astype(np.int8)
            bs = scales * SCALE
            qb = np.rint(b / bs).astype("<i4")
            result.append((w, b, qw, qb, scales))
    return result


def convert(layers, out, packed, tile=TILE):
    nodes, constants = [], []
    def const(name, array):
        constants.append(numpy_helper.from_array(np.asarray(array), name))
        return name
    const("pixel_scale", SCALE)
    const("pixel_zero", np.uint8(0))
    prev = "input"
    raw = bytearray(b"QSR8" + struct.pack("<III", 1, TILE, len(layers)))
    for i, (_, _, qw, qb, scales) in enumerate(layers):
        oc, ic, _, _ = qw.shape
        raw.extend(struct.pack("<II", ic, oc))
        raw.extend(scales.astype("<f4").tobytes())
        raw.extend(qw.transpose(0, 2, 3, 1).tobytes())
        raw.extend(qb.astype("<i4").tobytes())
        p = f"l{i}"
        const(p+"_w", qw); const(p+"_ws", scales)
        const(p+"_wz", np.zeros(oc, dtype=np.int8))
        const(p+"_b", qb); const(p+"_bs", scales*SCALE)
        const(p+"_bz", np.zeros(oc, dtype=np.int32))
        nodes += [
            helper.make_node("DequantizeLinear", [prev, "pixel_scale", "pixel_zero"], [p+"_x"], name=p+"_input"),
            helper.make_node("DequantizeLinear", [p+"_w", p+"_ws", p+"_wz"], [p+"_wf"], axis=0, name=p+"_weights"),
            helper.make_node("DequantizeLinear", [p+"_b", p+"_bs", p+"_bz"], [p+"_bf"], axis=0, name=p+"_bias"),
            helper.make_node("Conv", [p+"_x", p+"_wf", p+"_bf"], [p+"_y"], pads=[1,1,1,1], name=p+"_conv"),
        ]
        # ReLU1/Hardtanh [0,1] is exactly the saturating uint8 quantizer range.
        # Keep packed CRD channels; existing native 2x pixel shuffle handles them.
        prev = "output" if i == len(layers)-1 else p+"_q"
        nodes.append(helper.make_node("QuantizeLinear", [p+"_y", "pixel_scale", "pixel_zero"], [prev], name=p+"_relu1"))
    graph = helper.make_graph(nodes, "QuickSRNetSmall2xW8A8",
        [helper.make_tensor_value_info("input", TensorProto.UINT8, [1,3,tile,tile])],
        [helper.make_tensor_value_info("output", TensorProto.UINT8, [1,12,tile,tile])], constants)
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("",13)], ir_version=8,
        producer_name="Elevate QuickSRNet export")
    onnx.checker.check_model(model)
    onnx.save(model, out)
    packed.write_bytes(raw)


def specialize_qnn(source, output, batch, height, width):
    """Change only input/output static dimensions, not weights or graph operations."""
    model = onnx.load(source)
    for value, channels in [(model.graph.input[0], 3), (model.graph.output[0], 12)]:
        shape = value.type.tensor_type.shape.dim
        assert [d.dim_value for d in shape] == [1, channels, TILE, TILE]
        shape[0].dim_value, shape[2].dim_value, shape[3].dim_value = batch, height, width
    onnx.checker.check_model(model, full_check=True)
    onnx.save(model, output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("encodings", type=Path)
    parser.add_argument("onnx", type=Path)
    parser.add_argument("packed", type=Path)
    parser.add_argument("--qnn-648", type=Path, help="Optional 648 static QNN model, with identical W8A8 weights")
    parser.add_argument("--qnn-rect", type=Path, help="Benchmark-only 648×548 static QNN model")
    parser.add_argument("--qnn-batch6", type=Path, help="Benchmark-only 6×648×648 static QNN batch")
    args = parser.parse_args()
    convert(load(args.checkpoint, args.encodings), args.onnx, args.packed)
    for output, batch, height, width in [
        (args.qnn_648, 1, 648, 648),
        (args.qnn_rect, 1, 548, 648),
        (args.qnn_batch6, 6, 648, 648),
    ]:
        if output:
            specialize_qnn(args.onnx, output, batch, height, width)
