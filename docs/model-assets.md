# OpenRadian 手机端模型资源

[Android README](../README.zh-CN.md) · [RV1126B 相机端权重](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)

普通 APK 构建直接使用仓库中 `app/src/main/assets/clip/` 的资源。只有重新导出模型或编辑默认词条时，才需要运行下列脚本。端侧相机的 RKNN 文件按固件说明单独部署。

| APK 资源 | 来源和用途 |
| --- | --- |
| `text_encoder.onnx`、`bpe_simple_vocab_16e6.txt` | Apple MobileCLIP2-S0 DFNDR-2B 的文本编码器与 OpenCLIP 分词表。生成 512 维向量 |
| `presets.json`、`presets.bin` | 由 `tools/clip_presets.txt` 生成的预设词和向量 |
| `translation/encoder.onnx`、`translation/decoder.onnx`、`translation/pieces.tsv` | Helsinki-NLP OPUS-MT 蒸馏模型，用于离线中文转英文 |

## 重新导出 MobileCLIP 文本资源

在 Python 环境中安装支持 `MobileCLIP2-S0` 的 OpenCLIP，并安装 PyTorch、NumPy、ONNX 和 ONNX Runtime。从 Android 仓库根目录运行下方命令。脚本通过 OpenCLIP 的 `dfndr2b` 预训练标识下载或复用缓存的检查点，同时生成 Kotlin 单测所用的向量样例。适用条款见 Apple 模型卡。[Apple 模型卡和权重文件](https://huggingface.co/apple/MobileCLIP2-S0)

```sh
python tools/export_clip_text.py --work build/clip-export
```

RV1126B 的图像编码器和 Android 的文本编码器使用同一检查点。若更换检查点，应更换两端产物并校验模型宣告的向量空间。当前协议标识为 `mobileclip2-s0-dfndr2b-v1`。

## 重新导出离线翻译

安装 PyTorch、`transformers==4.57.6`、SentencePiece、ONNX、ONNX Runtime 和 `huggingface_hub`。从上游指定版本下载并导出。生成的文件放回 APK 资源目录，保留既有 `LICENSE.txt` 和 `NOTICE.txt`。[OPUS-MT 模型与许可](https://huggingface.co/Helsinki-NLP/opus-mt_tiny_zho-eng)

```sh
hf download Helsinki-NLP/opus-mt_tiny_zho-eng \
  --revision 4ee3a9342aae4ca6fbae82c930b5dccff5dd68dd \
  --local-dir build/opus-mt-tiny
python tools/export_clip_translation.py build/opus-mt-tiny \
  app/src/main/assets/clip/translation
gradle :app:testDebugUnitTest :app:assembleDebug
```

验收时在手机输入中文和英文搜索词，确认翻译、向量同步和板端事件均正常。临时替换资源时保留已验证的模型和测试向量，便于回滚。
