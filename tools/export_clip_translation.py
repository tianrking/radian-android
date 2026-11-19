#!/usr/bin/env python3
"""Export the offline Chinese-to-English model used by OpenDive CLIP search.

Download Helsinki-NLP/opus-mt_tiny_zho-eng at revision
4ee3a9342aae4ca6fbae82c930b5dccff5dd68dd (Apache-2.0). Pass its local directory as
MODEL and an output directory as ASSETS. Requires torch, transformers 4.57.6,
sentencepiece, onnx and onnxruntime. The app runs the two graphs with ONNX Runtime's
CPU provider; no Android translation SDK or network connection is required.

    python tools/export_clip_translation.py MODEL app/src/main/assets/clip/translation
"""

import argparse
import json
import tempfile
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import sentencepiece as spm
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from sentencepiece import sentencepiece_model_pb2 as spm_pb2
from transformers import MarianMTModel


class Encoder(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.encoder = model.model.encoder

    def forward(self, tokens):
        return self.encoder(input_ids=tokens, return_dict=False)[0]


class Decoder(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.decoder = model.model.decoder
        self.head = model.lm_head
        self.register_buffer("bias", model.final_logits_bias[0])

    def forward(self, tokens, memory):
        hidden = self.decoder(input_ids=tokens, encoder_hidden_states=memory, use_cache=False, return_dict=False)[0]
        return self.head(hidden[0, -1]) + self.bias


def export(graph, inputs, output, names, result, shapes):
    with tempfile.TemporaryDirectory() as directory:
        raw = Path(directory) / "model.onnx"
        torch.onnx.export(graph.eval(), inputs, raw, input_names=names, output_names=[result],
                          dynamic_axes=shapes, opset_version=17, dynamo=False)
        quantize_dynamic(raw, output, weight_type=QuantType.QUInt8,
                         op_types_to_quantize=["Gather", "MatMul"])
    onnx.checker.check_model(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model", type=Path)
    parser.add_argument("assets", type=Path)
    args = parser.parse_args()
    args.assets.mkdir(parents=True, exist_ok=True)
    torch.set_num_threads(4)
    model = MarianMTModel.from_pretrained(args.model, dtype=torch.float32, attn_implementation="eager").eval()
    spm_bytes = (args.model / "source.spm").read_bytes()
    assert spm_bytes == (args.model / "target.spm").read_bytes()
    vocabulary = spm_pb2.ModelProto.FromString(spm_bytes)
    ids = json.loads((args.model / "vocab.json").read_text(encoding="utf-8"))
    assert all(ids[p.piece] == i for i, p in enumerate(vocabulary.pieces))
    assert vocabulary.trainer_spec.model_type == spm_pb2.TrainerSpec.UNIGRAM
    assert (model.config.eos_token_id, model.config.decoder_start_token_id) == (0, 32000)
    with (args.assets / "pieces.tsv").open("w", encoding="utf-8", newline="\n") as out:
        for piece in vocabulary.pieces:
            out.write(f"{piece.score if piece.type == 1 else ''}\t{piece.piece}\n")

    encoder = args.assets / "encoder.onnx"
    decoder = args.assets / "decoder.onnx"
    tokens = torch.tensor([[5, 3, 0]])
    enc = Encoder(model)
    with torch.no_grad():
        memory = enc(tokens)
    export(enc, (tokens,), encoder, ["tokens"], "memory", {"tokens": {1: "source"}, "memory": {1: "source"}})
    export(Decoder(model), (torch.tensor([[32000, 5, 3]]), memory), decoder, ["tokens", "memory"], "logits",
           {"tokens": {1: "target"}, "memory": {1: "source"}})

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    enc = ort.InferenceSession(str(encoder), opts, providers=["CPUExecutionProvider"])
    dec = ort.InferenceSession(str(decoder), opts, providers=["CPUExecutionProvider"])
    tokenizer = spm.SentencePieceProcessor(model_proto=spm_bytes)
    for text in ("纠缠在一起的电线", "一只趴在岩石上的橘色小猫", "黄色的手机", "戴红色帽子的人", "红色双层巴士", "一只海龟和一条鲨鱼"):
        source = np.array([tokenizer.encode(text) + [0]], dtype=np.int64)
        memory = enc.run(None, {"tokens": source})[0]
        tokens = [32000]
        for _ in range(63):
            logits = dec.run(None, {"tokens": np.array([tokens], dtype=np.int64), "memory": memory})[0]
            next_token = int(np.argmax(logits[:32000]))
            if next_token == 0:
                break
            tokens.append(next_token)
        print(f"{text}\t{tokenizer.decode(tokens[1:])}")


if __name__ == "__main__":
    main()
