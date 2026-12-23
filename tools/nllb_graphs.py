#!/usr/bin/env python3
"""Makes the two small graph files behind offline Khmer: app/src/main/assets/nllb/{encoder,decoder}.onnx.

The app downloads the published 8-bit NLLB-200 model (Xenova/nllb-200-distilled-600M). Its decoder
graph turns the whole vocabulary table (256,206 x 1,024 numbers) into 32-bit floats for every
single word, which takes most of the time and gigabytes of memory. The graphs made here describe
the same model, with the same weights, without that step:

- They hold no weights. Every weight is a reference (file, offset, length) into the published
  .onnx files the app already has, so ONNX Runtime maps them straight from storage.
- The output layer multiplies with the 8-bit table directly, and only with the rows Khmer text can
  need (SHORTLIST below) plus the rows the app asks for per sentence, e.g. names that were said.
- The encoder also computes the decoder's cross-attention keys and values, once per sentence.
- The decoder ranks the next words itself and shuffles its cache between beam-search candidates,
  so the app only handles a few numbers per step.

Usage (Python 3.10+ with `pip install onnx numpy`):

    python tools/nllb_graphs.py MODEL_DIR app/src/main/assets/nllb

MODEL_DIR holds tokenizer.json, encoder_model_quantized.onnx and
decoder_model_merged_quantized.onnx from REVISION; their SHA-256 sums are checked.
"""
import argparse
import hashlib
import json
import math
import mmap
import os
import re
import unicodedata

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

REVISION = "261c31d1a5732c67cdd16d80e8d6088507c7ccea"
TOKENIZER = "tokenizer.json"
ENCODER = "encoder_model_quantized.onnx"
DECODER = "decoder_model_merged_quantized.onnx"
SHA256 = {
    TOKENIZER: "8ac789ad7dabea44d41537822d48c516ba358374c51813e2cba78c006e150c94",
    ENCODER: "5cde664eacba07a62f198857ec6c06e09572b1ebb77c8137f1fa99ac604a3a28",
    DECODER: "dd66608c2a4194e78f95548fa0e64f24302303698c5b09fa8e1f9e16ec00676b",
}

LAYERS, HEADS, WIDTH, HEAD = 12, 16, 1024, 64
VOCABULARY = 256_206
EOS = 2
TOP = 4  # next-word candidates returned per beam
TABLE = "model.shared.weight_merged_0"  # the vocabulary table, the same in both files
MS = "com.microsoft"  # ONNX Runtime's own operators


# --- Reading the published files -------------------------------------------------------------


def _varint(data, pos):
    value = shift = 0
    while True:
        byte = data[pos]
        pos += 1
        value |= (byte & 127) << shift
        shift += 7
        if byte < 128:
            return value, pos


def _fields(data, start, end):
    """The fields of a protobuf message: (number, value), where a byte field's value is its (start, end)."""
    pos = start
    while pos < end:
        key, pos = _varint(data, pos)
        number, kind = key >> 3, key & 7
        if kind == 0:
            value, pos = _varint(data, pos)
            yield number, value
        elif kind == 2:
            length, pos = _varint(data, pos)
            yield number, (pos, pos + length)
            pos += length
        elif kind in (1, 5):
            length = 8 if kind == 1 else 4
            yield number, (pos, pos + length)
            pos += length
        else:
            raise ValueError(f"unexpected protobuf wire type {kind}")


def _tensor(data, span):
    """(name, type, dims, offset, length) of a TensorProto; offset is None if it isn't stored as plain bytes."""
    name, kind, dims, raw = None, None, [], (None, None)
    for number, value in _fields(data, *span):
        if number == 1:
            if isinstance(value, int):
                dims.append(value)
            else:
                pos = value[0]
                while pos < value[1]:
                    dim, pos = _varint(data, pos)
                    dims.append(dim)
        elif number == 2:
            kind = value
        elif number == 8:
            name = data[value[0]:value[1]].decode()
        elif number in (4, 9) and isinstance(value, tuple):  # packed floats are laid out like raw bytes
            raw = (value[0], value[1] - value[0])
    return name, kind, dims, *raw


def tensor_locations(path):
    """Where each weight's bytes are in an .onnx file: name -> (type, dims, offset, length)."""
    with open(path, "rb") as file:
        data = mmap.mmap(file.fileno(), 0, access=mmap.ACCESS_READ)
    found = {}

    def constants(graph):
        """Large tensors kept in Constant nodes, also inside If branches (the position table)."""
        for number, node in _fields(data, *graph):
            if number != 1:
                continue
            outputs, kind, attributes = [], None, []
            for part, value in _fields(data, *node):
                if part == 2:
                    outputs.append(data[value[0]:value[1]].decode())
                elif part == 4:
                    kind = data[value[0]:value[1]].decode()
                elif part == 5:
                    attributes.append(value)
            for attribute in attributes:
                for part, value in _fields(data, *attribute):
                    if part == 6 and kind == "If":
                        constants(value)
                    elif part == 5 and kind == "Constant":
                        _, dtype, dims, offset, length = _tensor(data, value)
                        if length and length > 4096:
                            found.setdefault(outputs[0], (dtype, dims, offset, length))

    for number, graph in _fields(data, 0, len(data)):
        if number != 7:
            continue
        constants(graph)
        for part, value in _fields(data, *graph):
            if part == 5:
                name, dtype, dims, offset, length = _tensor(data, value)
                found[name] = (dtype, dims, offset, length)
    return found


def layer_weights(path):
    """Layer name -> name of its quantized weight, read from the graph's MatMulInteger nodes."""
    model = onnx.load(path)
    graphs = [model.graph] + [a.g for n in model.graph.node for a in n.attribute if a.type == onnx.AttributeProto.GRAPH]
    found = {}
    for graph in graphs:
        for node in graph.node:
            if node.op_type == "MatMulInteger":
                layer = re.sub(r"/MatMul_output_0.*", "", node.output[0]).replace("/model/", "").replace("/", ".").lstrip(".")
                found[layer] = node.input[1].removesuffix("_quantized")
    return found


# --- Building the graphs ---------------------------------------------------------------------


class Published:
    """One published .onnx file: finds its weights by layer."""

    def __init__(self, directory, name):
        path = os.path.join(directory, name)
        self.name = name
        self.tensors = tensor_locations(path)
        self.layers = layer_weights(path)

    def parameter(self, layer, kind):
        for name in (f"model.{layer}.{kind}_merged_0", f"{layer}.{kind}"):
            if name in self.tensors:
                return name
        raise KeyError(f"{layer}.{kind} in {self.name}")

    @property
    def positions(self):
        return next(n for n, t in self.tensors.items() if t[1] == [1026, WIDTH])


class Graph:
    def __init__(self):
        self.nodes, self.initializers, self.names = [], [], set()

    def op(self, kind, inputs, outputs=1, domain="", **attributes):
        """Adds a node. [outputs] is how many results it has, or their names."""
        number = len(self.nodes)
        if isinstance(outputs, int):
            outputs = [f"v{number}_{i}" for i in range(outputs)]
        elif isinstance(outputs, str):
            outputs = [outputs]
        self.nodes.append(helper.make_node(kind, inputs, outputs, name=f"{kind}_{number}", domain=domain, **attributes))
        return outputs[0] if len(outputs) == 1 else outputs

    def constant(self, value, name=None):
        value = np.asarray(value)
        name = name or f"{value.dtype}_{'x'.join(map(str, value.shape))}_{'_'.join(map(str, value.ravel()[:4]))}"
        if name not in self.names:
            self.names.add(name)
            self.initializers.append(numpy_helper.from_array(value, name))
        return name

    def weight(self, file, tensor, name=None):
        """A weight that stays where the published file has it."""
        name = name or f"{file.name.split('_')[0]}:{tensor}"
        if name not in self.names:
            self.names.add(name)
            dtype, dims, offset, length = file.tensors[tensor]
            proto = TensorProto(name=name, data_type=dtype, dims=dims, data_location=TensorProto.EXTERNAL)
            for key, value in (("location", file.name), ("offset", offset), ("length", length)):
                entry = proto.external_data.add()
                entry.key, entry.value = key, str(value)
            self.initializers.append(proto)
        return name

    # Layers. Each repeats what the published graph computes, in fewer steps.

    def _projection(self, file, layer):
        stem = file.layers[layer]
        # Zero points are all 0 in the published weights, so they are left out.
        return self.weight(file, f"{stem}_quantized"), self.weight(file, f"{stem}_scale"), self.weight(file, file.parameter(layer, "bias"))

    def linear(self, x, file, layer):
        weight, scale, bias = self._projection(file, layer)
        return self.op("DynamicQuantizeMatMul", [x, weight, scale, "", bias], domain=MS)

    def linears(self, x, file, layers):
        """Several projections of the same input: it is quantized once."""
        quantized, x_scale, x_zero = self.op("DynamicQuantizeLinear", [x], 3)
        out = []
        for layer in layers:
            weight, scale, bias = self._projection(file, layer)
            out.append(self.op("MatMulIntegerToFloat", [quantized, weight, x_scale, scale, x_zero, "", bias], domain=MS))
        return out

    def norm(self, x, file, layer):
        inputs = [x] + [self.weight(file, file.parameter(layer, kind)) for kind in ("weight", "bias")]
        return self.op("LayerNormalization", inputs, axis=-1, epsilon=1e-5)

    def split_heads(self, x, name=1, perm=(0, 2, 1, 3)):
        """[batch, length, 1024] -> [batch, 16, length, 64] (or another order)."""
        x = self.op("Reshape", [x, self.constant(np.array([0, 0, HEADS, HEAD]))])
        return self.op("Transpose", [x], name, perm=list(perm))

    def attention(self, scores, values):
        x = self.op("MatMul", [self.op("Softmax", [scores], axis=-1), values])
        x = self.op("Transpose", [x], perm=[0, 2, 1, 3])
        return self.op("Reshape", [x, self.constant(np.array([0, 0, WIDTH]))])

    def feed_forward(self, x, file, layer):
        hidden = self.op("Relu", [self.linear(self.norm(x, file, f"{layer}.final_layer_norm"), file, f"{layer}.fc1")])
        return self.op("Add", [x, self.linear(hidden, file, f"{layer}.fc2")])

    def rows(self, table_file, ids):
        """32-bit rows of the vocabulary table for a few token ids."""
        picked = self.op("Gather", [self.table(table_file), ids])
        return self.op("DequantizeLinear", [picked, self.table_scale(table_file), self.constant(np.uint8(128))])

    def table(self, file):
        return self.weight(file, f"{TABLE}_quantized", "table")

    def table_scale(self, file):
        return self.weight(file, f"{TABLE}_scale", "table_scale")

    def embed(self, ids, start, length, table_file):
        """Token embeddings plus positions, which count from 2 as in the published model."""
        words = self.op("Mul", [self.rows(table_file, ids), self.constant(np.float32(math.sqrt(WIDTH)))])
        first = self.op("Add", [start, self.constant(np.int64(2))])
        positions = self.op("Range", [first, self.op("Add", [first, length]), self.constant(np.int64(1))])
        table = self.weight(table_file, table_file.positions, "positions")
        return self.op("Add", [words, self.op("Gather", [table, positions])])

    def size(self, x, axis):
        return self.op("Squeeze", [self.op("Shape", [x], start=axis, end=axis + 1), self.constant(np.array([0]))])

    def model(self, name, inputs, outputs):
        graph = helper.make_graph(self.nodes, name, inputs, outputs, self.initializers)
        opsets = [helper.make_opsetid("", 17), helper.make_opsetid(MS, 1)]
        return helper.make_model(graph, opset_imports=opsets, ir_version=8, producer_name="tools/nllb_graphs.py")


def value(name, dtype, *shape):
    return helper.make_tensor_value_info(name, dtype, shape)


FLOAT, INT64 = TensorProto.FLOAT, TensorProto.INT64


def build_encoder(encoder, decoder):
    """input_ids [1, source] -> cross.N.key [1, 16, 64, source] and cross.N.value [1, 16, source, 64]."""
    g = Graph()
    x = g.embed("input_ids", g.constant(np.int64(0)), g.size("input_ids", 1), decoder)
    for i in range(LAYERS):
        layer = f"layers.{i}"
        q, k, v = g.linears(g.norm(x, encoder, f"{layer}.self_attn_layer_norm"), encoder, [f"{layer}.self_attn.{n}_proj" for n in "qkv"])
        scores = g.op("FusedMatMul", [g.split_heads(q), g.split_heads(k, perm=(0, 2, 3, 1))], domain=MS, alpha=1 / math.sqrt(HEAD))
        x = g.op("Add", [x, g.linear(g.attention(scores, g.split_heads(v)), encoder, f"{layer}.self_attn.out_proj")])
        x = g.feed_forward(x, encoder, layer)
    x = g.norm(x, encoder, "layer_norm")
    outputs = []
    for i in range(LAYERS):
        key, val = g.linears(x, decoder, [f"decoder.layers.{i}.encoder_attn.{n}_proj" for n in "kv"])
        g.split_heads(key, f"cross.{i}.key", perm=(0, 2, 3, 1))
        g.split_heads(val, f"cross.{i}.value")
        outputs += [value(f"cross.{i}.key", FLOAT, 1, HEADS, HEAD, "source"), value(f"cross.{i}.value", FLOAT, 1, HEADS, "source", HEAD)]
    return g.model("nllb_encoder", [value("input_ids", INT64, 1, "source")], outputs)


def build_decoder(decoder, shortlist):
    """
    One decoding step for every beam-search candidate at once.

    input_ids [beams, length]: the new tokens; beam [beams]: which row of the past each candidate
    continues; extra_ids [extra]: token ids allowed besides the shortlist (always </s>, no
    repeats); past.N.key/value [past_beams, 16, past, 64]; cross.N.key/value from the encoder.
    Returns top_ids and top_scores [beams, 4] (log-probabilities, best first) and present.N.*.
    """
    g = Graph()
    inputs = [value("input_ids", INT64, "beams", "length"), value("beam", INT64, "beams"), value("extra_ids", INT64, "extra")]
    outputs = [value("top_ids", INT64, "beams", TOP), value("top_scores", FLOAT, "beams", TOP)]
    past, length = g.size("past.0.key", 2), g.size("input_ids", 1)
    x = g.embed("input_ids", past, length, decoder)

    # A new token may not look at the ones after it (only matters for the two tokens of the first step).
    total, zero, one = g.op("Add", [past, length]), g.constant(np.int64(0)), g.constant(np.int64(1))
    own = g.op("Unsqueeze", [g.op("Range", [past, total, one]), g.constant(np.array([1]))])
    later = g.op("Greater", [g.op("Range", [zero, total, one]), own])
    mask = g.op("Where", [later, g.constant(np.float32(-1e9)), g.constant(np.float32(0))])

    scale = 1 / math.sqrt(HEAD)
    for i in range(LAYERS):
        layer = f"decoder.layers.{i}"
        q, k, v = g.linears(g.norm(x, decoder, f"{layer}.self_attn_layer_norm"), decoder, [f"{layer}.self_attn.{n}_proj" for n in "qkv"])
        cache = []
        for kind, new in (("key", k), ("value", v)):
            inputs.append(value(f"past.{i}.{kind}", FLOAT, "past_beams", HEADS, "past", HEAD))
            outputs.append(value(f"present.{i}.{kind}", FLOAT, "beams", HEADS, "total", HEAD))
            kept = g.op("Gather", [f"past.{i}.{kind}", "beam"], axis=0)
            cache.append(g.op("Concat", [kept, g.split_heads(new)], f"present.{i}.{kind}", axis=2))
        scores = g.op("FusedMatMul", [g.split_heads(q), cache[0]], domain=MS, transB=1, alpha=scale)
        attended = g.attention(g.op("Add", [scores, mask]), cache[1])
        x = g.op("Add", [x, g.linear(attended, decoder, f"{layer}.self_attn.out_proj")])

        inputs += [value(f"cross.{i}.key", FLOAT, 1, HEADS, HEAD, "source"), value(f"cross.{i}.value", FLOAT, 1, HEADS, "source", HEAD)]
        q = g.split_heads(g.linear(g.norm(x, decoder, f"{layer}.encoder_attn_layer_norm"), decoder, f"{layer}.encoder_attn.q_proj"))
        scores = g.op("FusedMatMul", [q, f"cross.{i}.key"], domain=MS, alpha=scale)
        x = g.op("Add", [x, g.linear(g.attention(scores, f"cross.{i}.value"), decoder, f"{layer}.encoder_attn.out_proj")])
        x = g.feed_forward(x, decoder, layer)
    x = g.op("Gather", [g.norm(x, decoder, "decoder.layer_norm"), g.constant(np.int64(-1))], axis=1)

    # Output layer: the shortlist's rows are picked once, when the model loads (constant folding),
    # and used as they are, in 8 bits.
    ids = g.constant(np.array(shortlist, np.int64), "shortlist")
    rows = g.op("Transpose", [g.op("Gather", [g.table(decoder), ids])], perm=[1, 0])
    listed = g.op("DynamicQuantizeMatMul", [x, rows, g.table_scale(decoder), g.constant(np.uint8(128))], domain=MS)
    extra = g.op("FusedMatMul", [x, g.rows(decoder, "extra_ids")], domain=MS, transB=1)
    # An extra id that the shortlist already has must not count twice.
    size = g.constant(np.array([VOCABULARY]))
    known = g.op("ScatterElements", [g.op("Expand", [g.constant(np.bool_(False)), size]), ids, g.op("Expand", [g.constant(np.bool_(True)), g.op("Shape", [ids])])])
    extra = g.op("Where", [g.op("Gather", [known, "extra_ids"]), g.constant(np.float32(-1e9)), extra])
    scores = g.op("LogSoftmax", [g.op("Concat", [listed, extra], axis=-1)], axis=-1)
    _, index = g.op("TopK", [scores, g.constant(np.array([TOP]))], ["top_scores", "top_index"], axis=-1)
    g.op("Gather", [g.op("Concat", [ids, "extra_ids"], axis=0), index], "top_ids")
    return g.model("nllb_decoder", inputs, outputs)


def khmer_shortlist(tokenizer_path, longest_latin=3):
    """
    SHORTLIST: the tokens Khmer text is made of. All Khmer pieces, digits, punctuation and symbols,
    and Latin pieces of up to three letters, which can spell any name or abbreviation. Longer Latin
    pieces come from the sentence itself (extra_ids).
    """
    with open(tokenizer_path, encoding="utf-8") as file:
        vocabulary = json.load(file)["model"]["vocab"]
    picked = []
    for piece, token in vocabulary.items():
        text = piece.replace("\u2581", "")
        if re.fullmatch(r"<.*>", piece):  # <s>, <pad>, </s>, <unk>
            continue
        foreign = [c for c in text if unicodedata.category(c)[0] in "LM" and not "\u1780" <= c <= "\u17ff"]
        if not foreign or (text.isascii() and len(text) <= longest_latin):
            picked.append(token)
    return sorted(picked)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("models", help="folder with the published files")
    parser.add_argument("out", help="folder to write encoder.onnx and decoder.onnx to")
    arguments = parser.parse_args()
    for name, expected in SHA256.items():
        with open(os.path.join(arguments.models, name), "rb") as file:
            if hashlib.file_digest(file, "sha256").hexdigest() != expected:
                raise SystemExit(f"{name} is not the file of revision {REVISION}")
    encoder, decoder = Published(arguments.models, ENCODER), Published(arguments.models, DECODER)
    shortlist = khmer_shortlist(os.path.join(arguments.models, TOKENIZER))
    os.makedirs(arguments.out, exist_ok=True)
    for name, model in (("encoder.onnx", build_encoder(encoder, decoder)), ("decoder.onnx", build_decoder(decoder, shortlist))):
        path = os.path.join(arguments.out, name)
        onnx.save(model, path)
        print(f"{path}: {os.path.getsize(path):,} bytes")
    print(f"shortlist: {len(shortlist):,} of {VOCABULARY:,} tokens")

    # What a phone has to download: the parts of each file the graphs use, and their checksum.
    models = [onnx.load(os.path.join(arguments.out, name), load_external_data=False) for name in ("encoder.onnx", "decoder.onnx")]
    for file in (encoder, decoder):
        ranges = used_ranges(models, file.name)
        digest = hashlib.sha256()
        with open(os.path.join(arguments.models, file.name), "rb") as data:
            for first, last in ranges:
                data.seek(first)
                digest.update(data.read(last - first + 1))
        print(f"{file.name}: bytes {ranges}, SHA-256 of those {digest.hexdigest()}")


def used_ranges(models, name, smallest_gap=16 << 20):
    """(first, last) byte positions of the file that the graphs read, joined over small gaps."""
    spans = set()
    for tensor in (t for m in models for t in m.graph.initializer):
        data = {entry.key: entry.value for entry in tensor.external_data}
        if data.get("location") == name:
            spans.add((int(data["offset"]), int(data["offset"]) + int(data["length"]) - 1))
    joined = [[0, 0]]
    for first, last in sorted(spans):
        if first - joined[-1][1] > smallest_gap:
            joined.append([first, last])
        joined[-1][1] = max(joined[-1][1], last)
    return [tuple(r) for r in joined]


if __name__ == "__main__":
    main()
