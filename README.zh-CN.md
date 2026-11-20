# OpenRadian Android

[English](README.md) · [手机端模型资源](docs/model-assets.md) · [RV1126B 权重下载与安装](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)

OpenRadian 是 Radian 相机的 Android 客户端。手机直接访问相机预览、拍照、录制 MP4，并接收板端推理结果。

![OpenRadian 连接 RV1126B，1440p 取景与板端 YOLO11n 同时运行](docs/images/rv1126b-live.jpg)

*OpenRadian 1.3.0 真机截图。画面由 K12S-C 的 IMX415 经 MPP 编码，通过相机热点实时传给手机。YOLO11n 在板端运行。* [设备页截图](docs/images/rv1126b-device.jpg) · [实机数据与复测](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/benchmark.md)

## 手机怎么连接

| 相机 | 默认热点地址 | 支持 |
| --- | --- | --- |
| KICKPI K12S-C / RV1126B / IMX415 | `10.42.0.1` | Radian 1.2 发现和控制、硬解取景、板端 AI |
| LicheeRV Nano / SG2002 | `192.168.88.1` | 既有设备配置与旧版 AI 清单查询 |

1. 在 **Wi-Fi settings** 中连接相机热点。Android 提示热点没有互联网时选择继续使用。
2. 回到 OpenRadian 选择 RV1126B 硬件配置，或点击 **Scan network**。同一路由器下也可以在设置里手动填写板卡 IPv4 地址。
3. 点击 **Open viewfinder**。打开 AI 区域、选模型并开启推理。可选模型和相机控制以板卡的 `GET_CAPS` 为准。

遇到视频未进入播放时，确认手机能访问板卡 IP，并退出另一台客户端上的 UDP 取景。参考固件同时向一个 UDP 视频接收端推流。手机断线或板端视频服务恢复后，App 会尝试自动接回。

### 接入另一款 Radian 相机

在设备页通过发现或手动地址连接。App 读取 `GET_CAPS`，确认相机提供 H.264 和 `udp-ts` 后再打开取景。选择模型时，App 原样发送设备公布的 ID。分类、姿态、分割、文字和场景搜索等结果按任务类型绘制。设备声明了相应 AI 命令时，界面才开放选择、开关、性能档或阈值控制。v1.1/v1.2 继续使用既有能力字段，旧版可从 `AI LIST` 读取清单。

`Model catalog` 会依次读取设备声明的 `GET_MODELS` 分页。**Ready** 可直接选择，**Setup required** 需要先在板端安装。接入新硬件时只需要在产品端实现协议并公布能力，手机端的模型选择器和任务渲染器可以继续使用。 [Radian 1.3 接入规则](https://github.com/tianrking/radian-protocol/blob/main/spec/v1.3.md)

![OpenRadian 从 RV1126B 查询 Radian 1.3 模型目录，显示已安装的 ResNet-50 和场景运动检测](docs/images/rv1126b-model-catalog.jpg)

OpenRadian 1.5 已在 RV1126B 和使用自定义模型 ID 的协议模拟设备上联调。模拟设备公布 `vendor-motion-x`，手机完成按 ID 选择、订阅和事件接收，并按设备声明使用 AI 开关。[模拟设备能力样例](https://github.com/tianrking/radian-protocol/blob/main/fixtures/generic-v13-caps.json) · [RV1126B 实时分类截图](docs/images/rv1126b-resnet-preview.jpg)

## 水下照片校色

在 **相册** 打开照片，点 **取中性色**，再点与主体光照相近的灰色或白色区域。用 **查看原片** 比较。点 **导出校色副本** 后，系统相册 `DCIM/OpenDive` 会收到全分辨率的 `_Aqua.jpg`，原片仍保留。混合光源下可以换一个取样点。校色在手机本地完成，适用于相册里不同 Radian 设备拍摄的照片。

[Android 13 真机截图](docs/images/underwater-white-balance.jpg) · [美国 NOAA 水下样片](https://commons.wikimedia.org/wiki/File:NOAA_scuba_diver_surveying_bleached_corals.jpg)

预览和 JPEG 导出共用同一色彩矩阵。用真机对 NOAA 样片取样、对比、导出后，副本保留 960 × 632，原图 SHA-256 与导出前一致。实时取景和 MP4 采用相机当前色彩设置。录像高光以收到检测事件时最新写入的 MP4 视频帧作为跳转位置，没有标记时也可手动导出 15 秒片段。

## 手势骨架对齐

OpenRadian 1.6.1 使用解码器报告的已渲染帧 PTS 匹配手势骨架。相机通过 `frame_pts_90k` 提供采集时间，骨架坐标以可见预览为准。缺少相近结果或渲染回调迟到时，应用清除骨架。旧版相机仍能发送无 PTS 的事件。 [RV1126B 裁切和时间戳实测](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/gesture-alignment.md)

## 代码架构

| 模块 | 职责 |
| --- | --- |
| `WifiNetworkBinder`、`HomeActivity` | 将相机流量绑定到 Wi-Fi，发现同一 IPv4 网段的设备 |
| `OpenDiveStreamClient`、`DeviceCapabilities` | 协商传输、解析命令能力，读取已装模型和分页目录 |
| `CameraModelPicker`、`AiOverlayView` | 选择设备公布的模型，按任务类型绘制事件 |
| `TsDemuxer`、`PreviewFrameQueue`、`H264HardwarePlayer` | 提取 H.264 访问单元，控制待解码帧，交给 MediaCodec |
| `Mp4Recorder`、`MediaStoreHelper` | 写入 MP4、管理录像和照片 |

取景和录制各自接收 TS 解复用后的访问单元。OpenRadian 1.3.0 的取景队列最多积压四帧。队列过载时丢弃旧参考链并等待新的 IDR 继续播放。取景器分别显示 TS 连续计数缺口（**Lost**）和解码队列丢帧（**Queue drops**）。AI 叠加层在界面繁忙时保留最新结果，AI 面板显示实测推理耗时。

OpenRadian 1.4.0 将视频 PTS 映射到手机单调时钟，按时间提交给 SurfaceView。目标提前量为 20 ms，单帧请求的提前量上限为 42 ms。遇到断流或时间戳跳变时重新同步，MP4 继续使用录制路径的时间戳。

OpenRadian 1.5.1 在建立和恢复取景时，会向支持订阅的相机重新登记 AI 接收端口。结果到达后按屏幕刷新节奏绘制叠加层，顶部推理耗时最多每秒更新四次。超过 1.2 秒未收到新结果时清除旧骨架和检测框。

在 RV1126B 上停止视频会话并将 AI 订阅指到测试端口。1.5.0 的视频恢复后，观察窗口内手机仍未收到 AI 事件。1.5.1 连续三次自动接回手势事件，从触发到手机日志记录新事件为 1.18–2.66 秒。另在同一手机上回放真实 21 点结果，确认停止发送后画面上的旧骨架消失。

Android 13、60 Hz 手机，以 1080p30 和手势并行采样约 30 秒。1.5.0 实际上屏为 29.01 fps，间隔 p95 为 50.14 ms。1.5.1 为 28.95 fps、50.23 ms。[16 项板端视频和 AI 事件率](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/benchmark.md#16-项切换时的-1080p-实测)

打开取景器后，可以在已连接 ADB 的电脑上直接采样视频图层。用同一手机、相机档位和场景比较帧间隔 p95、p99，以及各刷新周期的占比。工具读取 SurfaceFlinger 的实际上屏时间。

~~~sh
python tools/check-preview-cadence.py --seconds 35 --report preview-cadence.json
~~~

同一台 Android 13、60 Hz 手机通过相机热点进行 1080p 对照测试，每版约采样 37 秒。间隔两个刷新周期（约 33 ms）的占比由 **70.0% 提到 84.2%**，实际上屏间隔 p95 由 **66.5 ms 降到 50.4 ms**。镜头到屏幕的光学延迟需单独测量。

开启 YOLO11n 后，另测 55 秒 1080p，实际上屏为 29.08 fps，帧间隔 p95 为 50.3 ms。App 提交的解码帧为 30.01 fps，TS 连续计数缺口和解码队列丢帧均为 0。同一热点的 1440p 档抽测 30 秒，实际上屏为 28.75 fps，帧间隔 p95 为 66.7 ms。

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

K12S-C 参考板与 Android 13 手机通过相机单热点联调。2560×1440 取景采样 140.7 秒，平均 29.86 fps，TS 连续计数缺口与解码队列丢帧均为 0。同一会话收到板端 YOLO11n 结果，并保存了 1440p JPEG 和 H.264 MP4。[实机数据与复测指令](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/benchmark.md)
