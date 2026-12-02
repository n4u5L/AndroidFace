"""Derive the Android model from the original SCRFD asset. Requires onnx."""

from hashlib import sha256
from pathlib import Path

import onnx
from onnx import TensorProto, helper


def nearest_resize_nodes(node):
    """Implement opset 11 asymmetric/floor nearest resize with integer indices."""
    attributes = {attr.name: helper.get_attribute_value(attr) for attr in node.attribute}
    if (attributes["mode"], attributes["coordinate_transformation_mode"],
            attributes["nearest_mode"]) != (b"nearest", b"asymmetric", b"floor"):
        raise ValueError(f"Unexpected resize semantics in {node.name}")
    source, _, _, target_sizes = node.input
    prefix = node.name + "_nearest_"
    shape = prefix + "shape"
    yield helper.make_node("Shape", [source], [shape], name=shape)
    for axis, name in [(2, "height"), (3, "width")]:
        axis_value = "androidface_axis_" + str(axis)
        original = prefix + name + "_source"
        target = prefix + name + "_target"
        positions = prefix + name + "_positions"
        scaled = prefix + name + "_scaled"
        indices = prefix + name + "_indices"
        yield helper.make_node("Gather", [shape, axis_value], [original], name=original)
        yield helper.make_node("Gather", [target_sizes, axis_value], [target], name=target)
        yield helper.make_node("Range", ["androidface_zero", target, "androidface_one"],
                               [positions], name=positions)
        yield helper.make_node("Mul", [positions, original], [scaled], name=scaled)
        yield helper.make_node("Div", [scaled, target], [indices], name=indices)
        output = prefix + "rows" if axis == 2 else node.output[0]
        yield helper.make_node("Gather", [source, indices], [output], name=prefix + name, axis=axis)
        source = output


root = Path(__file__).resolve().parents[1]
original = root / "scrfd_500m_kps.onnx"
destination = root / "app/src/main/assets/scrfd_500m_kps_dynamic.onnx"
expected = "5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a"
contents = original.read_bytes()
if sha256(contents).hexdigest() != expected:
    raise ValueError(f"Unexpected SCRFD source checksum: {original}")

model = onnx.load_model_from_string(contents)
dimensions = model.graph.input[0].type.tensor_type.shape.dim
dimensions[2].dim_param = "height"
dimensions[3].dim_param = "width"
heads = {
    "443": 8, "446": 8, "449": 8,
    "468": 16, "471": 16, "474": 16,
    "493": 32, "496": 32, "499": 32,
}
if set(heads) != {output.name for output in model.graph.output}:
    raise ValueError("Unexpected SCRFD outputs")
for output in model.graph.output:
    output.type.tensor_type.shape.dim[0].dim_param = f"anchors_{heads[output.name]}"

# The Android XNNPACK capability check can abort on opset 11 Resize's empty
# scales initializer. Keep the target dimensions and exact nearest indices.
# https://github.com/microsoft/onnxruntime/issues/32298
nodes = []
rewrites = 0
for node in model.graph.node:
    if node.op_type == "Resize":
        nodes.extend(nearest_resize_nodes(node))
        rewrites += 1
    else:
        nodes.append(node)
if rewrites != 2:
    raise ValueError("Unexpected number of SCRFD resize nodes")
model.graph.ClearField("node")
model.graph.node.extend(nodes)
feeds = {name for node in nodes for name in node.input}
initializers = [tensor for tensor in model.graph.initializer if tensor.name in feeds]
model.graph.ClearField("initializer")
model.graph.initializer.extend(initializers)
model.graph.initializer.extend(
    helper.make_tensor("androidface_" + name, TensorProto.INT64, [], [value])
    for name, value in [("zero", 0), ("one", 1), ("axis_2", 2), ("axis_3", 3)]
)
onnx.checker.check_model(model)
destination.parent.mkdir(parents=True, exist_ok=True)
onnx.save(model, destination)
