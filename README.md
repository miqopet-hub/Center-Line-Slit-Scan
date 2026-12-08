# Center-Line Slit Scan

Two modes share one frame-accurate decoder:

1. **Scan video (main):** photo k is the slit-scan of the whole clip at column k (a 1920x1080 clip gives 1920 photos).
   The photos are encoded, in order, into one MP4 saved to `Movies/SlitScan/`. The clip is decoded once: every frame's
   columns are spooled to disk grouped by column, then each group becomes photos that go straight into MediaCodec.
   If storage is short the work is split into several decode passes. Luma is copied byte for byte (no RGB round trip);
   chroma is halved across time as in any 4:2:0 video. Extra canvas needed by the encoder is black, never stretched.
2. **Single photo (PNG):** the original mode, one column per frame at a chosen position, saved as a lossless PNG.

CI (`.github/workflows/build.yml`) builds the APK and runs `app/src/androidTest` on an emulator (real MediaCodec).

Native Android app (Kotlin, no third-party libraries) that turns slider video into a slit-scan photograph:
one pixel column per decoded frame, appended left to right, saved as a lossless PNG.

Target: Unihertz Titan 2 Elite (Android 14). `minSdk 29`, `compileSdk/targetSdk 35`. No permissions, no network.

## Build

Android Studio (Ladybug or newer): **File > Open** this folder, let Gradle sync (it will offer to install
SDK Platform 35), then **Run**. Or from a terminal with JDK 17+ and the Android SDK installed
(`ANDROID_HOME` set or `local.properties` containing `sdk.dir=...`):

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK is signed with the debug key, which is fine for installing on your own phone.

## How it works

| Piece | File | Job |
|---|---|---|
| Probe | `VideoProbe.kt` | Walks the MediaExtractor once (timestamps only, no decoding): real frame count, measured fps, VFR flag, rotation |
| Decode loop | `SlitScanProcessor.kt` | MediaExtractor -> MediaCodec (ByteBuffer output, `YUV420Flexible`) -> read one column per frame via `getOutputImage()` -> close frame |
| Column mapping | `core/ColumnMapper.kt` | Slider -> pixel x; maps the *displayed* column onto stored pixels for 0/90/180/270 rotated phone video |
| Colour | `core/YuvToRgb.kt` | Converts only the sampled column: BT.601/709/2020, limited/full range, from the stream's own tags |
| Disk spool | `core/ColumnSpool.kt` | Appends each column to 32-row band files; constant memory for any length |
| PNG | `core/PngStreamWriter.kt` | Streaming encoder, one band at a time; no Bitmap, so no Bitmap size limit |
| Save | `PngExporter.kt` | MediaStore -> `Pictures/SlitScan/` (hidden until fully written, removed on failure) |

Frame accuracy:

- Frames are taken in decoder output order (= presentation order); the app never assumes a frame rate.
- Every output timestamp is matched against the container's own sample timestamps. After a full run the report says either
  "every frame in the file was decoded once, in order", or lists exactly what is missing, duplicated or out of order.
- No column is ever copied, synthesised or interpolated. If decoding fails part way, the columns before the failure are kept,
  the failure is shown, and a saved file is named `..._PARTIAL.png`.
- Every frame is counted; the sampling interval then keeps frames 0, k, 2k, ... so "every frame" gives width = decoded frames.
- Position: `x = floor(displayWidth * permille / 1000)`, clamped to width-1. At 50% on 3840 px that is x = 1920 (an even width
  has two central columns, 1919 and 1920; the app takes the right one). The exact x is shown under the slider and stored in the PNG's text comment.
- Maximum output width **stops** processing after N columns. Nothing is ever scaled.
- If the first hardware decoder gives output the app cannot read as a plain image, the next decoder for that format (software last) is tried automatically.

## Known limits

- The working data lives in the app cache and needs `width x height x 3` bytes free (a 36,000-frame 4K run is about 233 MB). The app checks this before starting.
- Keep the app in the foreground while processing (the screen is kept awake). A long run in the background can be killed by Android.
- 4:2:0 chroma is shared by each 2x2 luma block (nearest, no interpolation). That is inherent to the video; luma is never touched.
- 10-bit and HDR video: the top 8 bits of each sample are used, with no tone mapping.
- Frame size changing mid-stream is not supported and is reported as an error.
- Gallery apps may not be able to open a very wide PNG even though it is valid.

## Verifying

`verify/run_verify.sh` (needs `java` and `ffmpeg`) compiles the `core` package with a Kotlin compiler and checks it against ffmpeg:
colour matrix, column choice for all four rotations, frame order, sampling intervals, strides/crops/interleaved chroma,
PNG bit-exactness, and a 20000 x 2160 PNG written with a 64 MB heap.

On the phone: `tools/make_test_video.sh` writes `test_cfr.mp4`, a variable-frame-rate `test_vfr.mp4`, and the
reference PNG each should produce at 50% / every frame. Copy the videos to the phone and compare:

1. Info panel shows the true resolution, and the frame count equals the script's printed count.
2. Output width = that frame count; height = video height.
3. Report says "Frame check passed".
4. Saved PNG matches the reference closely (R about 128 everywhere, G stepping by 11 per column, B a top-to-bottom ramp;
   expect tiny +/-2 differences from how the phone's decoder rounds colours).
5. Repeat with a real video recorded in portrait (rotation flag) and a multi-minute clip.
