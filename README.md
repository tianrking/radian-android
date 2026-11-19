# OpenRadian for Android

**Connect to your camera. Frame the shot. Find what’s in it.**

OpenRadian is the Android client for the [Radian device protocol](https://github.com/OpenRadian/radian-protocol). It connects directly to compatible cameras over the local network for live preview, capture, and on-device AI.

![OpenRadian Android landscape viewfinder with a sea turtle and a search region](https://raw.githubusercontent.com/OpenRadian/.github/main/profile/assets/android-viewfinder.jpg)

*Actual Android emulator capture with a synthetic underwater scene and simulated detection data.*

## From connection to capture

| Screen | What you can do |
| --- | --- |
| Device | Join camera Wi-Fi, scan your local network, or enter the camera address in Settings. |
| Viewfinder | Watch the H.264 preview, take a photo, record a clip, and choose a camera AI model. |
| Scene search | Choose a preset or enter a phrase. See approximate matching regions when the active model supports a spatial grid. |
| Gallery | Browse and export photos and clips stored by the app. |

[View the device dashboard](https://raw.githubusercontent.com/OpenRadian/.github/main/profile/assets/android-device.jpg)

## Try scene search

1. Join your camera’s Wi-Fi, or use **Scan network** when the camera is on your local network.
2. Tap **Open viewfinder**, open the AI panel, and select **Scene search (CLIP)**.
3. Open **Edit terms** and add a phrase such as `a sea turtle`.
4. Return to the viewfinder. Turn on the region overlay to see where a supported camera found a match.

![OpenRadian search editor with the active sea turtle prompt and its preview region](https://raw.githubusercontent.com/OpenRadian/.github/main/profile/assets/android-search.jpg)

The interface defaults to English. Search still accepts English and Chinese phrases. The phone translates Chinese queries with OPUS-MT, encodes the English phrase with MobileCLIP, and syncs the embedding to the camera. View the English description in the editor. The camera applies the similarity threshold and reports up to five matches per inference. Spatial regions are coarse and model-dependent. The camera’s preset vocabulary is also available.

## Compatibility

The reference setup is **Sipeed LicheeRV Nano · SG2002 · GC4653**, running [Radian SG2002](https://github.com/OpenRadian/radian-fw-sg2002). With protocol v1.1 the app uses `GET_CAPS` for device and model discovery, and verifies the embedding space and dimensions before syncing custom vectors. The verified legacy SG2002 path uses `AI LIST`.

## Build

Use JDK 17, Gradle 8.11.1, and Android SDK 35. The app supports Android 7.0 and later (API 24+).

```sh
gradle :app:testDebugUnitTest :app:assembleDebug
```

Find the APK at `app/build/outputs/apk/debug/app-debug.apk`. The debug build includes arm64 and x86-64 support. To rebuild the bundled text and translation assets, use `tools/export_clip_text.py` and `tools/export_clip_translation.py`.

[Project overview](https://github.com/OpenRadian) · [Device protocol](https://github.com/OpenRadian/radian-protocol) · [Reference firmware](https://github.com/OpenRadian/radian-fw-sg2002)
