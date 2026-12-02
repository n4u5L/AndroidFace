# /// script
# requires-python = "==3.12.*"
# dependencies = ["torch==2.6.0", "torchvision==0.21.0", "timm==0.9.16", "numpy==1.26.4", "onnx==1.17.0", "onnxruntime==1.21.0", "pillow==11.1.0"]
# ///
import argparse
import hashlib
import json
import platform
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import timm
import torch
from PIL import Image


SOURCE = "ba955538e06a03249ce4f6a3217a1031b44b631f"
WEIGHT_REVISION = "e710f4647ac4dde011c13f82224539d24800ab92"
WEIGHT_SHA = "5b6bac48ea660aca185be8a8ac934db2093b51259461721da53c468230bc24c9"
OPSET = 17
SOURCE_FILES = {
    "backbones/__init__.py": "f5b480e7bfa19214cc27b5fa092d2948dda444c9c3ea9edec726c02ea1f7884a",
    "backbones/timmfr.py": "5f2cec2f38c7f9c320abf12df86d7f46727e08c24e678cf668345473e5a40f12",
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def unit(rows):
    return rows / np.linalg.norm(rows, axis=1, keepdims=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--weights", type=Path, required=True)
    parser.add_argument("--assets", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--crop", type=Path, nargs="*", default=[])
    args = parser.parse_args()
    if args.weights.stat().st_size != 5_032_125 or digest(args.weights) != WEIGHT_SHA:
        raise ValueError("Unexpected Idiap weights")
    for file, expected_hash in SOURCE_FILES.items():
        if digest(args.source / file) != expected_hash:
            raise ValueError(f"Unexpected {file} for source revision {SOURCE}")
    sys.path.insert(0, str(args.source.resolve()))
    from backbones import get_model

    torch.set_num_threads(1)
    model = get_model("edgeface_xxs")
    model.load_state_dict(torch.load(args.weights, map_location="cpu", weights_only=True), strict=True)
    model.eval()
    args.assets.mkdir(parents=True, exist_ok=True)
    args.evidence.mkdir(parents=True, exist_ok=True)
    export = args.assets / "edgeface_xxs.onnx"
    generator = np.random.default_rng(60802)
    y_grid, x_grid = np.indices((112, 112))
    synthetic = np.stack((x_grid * 255 // 111, y_grid * 255 // 111, (3 * x_grid + 5 * y_grid) % 256))
    samples = [np.zeros((3, 112, 112), np.uint8), synthetic,
               generator.integers(0, 256, size=(3, 112, 112), dtype=np.uint8)]
    for crop in args.crop:
        with Image.open(crop) as image:
            if image.size != (112, 112):
                raise ValueError("Expected a consented, already aligned 112x112 crop")
            samples.append(np.asarray(image.convert("RGB")).transpose(2, 0, 1))
    inputs = [(np.asarray(sample, dtype=np.float32) / 255 - 0.5) / 0.5 for sample in samples]
    with torch.inference_mode():
        torch.onnx.export(model, torch.from_numpy(inputs[0][None]), export, opset_version=OPSET,
                          input_names=["rgb"], output_names=["embedding"], dynamo=False)
        expected = np.concatenate([model(torch.from_numpy(sample[None])).numpy() for sample in inputs])
    graph = onnx.load(export)
    onnx.checker.check_model(graph, full_check=True)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(export), options, providers=["CPUExecutionProvider"])
    assert session.get_inputs()[0].shape == [1, 3, 112, 112]
    assert session.get_outputs()[0].shape == [1, 512]
    actual = np.concatenate([session.run(["embedding"], {"rgb": sample[None]})[0] for sample in inputs])
    np.testing.assert_allclose(actual, expected, rtol=2e-4, atol=2e-5)
    np.testing.assert_allclose(unit(actual) @ unit(actual).T, unit(expected) @ unit(expected).T, atol=2e-5)
    for index, sample in enumerate(inputs):
        sample.astype("<f4").tofile(args.evidence / f"input-{index}.f32")
    expected.astype("<f4").tofile(args.evidence / "pytorch.f32")
    actual.astype("<f4").tofile(args.evidence / "desktop-ort.f32")
    model_sha = digest(export)
    (args.assets / "edgeface_xxs.sha256").write_text(model_sha + "\n", encoding="ascii")
    report = {
        "source": SOURCE, "weight_revision": WEIGHT_REVISION, "weight_sha256": WEIGHT_SHA,
        "onnx_sha256": model_sha, "python": platform.python_version(), "torch": torch.__version__,
        "timm": timm.__version__, "onnx": onnx.__version__, "ort_cpu": ort.__version__, "opset": OPSET,
        "input": "rgb [1,3,112,112] NCHW FP32", "output": "embedding [1,512] FP32",
        "operators": sorted({node.op_type for node in graph.graph.node}), "samples": len(inputs),
        "max_abs_error": float(np.max(np.abs(actual - expected))),
        "min_paired_cosine": float(np.min(np.sum(unit(actual) * unit(expected), axis=1))),
        "max_pairwise_cosine_error": float(np.max(np.abs(unit(actual) @ unit(actual).T - unit(expected) @ unit(expected).T))),
    }
    (args.evidence / "desktop.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
