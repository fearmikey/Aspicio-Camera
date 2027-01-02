<h1 align="center"><img src="docs/readme/header.svg" width="100%" alt="Aspicio Camera"></h1>

<p align="center">
  <a href="https://github.com/fearmikey/Aspicio-Camera/releases/latest"><img src="https://img.shields.io/github/v/release/fearmikey/Aspicio-Camera?style=flat-square&color=A8C7FA&labelColor=0B0D10&label=release" alt="Latest release"></a>
  <a href="https://f-droid.org/packages/com.fearmikey.camera/"><img src="https://img.shields.io/f-droid/v/com.fearmikey.camera?style=flat-square&color=A8C7FA&labelColor=0B0D10" alt="F-Droid version"></a>
  <img src="https://img.shields.io/badge/Android-12%2B-A8C7FA?style=flat-square&labelColor=0B0D10" alt="Android 12+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--or--later-F2A33A?style=flat-square&labelColor=0B0D10" alt="license GPL-3.0-or-later"></a>
  <img src="https://img.shields.io/badge/network%20access-none-F2A33A?style=flat-square&labelColor=0B0D10" alt="network access none">
</p>

<p align="center">
  <a href="#download">Download</a> ·
  <a href="#mode-dial">Mode dial</a> ·
  <a href="#features">Features</a> ·
  <a href="#building">Building</a> ·
  <a href="#support">Support</a>
</p>

A free and open-source Android camera app with computational photography that runs entirely on-device. No Google Play Services, no proprietary libraries, no analytics and no network access.

<table align="center">
  <tr>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.jpg" width="160" alt="Photo"><br><sub>Photo</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.jpg" width="160" alt="Manual controls"><br><sub>Manual controls</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.jpg" width="160" alt="Panorama"><br><sub>Panorama</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.jpg" width="160" alt="Video"><br><sub>Video</sub></td>
    <td align="center"><img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.jpg" width="160" alt="Slow motion"><br><sub>Slow motion</sub></td>
  </tr>
</table>

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Download

Aspicio Camera needs Android 12 (API 31) or higher.

- **GitHub**: download an APK from the [latest release](https://github.com/fearmikey/Aspicio-Camera/releases/latest). Each release has one APK per processor type (ABI). Pick the one that matches your phone:

  | File | For |
  |---|---|
  | `Camera-<version>-arm64-v8a.apk` | Almost every phone from the last several years. Pick this one if you're not sure. |
  | `Camera-<version>-armeabi-v7a.apk` | Older 32-bit phones. |
  | `Camera-<version>-x86_64.apk` | 64-bit Intel/AMD devices, such as emulators and some Chromebooks. |
  | `Camera-<version>-x86.apk` | 32-bit Intel/AMD devices and emulators. |

  The APKs are split by ABI because the native libraries (OpenCV, ONNX Runtime) would make a universal APK several times larger. If you're unsure which one your phone needs, an app such as [CPU Info](https://f-droid.org/packages/com.kgurgul.cpuinfo/) or `adb shell getprop ro.product.cpu.abi` shows it.
- **F-Droid**: get it from [f-droid.org](https://f-droid.org/packages/com.fearmikey.camera/). F-Droid installs the right APK for your phone automatically and keeps it updated; new versions can arrive there later than on GitHub. F-Droid only carries the two ARM versions; for Intel/AMD devices, use the GitHub APKs. F-Droid publishes the same signed APKs as the GitHub releases, so you can switch between the two without reinstalling.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Mode dial

| Turn to | When you want | What it does |
|:---:|---|---|
| **Photo** | The everyday shot | Pixel-binned ~12 MP or full resolution, with optional HDR |
| **Night** | A dark room or street | 6–12 aligned frames in about 3 seconds, merged and brightened |
| **Portrait** | A person, pet or thing in front of a soft background | Depth-graded blur, ƒ/1.4–ƒ/16 |
| **Long exposure** | Silky water, light trails | About 2 s of frames averaged in linear light, handheld |
| **Astro** | Star trails | 1–1000 manual exposures from a tripod |
| **Panorama** | The whole view | Tap and sweep, up to a full 360° |
| **Slow motion** | Fast action | 1/4x (120 fps) or 1/8x (240 fps) where the phone supports it |
| **Time lapse** | Slow action | 15x speed, played at 30 fps |

The full spec sheet for each mode is below.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Features

- **Photo**: GPU pixel binning for clean ~12 MP shots, or full sensor resolution.
- **Night**: long-exposure metering and a test frame that raises the exposure where auto-exposure has run out (a dark room), then a burst of 6–12 manual exposures taking about 3 seconds (up to 1/8 s each with OIS, 1/15 s without, and up to 1/3 s in the dark) merged with the sharpest of the first frames as the reference: shaken frames are left out, the rest are aligned to sub-pixel precision and merged region by region (an area that moved keeps the reference's content instead of a ghost), then brightened by up to 5 EV in linear light to a bright, contrasty night-mode look (measured black point, highlights rolled off in their own color, contrast curve), cleaned of chroma noise, sharpened and dithered from a 16-bit merge (no banding). The viewfinder stays live during the capture with a "Hold still" prompt, an aim guide, a countdown that starts with the shutter press and fills a ring around the stop button, which finishes early with the frames taken so far. **Auto Night** (flash setting) uses it automatically for Photo-mode shots in the dark.
- **HDR** (photo option): deterministic -2/0/+2 EV manual exposure bracket, aligned and merged with fast Mertens exposure fusion (a quarter-size base with full-size detail).
- **Long exposure**: handheld, ~2 s of back-to-back base-ISO frames (16–32) aligned and averaged in linear light for silky water, with bright light trails recovered from clipped highlights.
- **Time lapse**: speeds up 15x (one frame every half second, played at 30 fps).
- **Portrait**: starts at a flattering 2x on the rear camera (1x/2x, pinch 1–3x) and at the full selfie view on the front (.7x/1x), a live preview of the background blur in the viewfinder with face brackets and framing hints, face-priority focus/exposure, and an adjustable blur (ƒ/1.4–ƒ/16). The shutter is free again right after a shot while the photo is finished in the background. A small on-device person-segmentation network (PP-HumanSeg, run with OpenCV) finds the people, with a face-seeded OpenCV GrabCut segmentation as the fallback; a guided filter snaps the cut-out to hair and edges, and the background gets a lens-style disc blur with glowing highlights and matched grain, graded by distance with an on-device depth estimate (Depth Anything V2 Small, run with ONNX Runtime): things near the subject are blurred less than things far behind. Pets and things work too: without a face, the depth estimate picks out the subject (tap and hold to choose it), and the viewfinder previews which one. Keeps the unblurred original too (can be turned off in Settings).
- **Zoom Enhance** (optional, Photo settings): photos zoomed in 2x or more past a lens (e.g. 4x on the main camera; 2x a high-resolution telephoto, such as 10x on a 48 MP 5x one, counts as a lens; past a telephoto that doesn't say what its sensor can do it starts at 3x) also get an AI-upscaled copy, made on the phone in the background like Pixel's Super Res Zoom. The photo is shrunk to the detail the stretched sensor crop really holds and rebuilt 4x larger by Real-ESRGAN (general x4v3, run with ONNX Runtime), in tiles. Together with the photo it takes a short burst and merges it on a finer grid (multi-frame super-resolution), which gives the network more real detail to work from; what the picture already holds is kept, and the network only adds what is finer. It runs on the phone's GPU or NPU when that gives the same picture faster than the CPU (checked on the first enhanced photo), with a halo limiter against dark rims. The amount of detail it works on is picked from the phone's memory, cores and performance class, and the noise reduction from the light (both can be set by hand). The original, the camera's own full-size photo, is always kept.
- **Astro**: a tripod interval shooter for star trails: manual exposures up to the sensor's longest shutter speed, focus locked at infinity, Kelvin white balance from the sensor's calibration, 1–1000 frames with an optional gap, optional RAW + JPEG, saved to `DCIM/Astro` behind a dim red session screen.
- **Page Scan**: documents with a live page outline (it copes with shadows and turned pages, and asks you to check the corners when unsure), perspective correction (corner editor with a magnifier) and four looks: Auto (shadows and tint removed), Grayscale, B&W and Original. **Multi-shot** adds detail: photograph the whole page, then close-ups in any order, which are matched to it and merged into one scan of up to 50 MP. A small map shows which parts are covered, and a close-up that can't be placed is refused with a hint.
- **Panorama**: tap and sweep; image-tracked cylindrical capture with a live 360° preview strip and level guide, auto-stop at a full circle, and a native C++ stitcher (focal self-calibration, pairwise refinement, drift leveling, gain matching, min-cost seams, multi-band blending).
- **Video** with audio, pause/resume and snapshots. **QuickTake**: long-press the shutter in Photo mode.
- **Burst**: in Photo mode, press the shutter and slide left; photos are taken until you let go (up to 50).
- **Slow motion** on devices with constrained high-speed capture: 1/4x (120 fps) or 1/8x (240 fps) where supported, with a live viewfinder while recording; files play back in slow motion in any player.
- **Manual controls**: a tool row with exposure compensation, ISO and shutter (logarithmic dials), manual focus and white-balance presets; each tool opens a sliding tick dial above the shutter. Applied live without restarting the camera; shutter speeds slower than 1/30 s keep the viewfinder smooth and show their brightness, and only the photo uses the long exposure.
- **Tap to focus**: tap the viewfinder to focus and expose for that spot; a small marker shows the focus is held until you turn the camera away. If nothing sharp is found, the spot is still used for exposure and autofocus carries on.
- **Focus light**: in the dark, the rear light can help a tap or long-press to focus, and goes off before the photo (Settings > Photo: Off, With flash or Always; off by default).
- **AE/AF lock**: long-press the viewfinder to lock focus and exposure, then recompose. Tap the "AE/AF lock" label or anywhere else to release it.
- **Brightness slider**: tap to focus, then drag the sun icon up or down.
- **Video options**: 1080p or 4K, stabilization (Off / Standard / Strong; Standard uses the app's own gyro stabilizer where the phone is suited to it), smooth zoom while recording, torch, 10-bit **HDR video** (HLG), H.265 (default, on phones with the hardware for it), H.264 or AV1 format (Android 14+ with AV1 encoder hardware), AAC or Opus sound, Optimize FPS (60 to 30 fps in low light) and Audio zoom on lenses that record through Camera2.
- **External microphones**: USB and wired mics are used while they are plugged in, Bluetooth mics when chosen (Settings > Video > Microphone).
- **Mic level**: record videos up to 20 dB louder or 15 dB quieter, with a limiter against distortion and a note while recording when the sound is too loud (not on lenses that record through Camera2).
- **Macro focus** mode.
- **Underwater** mode: restores the reds and greens water takes out (camera color control where the phone allows it, else photos are corrected after saving).
- **Editable blur**: Portrait photos carry their depth map and the unblurred photo (Dynamic Depth), so the blur can be changed or removed later in Google Photos and other gallery apps that read depth photos. Left out with Underwater on where photos are corrected after saving.
- **RAW + JPEG** (DNG) capture.
- **Ultra HDR** photos (JPEG with a gain map, Android 14+) in Photo mode, and **Rich color** (Display P3) for HDR, Night, Long exposure and RAW + JPEG photos where the camera offers them.
- **Motion photos**: Photo mode pictures can carry a clip of about 3 seconds from around the shutter, which galleries like Google Photos play (Settings > Photo; off by default, with sound as a separate switch). HDR, RAW + JPEG, Night, burst and Zoom Enhance photos are saved without one.
- **Palm timer**: hold up an open hand, palm toward the camera, for half a second to start a 3-second countdown (two small on-device networks, MediaPipe's palm detector and hand landmark model run with ONNX Runtime, so peace signs, pointing fingers and thumbs-up don't start it; no network access).
- Lens switching for ultra wide and telephoto lenses that some phones (some Xiaomi, Poco, Motorola, older Samsung) list outside the default camera, including video on them.
- Zoom buttons that match the phone's actual lenses and end at twice the longest one (e.g. .5 / 1x / 2x / 5x / 10x), with smooth glides between them. Pinch goes further: Photo zooms past the camera's own limit up to 100x (a 30x camera reaches 100x, a 10x camera 33x) by cropping the viewfinder and the photo; Zoom Enhance then works on that crop.
- Photo ratios 4:3, 16:9, square (1:1) and full screen.
- Grid overlays (3×3, 4×4, golden ratio), horizon leveler (landscape) and top-down leveler, pinch to zoom with live zoom readout, double-tap to switch camera, volume-key shutter, one-tap flash Auto Night / Auto flash / On / Torch / Off (Torch keeps the light on in the viewfinder and through the shot).
- Face, hand and code boxes that follow their subject frame by frame (using the camera's own face detection where available).
- Controls rotate with the device in landscape.
- **Code scanner** (on-device): QR codes and EAN/UPC barcodes, several at once, outlined live in the viewfinder. Smart actions join Wi-Fi, add contacts or calendar events, write email/SMS, dial or open maps. Can also scan a code from an image.
- Low-light prompt to switch to Night (unless Auto Night is on, which handles it automatically).
- Volume keys as shutter, zoom or volume; video frame rate (Auto / 30 / 60 fps) and audio toggle; app icon in eight colors.
- Optional geotagging through the framework `LocationManager`.
- Works as the lock-screen camera.
- **Languages**: English and 15 more (Arabic, Chinese, Czech, Dutch, French, German, Hebrew, Italian, Persian, Polish, Portuguese, Russian, Spanish, Turkish, Urdu), from the phone's language or picked in the setup or Settings > General. The translations are AI-drafted; [corrections are welcome](CONTRIBUTING.md#translations).
- **First-launch setup**: asks for the permissions (only the camera is required; microphone, location and notifications are optional), shows which camera the power button's double press opens, unlocked and from the lock screen, and brings up Android's own "Open with" dialog to make it this one, then tests the phone: Zoom Enhance is only offered where its AI upscaler runs and is fast enough. Can be run again from Settings.
- **Save folder**: photos and videos go to `DCIM/Camera`, `Pictures/Aspicio` or a folder name of your own in `DCIM` or `Pictures` (Settings > General). Portrait, Night, Slow motion, Time lapse, Video, Panorama, Long exposure and Page Scan can each have their own folder. With an SD card in the phone, all of them can be on the card instead; when the card is missing, full or fails, files go to the phone and the app says so.
- **What's new** notification: the first time the app opens after an update, one quiet notification (no sound, no popup, never a prompt over the camera) lists what changed; tapping it shows the notes in the app, also under Settings > About > What's new. Needs the optional notification permission on Android 13+ (asked in the setup together with the camera, or by Settings > Advanced > What's new notifications); without it nothing is shown. The notes ship inside the app, nothing is downloaded.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Architecture

Compose UI -> `CameraViewModel` (StateFlow) -> `HybridCaptureEngine`, which routes to:
- `CameraXProvider`: preview, standard/binned/portrait photos, video, panorama, palm-timer analysis.
- `Camera2Provider`: Night, HDR, RAW and slow motion. CameraX is released for these and restored afterwards.

Native code (`app/src/main/cpp`) uses OpenCV from the official Maven Central AAR via prefab, and ONNX Runtime from its official Maven Central AAR (unpacked by the Gradle build, which has no prefab module for it). The models (`app/src/main/assets/models/`, see `NOTICE.txt` there): Portrait's segmentation is run by OpenCV's DNN module, its depth estimate, Zoom Enhance's upscaler and the palm timer's palm detector and hand landmark model by ONNX Runtime. `tools/zoom-enhance` rebuilds the upscaler's ONNX file from the official Real-ESRGAN weights, `tools/palm-detector` and `tools/hand-landmark` the palm timer's from MediaPipe's official TFLite files.

`tools/portrait-harness` runs the Portrait pipeline on a desktop, on synthetic scenes and on your own test photos (see its README).

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Support

Aspicio Camera is free, has no ads and never will. If you enjoy it, you can support development at [buymeacoffee.com/ximw7nxi1j](https://buymeacoffee.com/ximw7nxi1j). Bug reports and feature requests are welcome in the [issue tracker](https://github.com/fearmikey/Aspicio-Camera/issues), and pull requests too: see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Copyright (C) 2026 the Aspicio Camera contributors.

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. See [LICENSE](LICENSE).

## Dependencies & licenses

All runtime dependencies are free software:

| Dependency | License |
|---|---|
| AndroidX (Compose, CameraX, DataStore, Lifecycle, Media3) | Apache-2.0 |
| Guava, Dagger (used by CameraX) | Apache-2.0 |
| OpenCV 4.12 (`org.opencv:opencv`, Maven Central) | Apache-2.0 |
| ZXing 3.6 (`com.google.zxing:core`, Maven Central) | Apache-2.0 |
| ONNX Runtime 1.32 (`com.microsoft.onnxruntime:onnxruntime-android`, Maven Central; native library only) | MIT |
| Kotlin stdlib / coroutines | Apache-2.0 |
| PP-HumanSeg person-segmentation model (`human_segmentation_pphumanseg_2023mar.onnx` from the [OpenCV Zoo](https://github.com/opencv/opencv_zoo/tree/main/models/human_segmentation_pphumanseg), ported from PaddleHub) | Apache-2.0 |
| YuNet face detection model (`face_detection_yunet_2023mar.onnx` from the [OpenCV Zoo](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet), unchanged) | MIT |
| Depth Anything V2 Small depth model ([DepthAnything/Depth-Anything-V2](https://github.com/DepthAnything/Depth-Anything-V2), the ONNX export from [onnx-community](https://huggingface.co/onnx-community/depth-anything-v2-small) unchanged, shipped as `depth_anything_v2_small.onnx`) | Apache-2.0 |
| Real-ESRGAN general x4v3 upscaler ([xinntao/Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN), both official checkpoints of release v0.2.5.0, strong and weak denoise, in one ONNX file built by `tools/zoom-enhance/export_dni.py`, shipped as `realesr_general_x4v3_dni.onnx`) | BSD-3-Clause |
| MediaPipe Hands palm detector, full variant ([google-ai-edge/mediapipe](https://github.com/google-ai-edge/mediapipe), Google's `palm_detection_full.tflite` converted by `tools/palm-detector/convert_palm.py`, shipped as `palm_detection_full.onnx`) | Apache-2.0 |
| MediaPipe Hands hand landmark model, full variant ([google-ai-edge/mediapipe](https://github.com/google-ai-edge/mediapipe), Google's `hand_landmark_full.tflite` converted by `tools/hand-landmark/convert_hand_landmark.py`, shipped as `hand_landmark_full.onnx`) | Apache-2.0 |

## Building

1. Open in Android Studio (Ladybug or newer) with the NDK and CMake 3.22.1 installed.
2. Build and deploy to a device running Android 12 (API 31) or higher.

The universal APK includes all four ABIs (OpenCV makes it large). To build a single-ABI APK with its own version code (`base * 10 + n`):

```
./gradlew assembleRelease -PabiFilter=arm64-v8a   # n: armeabi-v7a=1, arm64-v8a=2, x86=3, x86_64=4
```

Store listing metadata for F-Droid lives in `fastlane/metadata/android/`.

### Releases (reproducible builds)

F-Droid builds each release tag from source and publishes it with the developer's signature only if its APK is byte-identical to the signed one on the GitHub release. To build those APKs, tag the release, then run:

```
scripts/build-release.sh v1.2.4 /path/to/Camera-Release.jks
```

The script clones the tag fresh and builds each ABI clean (the way F-Droid does), signs the APKs, and writes `dist/<tag>/Camera-<versionName>-<abi>.apk` (e.g. `Camera-1.2.4-arm64-v8a.apk`; most phones want `arm64-v8a`). Upload all four to the GitHub release for that tag.
