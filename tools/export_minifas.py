"""Export the pinned upstream MiniFASNetV2 to the Android FP32 ONNX asset.

Use PyTorch 2.8.0+cpu and ONNX 1.23.2. Supply the two upstream files from
https://github.com/minivision-ai/Silent-Face-Anti-Spoofing/tree/b6d5f04ad78778917853b25c778acef6d5626d15
"""

import argparse
from hashlib import sha256
from pathlib import Path
from runpy import run_path

import onnx
import torch


REVISION = "b6d5f04ad78778917853b25c778acef6d5626d15"
NETWORK_SHA256 = "e498c4ec5e1ddfaba62b941a126c19d65aa564999f3309661fe43ee8bf38acd7"
WEIGHTS_SHA256 = "a5eb02e1843f19b5386b953cc4c9f011c3f985d0ee2bb9819eea9a142099bec0"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("network", type=Path, help="Upstream src/model_lib/MiniFASNet.py")
    parser.add_argument("weights", type=Path, help="Upstream 2.7_80x80_MiniFASNetV2.pth")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    for path, expected in ((args.network, NETWORK_SHA256), (args.weights, WEIGHTS_SHA256)):
        if sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError(f"Unexpected SHA-256 for {path}")

    torch.set_num_threads(1)
    model = run_path(str(args.network))["MiniFASNetV2"](conv6_kernel=(5, 5))
    weights = torch.load(args.weights, map_location="cpu", weights_only=True)
    model.load_state_dict({key.removeprefix("module."): value for key, value in weights.items()})
    model.eval()
    with torch.inference_mode():
        torch.onnx.export(
            model, torch.zeros((1, 3, 80, 80)), args.output,
            input_names=["bgr"], output_names=["logits"], opset_version=13, dynamo=False,
        )
    graph = onnx.load(args.output)
    onnx.helper.set_model_props(graph, {
        "upstream": "minivision-ai/Silent-Face-Anti-Spoofing",
        "revision": REVISION,
        "weights": "2.7_80x80_MiniFASNetV2.pth",
        "weights_sha256": WEIGHTS_SHA256,
        "network_sha256": NETWORK_SHA256,
        "conversion": f"PyTorch {torch.__version__} eval to FP32 ONNX opset 13",
        "input": "BGR NCHW uint8 pixel values cast to float32",
        "live_index": "1",
        "license": "Apache-2.0",
    })
    onnx.checker.check_model(graph, full_check=True)
    onnx.save(graph, args.output)
    print(sha256(args.output.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
