# OpenDive Android

使用 JDK 17、Gradle 8.11.1 和 Android SDK 35。生成测试 APK 并运行 JVM 单测：

```sh
gradle :app:testDebugUnitTest :app:assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/`。

## 智能检索

进入相机图传，打开 AI 面板并选择 `零样本 (CLIP)`，再进入 `编辑检索词`。可输入中文或英文描述、选择常用词、修改或删除检索词，并设置灵敏度与画面热区。

中文先在手机上用内置的 OPUS-MT 模型翻成英文，手机再运行 MobileCLIP 文字编码并将向量同步到相机。编辑界面可查看使用的英文描述。`tools/export_clip_text.py` 和 `tools/export_clip_translation.py` 可重建模型资产。

只有相似度达到门限的词才会上报，每帧最多五个。支持 8×8 网格的相机固件可在画面上显示匹配的大致位置。`相机内置词库` 可在没有自定义词时用于搜索固件自带的类别。
