# OpenRadian for Android

[简体中文](README.zh-CN.md) · [RV1126B model downloads and installation](https://github.com/tianrking/radian-fw-rv1126b/blob/main/docs/models.md)

**Connect to your camera. Frame the shot. Find what’s in it.**

OpenRadian is the Android client for the [Radian device protocol](https://github.com/tianrking/radian-protocol). It connects directly to compatible cameras over the local network for live preview, capture, and on-device AI.

![OpenRadian Android landscape viewfinder with a sea turtle and a search region](docs/images/android-viewfinder.jpg)

*Actual Android emulator capture with a synthetic underwater scene and simulated detection data.*

## From connection to capture

| Screen | What you can do |
| --- | --- |
| Device | Join camera Wi-Fi, scan your local network, or enter the camera address in Settings. |
| Viewfinder | Watch the H.264 preview, take a photo, record a clip, and choose a camera AI model. |
| Scene search | Choose a preset or enter a phrase. See approximate matching regions when the active model supports a spatial grid. |
| Gallery | Browse and export photos and clips stored by the app. |

[View the device dashboard](docs/images/android-device.jpg)

## Try scene search

1. Join your camera’s Wi-Fi, or use **Scan network** when the camera is on your local network.
2. Tap **Open viewfinder**, open the AI panel, and select **Scene search (CLIP)**.
3. Open **Edit terms** and add a phrase such as `a sea turtle`.
4. Return to the viewfinder. Turn on the region overlay to see where a supported camera found a match.

![OpenRadian search editor with the active sea turtle prompt and its preview region](docs/images/android-search.jpg)

The interface defaults to English. Search still accepts English and Chinese phrases. The phone translates Chinese queries with OPUS-MT, encodes the English phrase with MobileCLIP, and syncs the embedding to the camera. View the English description in the editor. The camera applies the similarity threshold and reports up to five matches per inference. Spatial regions are coarse and model-dependent. The camera’s preset vocabulary is also available.

## Compatibility

| Camera | Connection |
| --- | --- |
| **KICKPI K12S-C · RV1126B · IMX415**, running [Radian RV1126B](https://github.com/tianrking/radian-fw-rv1126b) | Join the camera hotspot and use `10.42.0.1`, or select **Scan network** when both devices are on the same LAN. |
| **Sipeed LicheeRV Nano · SG2002 · GC4653**, running [Radian SG2002](https://github.com/tianrking/radian-fw-sg2002) | Join the camera hotspot at `192.168.88.1` or enter the camera's LAN address. |

Radian 1.2 cameras can be discovered by IPv4 broadcast. The app uses the active preview profile, installed model inventory and advertised camera controls. Earlier cameras retain the unicast and legacy `AI LIST` paths. The app checks the advertised embedding space and dimensions before syncing custom search vectors.

If Android asks whether to stay connected to a camera hotspot without internet access, choose to keep using the Wi-Fi network.

To connect directly to RV1126B, join the board hotspot from **Wi-Fi settings**, select the RV1126B hardware profile or scan the network, then tap **Open viewfinder**. For either board, enter its actual IPv4 address in Settings when connecting over a shared LAN. The camera supports a single UDP preview destination. Close another UDP viewfinder before connecting this app.

The KICKPI K12S-C single-hotspot bench test exercised 1080p30 preview, photo capture, MP4 recording, and automatic preview recovery. The phone received YOLO11n and MobileCLIP inference events. Other models appear when the board advertises them.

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
