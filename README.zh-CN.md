# OpenRadian Android

[English](README.md) · [手机端模型资源](docs/model-assets.md) · [RV1126B 权重下载与安装](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)

OpenRadian 是 Radian 相机的 Android 客户端。手机直接访问相机预览、拍照、录制 MP4，并接收板端推理结果。

## 手机怎么连接

| 相机 | 默认热点地址 | 支持 |
| --- | --- | --- |
| KICKPI K12S-C / RV1126B / IMX415 | `10.42.0.1` | OpenRadian 1.2.0、Radian 1.2 发现和控制、硬解取景 |
| LicheeRV Nano / SG2002 | `192.168.88.1` | 既有设备配置与旧版 AI 清单查询 |

1. 在 **Wi-Fi settings** 中连接相机热点。Android 提示热点没有互联网时选择继续使用。
2. 回到 OpenRadian 选择 RV1126B 硬件配置，或点击 **Scan network**。同一路由器下也可以在设置里手动填写板卡 IPv4 地址。
3. 点击 **Open viewfinder**。打开 AI 区域、选模型并开启推理。可选模型和相机控制以板卡的 `GET_CAPS` 为准。

遇到视频未进入播放时，确认手机能访问板卡 IP，并退出另一台客户端上的 UDP 取景。参考固件同时向一个 UDP 视频接收端推流。手机断线或板端视频服务恢复后，App 会尝试自动接回。

## 模型装在哪

- **板卡**用 RKNN 执行 YOLO、分割、姿态、OCR、手部、表情和 CLIP 图像编码等推理。模型文件放在 RV1126B 的 `/var/lib/radian/models/`。[板端模型表与安装命令](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)
- **手机**随 APK 带 MobileCLIP2-S0 的文本编码器、分词器、常用词向量和离线中英翻译。在场景搜索里输入短语，App 把短语编码为 512 维向量并同步给相机。[手机端资源的下载和重建](docs/model-assets.md)

## 编译与安装

使用 JDK 17、Gradle 8.11.1 和 Android SDK 35。运行要求 Android 7.0 或更新版本。设备开启 USB 调试后可以通过 ADB 安装调试版。

```sh
gradle :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows 可从 PowerShell 执行相同命令。若命令行找不到 Gradle，可运行本地 Gradle 8.11.1 的 `bin\gradle.bat`。覆盖升级需要与已安装应用相同的签名。签名不同应先确认应用内照片和录像已导出，再决定安装方式。

## 实机验收范围

K12S-C 已验证单热点 1080p30 UDP 取景、拍照、MP4 录像和视频服务恢复后的自动复播。YOLO11n 与 MobileCLIP 已验证推理事件到达手机。其它模型根据相机能力动态显示。
