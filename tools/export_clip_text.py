#!/usr/bin/env python3
"""Build the app's open-vocabulary ("智能检索") assets from MobileCLIP2-S0.

The camera runs the image half of MobileCLIP on its NPU. The text half is far too big for the
camera (63 M parameters), so the phone turns text into a 512-number embedding and sends that.
This script produces everything the app needs for it, under app/src/main/assets/clip/:

  text_encoder.onnx                 the text encoder, about 100 MB: the token table is stored
                                    as 8-bit integers and the other weights as 16-bit floats
                                    (computed in 32 bit). Quantising the transformer weights
                                    to 8 bit was tried and distorts the embeddings too much.
  bpe_simple_vocab_16e6.txt         the tokenizer's merge table (unpacked from open_clip; the
                                    Android build would unpack and rename a .gz asset anyway)
  presets.json + presets.bin        the "常用检索词" list with ready-made embeddings, so picking
                                    a preset needs no computation on the phone
and app/src/test/resources/clip/tokenizer_vectors.{txt,json}: reference token ids and embeddings
that the unit tests compare the Kotlin tokenizer against.

Run it in the Python environment that has open_clip, torch, onnx and onnxruntime:

    python tools/export_clip_text.py            # from the Android project root

The embeddings must come from the same model the camera uses (MobileCLIP2-S0 / dfndr2b).
"""
import argparse
import base64
import gzip
import json
import os
import shutil
import struct
import time

import numpy as np
import onnx
import onnxruntime as ort
import open_clip
import torch
from onnx import TensorProto, helper, numpy_helper
from onnxruntime.quantization import QuantType, quantize_dynamic

MODEL, PRETRAINED = "MobileCLIP2-S0", "dfndr2b"
TEMPLATE = "a photo of {}"
CONTEXT = 77


class TextEncoder(torch.nn.Module):
    """tokens (1,77) int64 -> L2-normalised embedding (1,512)."""

    def __init__(self, clip_model):
        super().__init__()
        self.m = clip_model

    def forward(self, tokens):
        return self.m.encode_text(tokens, normalize=True)


def parse_presets(path):
    items = []
    for lineno, raw in enumerate(open(path, encoding="utf-8"), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = [p.strip() for p in line.split("|")]
        if len(parts) != 3 or not all(parts):
            raise ValueError(f"{path}:{lineno}: expected 'category|english prompt|中文标签'")
        items.append(tuple(parts))
    return items


def store_weights_as_float16(src_path, dst_path, min_elements=2048):
    """Keeps the computation in float32 but stores every large float32 weight as float16 with a
    Cast in front, which halves the file. The runtime folds the casts when it loads the model."""
    m = onnx.load(src_path)
    casts = []
    for init in list(m.graph.initializer):
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.size >= min_elements:
            half = numpy_helper.from_array(arr.astype(np.float16), init.name + "_f16")
            m.graph.initializer.remove(init)
            m.graph.initializer.append(half)
            casts.append(helper.make_node("Cast", [init.name + "_f16"], [init.name],
                                          to=TensorProto.FLOAT, name="cast_" + init.name))
    for node in reversed(casts):
        m.graph.node.insert(0, node)
    use_android_argmax_kernel(m)
    onnx.save(m, dst_path)
    return len(casts)


def use_android_argmax_kernel(model):
    """Pool at the EOS token using the float ArgMax kernel in ONNX Runtime Android."""
    nodes = model.graph.node
    for i in range(len(nodes) - 1, -1, -1):
        node = nodes[i]
        if node.op_type == "ArgMax" and node.input[0] == "tokens":
            # All CLIP token IDs are exactly representable as float32.
            node.input[0] = "tokens_for_pooling"
            nodes.insert(i, helper.make_node("Cast", ["tokens"], ["tokens_for_pooling"],
                                             to=TensorProto.FLOAT, name="cast_tokens_for_pooling"))
            return
    raise ValueError("expected MobileCLIP token pooling ArgMax")


def quantise_embedding(vec):
    """512 floats -> (scale, int8[512]) with vec ~= int8 * scale. This is also the wire format
    of the camera's CLIP SET command."""
    scale = float(np.max(np.abs(vec))) / 127.0
    q = np.clip(np.rint(vec / scale), -127, 127).astype(np.int8)
    return scale, q


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    root = os.path.dirname(here)
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--presets", default=os.path.join(here, "clip_presets.txt"))
    ap.add_argument("--assets", default=os.path.join(root, "app", "src", "main", "assets", "clip"))
    ap.add_argument("--test-res", default=os.path.join(root, "app", "src", "test", "resources", "clip"))
    ap.add_argument("--work", default=os.path.join(here, "out"))
    args = ap.parse_args()
    for d in (args.assets, args.test_res, args.work):
        os.makedirs(d, exist_ok=True)

    model, _, _ = open_clip.create_model_and_transforms(MODEL, pretrained=PRETRAINED)
    model.eval()
    tok = open_clip.get_tokenizer(MODEL)
    enc = TextEncoder(model).eval()

    # ---- 1. ONNX export + 8-bit weights -------------------------------------------------
    fp32_path = os.path.join(args.work, "text_encoder_fp32.onnx")
    q_path = os.path.join(args.assets, "text_encoder.onnx")
    sample = tok([TEMPLATE.format("a cat")])
    torch.onnx.export(enc, sample, fp32_path, input_names=["tokens"], output_names=["embedding"],
                      opset_version=17, do_constant_folding=True, dynamo=False)
    table_path = os.path.join(args.work, "text_encoder_table8.onnx")
    quantize_dynamic(fp32_path, table_path, weight_type=QuantType.QUInt8, op_types_to_quantize=["Gather"])
    n_half = store_weights_as_float16(table_path, q_path)
    onnx.checker.check_model(q_path)
    print(f"text encoder: fp32 {os.path.getsize(fp32_path) / 1e6:.1f} MB -> {os.path.getsize(q_path) / 1e6:.1f} MB "
          f"(8-bit token table, {n_half} weights stored as float16)")

    # ---- 2. how much does quantisation cost? ---------------------------------------------
    presets = parse_presets(args.presets)
    probe = [TEMPLATE.format(p) for _, p, _ in presets] + [
        TEMPLATE.format(s) for s in (
            "an orange kitten standing on a rock", "a red double-decker bus", "a woman in a black jacket",
            "tangled cables", "two cats lying on a pink blanket", "a diver holding a camera near a turtle",
            "a yellow submarine", "something that is not there")]
    with torch.no_grad():
        ref = np.concatenate([enc(tok([s])).numpy() for s in probe])
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    sess = ort.InferenceSession(q_path, opts, providers=["CPUExecutionProvider"])
    t0 = time.time()
    got = np.concatenate([sess.run(None, {"tokens": tok([s]).numpy()})[0] for s in probe])
    per = (time.time() - t0) / len(probe)
    cos = (ref * got).sum(1) / np.linalg.norm(got, axis=1)
    print(f"compressed vs float embedding cosine over {len(probe)} prompts: min {cos.min():.5f}, mean {cos.mean():.5f}")
    print(f"compressed encoder on this PC (4 threads): {per * 1e3:.0f} ms per prompt")
    if cos.min() < 0.999:
        raise RuntimeError("the compressed text encoder drifts too far from the float model")
    # effect on what the camera actually computes: similarity to (random but fixed) image-like directions
    rng = np.random.default_rng(0)
    probes_img = ref[rng.permutation(len(ref))[:32]] * 0.25 + rng.normal(0, 0.04, (32, ref.shape[1])).astype(np.float32)
    probes_img /= np.linalg.norm(probes_img, axis=1, keepdims=True)
    d = np.abs(ref @ probes_img.T - (got / np.linalg.norm(got, axis=1, keepdims=True)) @ probes_img.T)
    print(f"change in similarity scores caused by the compression: mean {d.mean():.5f}, max {d.max():.5f}")

    # ---- 3. tokenizer merge table --------------------------------------------------------
    vocab_src = os.path.join(os.path.dirname(open_clip.__file__), "bpe_simple_vocab_16e6.txt.gz")
    with gzip.open(vocab_src, "rb") as f:
        vocab_text = f.read()
    with open(os.path.join(args.assets, "bpe_simple_vocab_16e6.txt"), "wb") as f:
        f.write(vocab_text)
    n_lines = len(vocab_text.splitlines())
    print(f"tokenizer merge table: {n_lines} lines")

    # ---- 4. presets with ready-made embeddings (from the float model) ----------------------
    with torch.no_grad():
        emb = np.concatenate([enc(tok([TEMPLATE.format(p)])).numpy() for _, p, _ in presets]).astype(np.float32)
    with open(os.path.join(args.assets, "presets.bin"), "wb") as f:
        f.write(struct.pack("<4sIII", b"CLPP", 1, len(presets), emb.shape[1]))
        for v in emb:
            scale, q = quantise_embedding(v)
            f.write(struct.pack("<f", scale))
            f.write(q.tobytes())
    cats = []
    for c, _, _ in presets:
        if c not in cats:
            cats.append(c)
    meta = {
        "model": f"{MODEL}/{PRETRAINED}", "template": TEMPLATE, "dim": int(emb.shape[1]), "context": CONTEXT,
        "categories": cats,
        "presets": [{"cat": c, "en": p, "zh": z} for c, p, z in presets],
    }
    with open(os.path.join(args.assets, "presets.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=0)
    print(f"presets: {len(presets)} in {len(cats)} categories")

    # ---- 5. reference vectors for the Kotlin unit tests ------------------------------------
    cases = ["a photo of a cat", "A Photo of  a   Cat!", "a red double-decker bus", "it's a dog's toy",
             "hello, world... 123", "潜水员", "café naïve", "a" * 300, "",
             "x-ray of a fish; (close-up) [macro] #1 @home", "  leading and trailing  "]
    vec = []
    for s in cases:
        ids = tok([s])[0].tolist()
        with torch.no_grad():
            e = enc(tok([s])).numpy()[0]
        vec.append({"text": s, "ids": ids, "emb_head": [float(x) for x in e[:8]]})
    scale, q = quantise_embedding(emb[0])
    wire = {"scale": scale, "int8_head": [int(x) for x in q[:16]], "float_head": [float(x) for x in emb[0][:16]]}
    with open(os.path.join(args.test_res, "tokenizer_vectors.json"), "w", encoding="utf-8") as f:
        json.dump({"context": CONTEXT, "cases": vec, "wire_example": wire}, f, ensure_ascii=False)
    # The same token ids in a form the JVM unit test reads without a JSON library:
    # base64(utf-8 text) <TAB> ids separated by spaces.
    with open(os.path.join(args.test_res, "tokenizer_vectors.txt"), "w", encoding="ascii", newline=chr(10)) as f:
        for s in cases:
            ids = " ".join(str(i) for i in tok([s])[0].tolist())
            f.write(base64.b64encode(s.encode("utf-8")).decode() + chr(9) + ids + chr(10))
    print(f"reference vectors: {len(cases)} tokenizer cases")


if __name__ == "__main__":
    main()
