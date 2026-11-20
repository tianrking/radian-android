# OpenRadian for Android

[简体中文](README.zh-CN.md) · [RV1126B model downloads and installation](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)

OpenRadian is the Android client for the [Radian device protocol](https://github.com/tianrking/radian-protocol). It connects directly to compatible cameras over the local network for live preview, capture, and on-device AI.

![OpenRadian connected to a KICKPI RV1126B camera at 2560×1440 with the on-device vision panel and YOLO11n active](docs/images/rv1126b-live.jpg)

*OpenRadian 1.3.0 on a physical Android phone, receiving 1440p H.264 over the camera hotspot with YOLO11n running on the board.* [Device screen](docs/images/rv1126b-device.jpg) · [Bench results and reproduction](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/benchmark.md)

## From connection to capture

| Screen | What you can do |
| --- | --- |
| Device | Join camera Wi-Fi, scan your local network, or enter the camera address in Settings. |
| Viewfinder | Watch the H.264 preview, take a photo, record a clip, and choose a camera AI model. |
| Scene search | Choose a preset or enter a phrase. See approximate matching regions when the active model supports a spatial grid. |
| Gallery | Browse and export photos and clips stored by the app. |

## Underwater photo editing

Open a photo in **Gallery**, tap **Sample neutral**, then tap a gray or white surface under the same light as the subject. Use **Show original** to compare. **Export corrected** saves a full-resolution `_Aqua.jpg` copy to `DCIM/OpenDive` and preserves the original file. Sample a new area if the subject and background are lit differently. The tool runs offline on Android and works with photos from any Radian camera.

[Android 13 screenshot](docs/images/underwater-white-balance.jpg) · [NOAA sample photo](https://commons.wikimedia.org/wiki/File:NOAA_scuba_diver_surveying_bleached_corals.jpg)

The same color matrix drives the preview and JPEG export. On a physical Android 13 phone the sample exported at the source resolution, 960 × 632, and the source SHA-256 matched before and after export. Live preview and MP4 recording use the camera's active color settings. Video highlight markers from detection events use the latest frame written to the MP4 as their playback position. Manual 15-second export is available without markers.

## Hand skeleton alignment

OpenRadian 1.6.1 aligns the hand skeleton with the PTS reported by the decoder when a frame is rendered. The camera supplies the coordinates in the visible preview frame and publishes the capture timestamp as `frame_pts_90k`. The app clears the skeleton when it lacks a nearby result or the render callback arrives late. Older cameras can continue sending untimed events. [RV1126B crop and timestamp measurements](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/gesture-alignment.md)

## Try scene search

1. Join your camera’s Wi-Fi, or use **Scan network** when the camera is on your local network.
2. Tap **Open viewfinder**, open the AI panel, and select **Scene search (CLIP)**.
3. Open **Edit terms** and add a phrase such as `a sea turtle`.
4. Return to the viewfinder. Turn on the region overlay to see where a supported camera found a match.

![OpenRadian search editor with the active sea turtle prompt and its preview region](docs/images/android-search.jpg)

The underwater search example uses a synthetic scene and simulated detections. [Emulator viewfinder example](docs/images/android-viewfinder.jpg)

The interface defaults to English. Search still accepts English and Chinese phrases. The phone translates Chinese queries with OPUS-MT, encodes the English phrase with MobileCLIP, and syncs the embedding to the camera. View the English description in the editor. The camera applies the similarity threshold and reports up to five matches per inference. Spatial regions are coarse and model-dependent. The camera’s preset vocabulary is also available.

## Compatibility

| Camera | Connection |
| --- | --- |
| **KICKPI K12S-C · RV1126B · IMX415**, running [Radian RV1126B](https://github.com/tianrking/radian-fw-rv1126b) | Join the camera hotspot and use `10.42.0.1`, or select **Scan network** when both devices are on the same LAN. |
| **Sipeed LicheeRV Nano · SG2002 · GC4653**, running [Radian SG2002](https://github.com/tianrking/radian-fw-sg2002) | Join the camera hotspot at `192.168.88.1` or enter the camera's LAN address. |

Radian 1.2 cameras can be discovered by IPv4 broadcast. The app uses the active preview profile, installed model inventory and advertised camera controls. Earlier cameras retain the unicast and legacy `AI LIST` paths. The app checks the advertised embedding space and dimensions before syncing custom search vectors.

OpenRadian 1.5 negotiates H.264 over UDP MPEG-TS before starting preview. The model picker uses each camera's own model IDs, and the overlay chooses a renderer from the advertised task. On a Radian 1.3 camera, the optional **Model catalog** reads paged `GET_MODELS` data and indicates which entries are ready. The AI panel follows the declared command families. [Radian 1.3 integration](https://github.com/tianrking/radian-protocol/blob/main/spec/v1.3.md)

![OpenRadian 1.5 model catalog on the RV1126B reference camera](docs/images/rv1126b-model-catalog.jpg)

The Android integration check used the RV1126B camera and a protocol fixture that advertises a custom motion model ID. [Fixture capabilities](https://github.com/tianrking/radian-protocol/blob/main/fixtures/generic-v13-caps.json) · [RV1126B live classification](docs/images/rv1126b-resnet-preview.jpg)

If Android asks whether to stay connected to a camera hotspot without internet access, choose to keep using the Wi-Fi network.

To connect directly to RV1126B, join the board hotspot from **Wi-Fi settings**, select the RV1126B hardware profile or scan the network, then tap **Open viewfinder**. For either board, enter its actual IPv4 address in Settings when connecting over a shared LAN. The camera supports a single UDP preview destination. Close another UDP viewfinder before connecting this app.

### Preview and recording

| Code | Responsibility |
| --- | --- |
| `WifiNetworkBinder`, `HomeActivity` | Keep camera traffic on Wi-Fi and discover devices on the local IPv4 subnet |
| `OpenDiveStreamClient`, `DeviceCapabilities` | Negotiate preview and AI features, maintain the session and receive video and AI UDP |
| `CameraModelPicker`, `AiOverlayView` | Select camera-advertised IDs and render results by task |
| `TsDemuxer`, `PreviewFrameQueue`, `H264HardwarePlayer` | Extract H.264 access units, bound pending frames, and decode with MediaCodec |
| `Mp4Recorder`, `MediaStoreHelper` | Write recordings and manage clips and photos |

The demuxer feeds the MediaCodec preview and MP4 recorder independently. The preview queues up to four access units. If the queue fills, it discards the pending reference chain and resumes on a fresh IDR. The metrics row shows TS continuity gaps and queue drops separately. The Android overlay keeps the latest result when the UI is busy. The AI panel displays measured inference time, and available models and controls come from the camera.

OpenRadian 1.4.0 schedules the decoded video on the SurfaceView using the source presentation timestamps. The scheduler targets a 20 ms lead, requests at most 42 ms of future hold, and reanchors after a transport discontinuity or prolonged stall. The recording path keeps its original timestamps.

OpenRadian 1.5.1 renews the AI subscription when opening or recovering preview on cameras that advertise subscription support. It draws overlays on display refresh, updates the AI timing label at most four times per second, and clears old results after 1.2 seconds without a new event. On RV1126B, a deliberately stale subscription recovered in all three trials. The phone logged a fresh hand event 1.18–2.66 seconds after the interruption was triggered.

With a viewfinder open on an ADB-connected phone, sample the video layer's actual presentation times. Compare frame-interval percentiles and counts per refresh cycle on the same phone, camera profile and scene. This tool uses SurfaceFlinger timestamps and measures the display cadence.

~~~sh
python tools/check-preview-cadence.py --seconds 35 --report preview-cadence.json
~~~

In paired 1080p hotspot samples on the same Android 13 phone at 60 Hz, the share of two-refresh video intervals rose from 70.0% in 1.3.0 to 84.2% in 1.4.0. The actual presentation interval p95 changed from 66.5 ms to 50.4 ms. Each sample covered about 37 seconds. Camera-to-screen optical latency requires a separate measurement.

With YOLO11n active, a separate 55-second 1080p run measured 29.08 presented fps and 50.3 ms p95. The app submitted 30.01 decoded fps, with zero TS continuity gaps and zero decoder queue drops. A 30-second 1440p spot check measured 28.75 presented fps and 66.7 ms p95 under the same hotspot.

On the K12S-C hotspot, an Android 13 phone averaged 29.86 decoded fps over 140.7 seconds at 2560×1440, with zero TS continuity gaps and zero local queue drops. The phone received on-board YOLO11n results and saved a 1440p JPEG and H.264 MP4 in the same session. [Test conditions and results](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/benchmark.md)

## Build

Use JDK 17, Gradle 8.11.1, and Android SDK 35. The app supports Android 7.0 and later (API 24+).

```sh
gradle :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK includes arm64 and x86-64 support. An in-place upgrade requires the same signing key as the installed app. Use the original key for an upgrade that preserves existing in-app data.

## AI models and assets

Camera inference runs on the board. Install the `.rknn` modules and accompanying files according to the [RV1126B model guide](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md). Open the viewfinder AI panel to use the models reported by the connected camera.

The APK bundles the MobileCLIP2-S0 DFNDR-2B text encoder, tokenizer, prompt presets, and the OPUS-MT offline Chinese-to-English translator under `app/src/main/assets/clip/`. To regenerate them, follow [the asset guide](docs/model-assets.md). The phone and camera must agree on the embedding space `mobileclip2-s0-dfndr2b-v1` and its 512 dimensions.

[Project overview](https://github.com/tianrking/.github/blob/main/profile/README.md) · [Device protocol](https://github.com/tianrking/radian-protocol) · [Reference firmware](https://github.com/tianrking/radian-fw-sg2002)
