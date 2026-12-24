#!/usr/bin/env python3
"""Offline W8A16 QDQ conversion and held-out comparison; never called by Gradle.

Dependencies: onnx==1.19.1 onnxruntime==1.24.4 numpy==2.5.5 Pillow==13.0.0.
Pass a directory with the 24 numbered Kodak PNGs; dataset is not bundled.
"""
import argparse
from pathlib import Path
from tempfile import TemporaryDirectory
from collections import Counter

import numpy as np
import onnx
import onnxruntime as ort
from PIL import Image
from onnxruntime.quantization import CalibrationDataReader, CalibrationMethod, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config
from onnxruntime.quantization.shape_inference import quant_pre_process


def crops(path):
    image = Image.open(path).convert("RGB")
    for factor in (1, 2):
        w, h = image.size
        scaled = image.resize((w // factor, h // factor), Image.Resampling.BICUBIC)
        w, h = scaled.size
        assert min(w, h) >= 256
        crop = scaled.crop(((w - 256) // 2, (h - 256) // 2, (w + 256) // 2, (h + 256) // 2))
        yield np.ascontiguousarray((np.array(crop, dtype=np.float32) / 255).transpose(2, 0, 1)[None])


class Reader(CalibrationDataReader):
    def __init__(self, samples):
        self.samples = samples
        self.rewind()

    def rewind(self):
        self.iterator = iter(self.samples)

    def get_next(self):
        sample = next(self.iterator, None)
        return None if sample is None else {"input": sample}


def convert(source, output, image_dir):
    images = sorted(image_dir.glob("*.png"))
    assert len(images) == 24, "Expected the 24 numbered Kodak photos"
    calibration = [crop for i, p in enumerate(images) if i % 4 != 3 for crop in crops(p)]
    test = [crop for i, p in enumerate(images) if i % 4 == 3 for crop in crops(p)]
    for value in (0., .03, .1, .5, .9, 1.):
        calibration.append(np.full((1, 3, 256, 256), value, dtype=np.float32))
    with TemporaryDirectory() as directory:
        named, preprocessed = Path(directory) / "named.onnx", Path(directory) / "pre.onnx"
        model = onnx.load(source)
        for node in model.graph.node:
            if not node.name:
                node.name = node.op_type + "_" + node.output[0]
        onnx.save(model, named)
        quant_pre_process(named, preprocessed, skip_optimization=True)
        config = get_qnn_qdq_config(
            preprocessed, Reader(calibration), activation_type=QuantType.QUInt16,
            weight_type=QuantType.QInt8, per_channel=True, weight_symmetric=True,
            calibrate_method=CalibrationMethod.MinMax, calibration_providers=["CPUExecutionProvider"],
        )
        quantize(preprocessed, output, config)
    quantized = onnx.load(output)
    onnx.checker.check_model(quantized)
    original_ops = Counter(n.op_type for n in onnx.load(source).graph.node)
    quantized_ops = Counter(n.op_type for n in quantized.graph.node if n.op_type not in ("QuantizeLinear", "DequantizeLinear"))
    assert quantized_ops == original_ops, "SPAN operation graph changed"
    print("QDQ", output.stat().st_size, quantized_ops)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    baseline = ort.InferenceSession(str(source), sess_options=options, providers=["CPUExecutionProvider"])
    candidate = ort.InferenceSession(str(output), sess_options=options, providers=["CPUExecutionProvider"])
    metrics = []
    for sample in test:
        a = np.clip(baseline.run(None, {"input": sample})[0], 0, 1)[:, :, 24:-24, 24:-24]
        b = np.clip(candidate.run(None, {"input": sample})[0], 0, 1)[:, :, 24:-24, 24:-24]
        assert np.isfinite(b).all()
        error = np.abs(a - b)
        metrics.append((-10 * np.log10(np.mean(error * error)), np.mean(error) * 255))
    print("Mean PSNR, MAE/255:", np.mean(metrics, axis=0))
    print("Worst PSNR:", min(row[0] for row in metrics))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("kodak_dir", type=Path)
    args = parser.parse_args()
    convert(args.source, args.output, args.kodak_dir)
