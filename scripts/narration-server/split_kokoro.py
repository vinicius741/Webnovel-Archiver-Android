#!/usr/bin/env python3
"""Cuts sherpa-onnx's Kokoro v1.0 export into what the server's fast path runs.

    split_kokoro.py MODEL.onnx OUT_DIR

Kokoro's generator (the last stage, which turns features into sound) is most of the work. The fast
path runs that part with code made for the processor, and everything else at full precision as before
(see src/fast.rs and docs/tts/remote-narration-servers.md):

- front.onnx: everything up to the generator's "trunk" (text encoder, durations, pitch, the harmonic
  source with its random numbers). sherpa-onnx runs it as if it were the whole model, so
  pronunciation, sentence splitting and voices stay sherpa-onnx's. Its one output, named "audio" as
  sherpa-onnx expects, carries the trunk's inputs instead of sound:
  [MAGIC, L, T, har (22 x L), x (512 x T), style (128)].
- generator.bin: the weights of the rest, which src/generator.rs computes itself. It holds
  GENERATOR_MAGIC, the tensor count, then each tensor's name length, name, rank, dimensions (uint32)
  and float32 values, all little-endian.

Needs `onnx` and `numpy`. setup.sh runs it; FORMAT must match FORMAT in src/fast.rs.
"""

import os
import struct
import sys

import numpy as np
import onnx
from onnx import AttributeProto, TensorProto, helper, numpy_helper

FORMAT = "1 native"
MAGIC = 7654321.0

HAR = "/decoder/generator/Concat_1_output_0"  # harmonic source, [1, 22, L]
X = "/decoder/generator/LeakyRelu_output_0"  # decoder features, [1, 512, T]
STYLE = "/Slice_2_output_0"  # the voice's style, [1, 128]
AUDIO = "audio"

GENERATOR = "/decoder/generator/"
GENERATOR_PARAMETERS = "kmodel.decoder.generator."
GENERATOR_MAGIC = b"WNAGEN1\n"
GENERATOR_TENSORS = 252


def fail(message):
    sys.exit(f"split_kokoro: {message}")


def node_inputs(node):
    """A node's inputs, including what its subgraphs (If, Loop) read from the enclosing graph."""
    names = list(node.input)
    for attribute in node.attribute:
        if attribute.type == AttributeProto.GRAPH:
            graphs = [attribute.g]
        elif attribute.type == AttributeProto.GRAPHS:
            graphs = list(attribute.graphs)
        else:
            graphs = []
        for graph in graphs:
            inner = {o for n in graph.node for o in n.output}
            inner |= {i.name for i in graph.input} | {i.name for i in graph.initializer}
            for n in graph.node:
                names += [name for name in node_inputs(n) if name not in inner]
    return names


def cut(graph, producers, inputs, outputs):
    """The nodes and initializers that compute [outputs] from [inputs], in the graph's order."""
    needed, keep, stack = set(), set(), list(outputs)
    while stack:
        name = stack.pop()
        if name in needed:
            continue
        needed.add(name)
        if name in inputs or name not in producers:
            continue
        node = producers[name]
        keep.add(id(node))
        stack += node_inputs(node)
    nodes = [node for node in graph.node if id(node) in keep]
    initializers = [init for init in graph.initializer if init.name in needed]
    return nodes, initializers


def constant(name, value):
    return helper.make_node("Constant", [], [name], value=numpy_helper.from_array(np.array(value), name))


def write_generator(graph, producers, path):
    """Writes the generator's weights, under the names PyTorch gave them."""
    nodes, initializers = cut(graph, producers, {HAR, X, STYLE}, [AUDIO])
    weights = {init.name: init for init in initializers}
    tensors = {}
    # The export folds weight normalization and renames those kernels, so take each from its node.
    for node in nodes:
        if node.op_type in ("Conv", "ConvTranspose") and len(node.input) == 3:
            name = node.name.removeprefix(GENERATOR).rsplit("/", 1)[0].replace("/", ".")
            tensors[f"{name}.weight"], tensors[f"{name}.bias"] = weights[node.input[1]], weights[node.input[2]]
    for name, init in weights.items():
        short = name.removeprefix(GENERATOR_PARAMETERS)
        if ".fc." in short or ".alpha" in short or short.startswith("stft."):
            tensors[short] = init
    if len(tensors) != GENERATOR_TENSORS:
        fail(f"expected {GENERATOR_TENSORS} tensors in the generator, found {len(tensors)}; is this sherpa-onnx's kokoro-multi-lang-v1_0?")
    with open(path, "wb") as file:
        file.write(GENERATOR_MAGIC + struct.pack("<I", len(tensors)))
        for name, init in tensors.items():
            data = numpy_helper.to_array(init).astype("<f4")
            encoded = name.encode()
            file.write(struct.pack("<I", len(encoded)) + encoded + struct.pack(f"<{data.ndim + 1}I", data.ndim, *data.shape) + data.tobytes())


def value(name, shape):
    return helper.make_tensor_value_info(name, TensorProto.FLOAT, shape)


def save(source, name, nodes, initializers, inputs, outputs, path, metadata=False):
    graph = helper.make_graph(nodes, name, inputs, outputs, initializer=initializers)
    model = helper.make_model(graph, opset_imports=list(source.opset_import), ir_version=source.ir_version)
    if metadata:
        # sherpa-onnx reads the sample rate, the voice count and more from here.
        model.metadata_props.extend(source.metadata_props)
    onnx.save(model, path)


def main():
    if len(sys.argv) != 3:
        fail("usage: split_kokoro.py MODEL.onnx OUT_DIR")
    source_path, out = sys.argv[1], sys.argv[2]
    stamp = f"{FORMAT} {os.path.getsize(source_path)}\n"
    stamp_path = os.path.join(out, "format")
    if os.path.isfile(stamp_path) and open(stamp_path).read() == stamp:
        return
    os.makedirs(out, exist_ok=True)
    if os.path.exists(stamp_path):
        os.remove(stamp_path)

    source = onnx.load(source_path)
    graph = source.graph
    producers = {name: node for node in graph.node for name in node.output}
    for name in (HAR, X, STYLE, AUDIO):
        if name not in producers:
            fail(f"{name} is not in {source_path}; is this sherpa-onnx's kokoro-multi-lang-v1_0?")

    # Front: the model's own inputs to the trunk's inputs, packed into one float vector.
    nodes, initializers = cut(graph, producers, set(), [HAR, X, STYLE])
    pack = [constant("pk/flat", np.array([-1], dtype=np.int64)), constant("pk/magic", np.array([MAGIC], dtype=np.float32)), constant("pk/axis2", np.array(2, dtype=np.int64))]
    for short, tensor in (("har", HAR), ("x", X)):
        pack.append(helper.make_node("Shape", [tensor], [f"pk/{short}_shape"]))
        pack.append(helper.make_node("Gather", [f"pk/{short}_shape", "pk/axis2"], [f"pk/{short}_len_i"], axis=0))
        pack.append(helper.make_node("Cast", [f"pk/{short}_len_i"], [f"pk/{short}_len_f"], to=TensorProto.FLOAT))
        pack.append(helper.make_node("Reshape", [f"pk/{short}_len_f", "pk/flat"], [f"pk/{short}_len"]))
        pack.append(helper.make_node("Reshape", [tensor, "pk/flat"], [f"pk/{short}_flat"]))
    pack.append(helper.make_node("Reshape", [STYLE, "pk/flat"], ["pk/style_flat"]))
    pack.append(helper.make_node("Concat", ["pk/magic", "pk/har_len", "pk/x_len", "pk/har_flat", "pk/x_flat", "pk/style_flat"], [AUDIO], axis=0))
    save(source, "front", nodes + pack, initializers, list(graph.input), [value(AUDIO, ["n"])], os.path.join(out, "front.onnx"), metadata=True)

    write_generator(graph, producers, os.path.join(out, "generator.bin"))
    # What OpenVINO ran before.
    for name in ("trunk.onnx", "tail.onnx"):
        if os.path.exists(os.path.join(out, name)):
            os.remove(os.path.join(out, name))

    with open(stamp_path, "w") as file:
        file.write(stamp)
    print(f"Kokoro v1.0 fast-path models written to {out}")


if __name__ == "__main__":
    main()
