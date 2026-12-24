#!/usr/bin/env python3
"""Export the existing packed SPAN graph to ONNX, without changing learned parameters."""
import argparse
import struct
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper


def export(source, dest, tile=256):
    raw = Path(source).read_bytes()
    pos = 4
    def take(size):
        nonlocal pos
        value = raw[pos:pos + size]
        if len(value) != size:
            raise ValueError("truncated SPAN")
        pos += size
        return value
    def u():
        return struct.unpack("<I", take(4))[0]
    if raw[:4] != b"SPAN" or u() != 1 or u() != 256:
        raise ValueError("invalid SPAN graph")
    operand_count, op_count, in_id, out_id = [u() for _ in range(4)]
    operands = []
    for _ in range(operand_count):
        typ, rank = u(), u()
        dims = [u() for _ in range(rank)]
        size = u()
        data = take(size)
        operands.append((typ, dims, data))
    nodes, constants = [], {}
    def name(i):
        return "input" if i == in_id else "output" if i == out_id else f"v{i}"
    def scalar(i):
        typ, dims, data = operands[i]
        assert typ == 1 and not dims
        return struct.unpack("<i", data)[0]
    def tensor(i, weight=False):
        typ, dims, data = operands[i]
        if data and i not in constants:
            assert typ == 0
            a = np.frombuffer(data, dtype="<f4").reshape(dims)
            if weight:
                a = np.transpose(a, (0, 3, 1, 2)).copy()
            constants[i] = numpy_helper.from_array(a, name(i))
        return name(i)
    for _ in range(op_count):
        kind, ni, no = u(), u(), u()
        ins, outs = [u() for _ in range(ni)], [u() for _ in range(no)]
        assert no == 1
        output = [name(outs[0])]
        if kind == 0:
            x, w, bias, padding, sx, sy, activation = ins
            assert scalar(activation) == 0
            mode = {1: "SAME_UPPER", 2: "VALID"}[scalar(padding)]
            node = helper.make_node("Conv", [tensor(x), tensor(w, True), tensor(bias)],
                                    output, auto_pad=mode, strides=[scalar(sy), scalar(sx)])
        elif kind == 1:
            node = helper.make_node("Sigmoid", [tensor(ins[0])], output)
        elif kind in (2, 3, 4):
            assert len(ins) == 3 and scalar(ins[-1]) == 0
            node = helper.make_node({2: "Mul", 3: "Add", 4: "Sub"}[kind],
                                    [tensor(i) for i in ins[:-1]], output)
        elif kind == 5:
            assert scalar(ins[-1]) == 3
            node = helper.make_node("Concat", [tensor(i) for i in ins[:-1]], output, axis=1)
        else:
            raise ValueError(f"unsupported operation {kind}")
        nodes.append(node)
    assert pos == len(raw) and len(nodes) == 71
    def info(i):
        d = operands[i][1]
        assert len(d) == 4
        return helper.make_tensor_value_info(name(i), TensorProto.FLOAT, [1, d[3], tile, tile])
    graph = helper.make_graph(nodes, "LiveActionV1_SPAN_QNN", [info(in_id)], [info(out_id)],
                              list(constants.values()))
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 13)],
                              producer_name="Elevate SPAN exporter", ir_version=8)
    onnx.checker.check_model(model)
    Path(dest).parent.mkdir(parents=True, exist_ok=True)
    onnx.save(model, dest)

if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("source")
    p.add_argument("dest")
    p.add_argument("--tile", type=int, default=256)
    args = p.parse_args()
    export(args.source, args.dest, args.tile)
