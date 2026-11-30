# EtherCam for Android

The EtherCam look — a pocket camera with a Panasonic DVX100 / upscaled-SD-video
aesthetic — as an Android app. Port of the EtherCam (OptoCam Zero based)
Raspberry Pi firmware: same CineLike D / CineLike V / B&W curves, the same
camcorder "detail", 2x upscale and DVX-style video noise, and a viewfinder OSD
in the spirit of the AG-DVX100A.

Android 5.0+ (minSdk 21). Kotlin, CameraX, a GLES 2.0 preview shader, and a Lua
layer (LuaJ) for the interface and settings. No native code.

## Features

- Looks (scene files F1-F3): CineLike D, CineLike V, B&W — firmware curves,
  value for value. Each look keeps its own settings.
- Scene file menu: DETAIL LEVEL, DETAIL CORING, CHROMA LEVEL, CONTRAST,
  MASTER PED, NOISE LEVEL, PHOTO SIZE (HD 4000x3000 / SD 3280x2464),
  WHITE BAL, WHITE SET, SHUTTER.
- Photos: 2000x1500 base -> look -> camcorder detail -> 2x upscale -> grain
  at output size (4000x3000), saved to Pictures/EtherCam.
- White balance: ATW, P3200K, P5600K (from the camera maker's own presets,
  fixed), MWB (tap the yellow box on something white). Kept per physical
  sensor (main / ultrawide, as the camera reports it), restored after
  leaving the app.
- Shutter: AUTO, 1/24, 1/48, 1/60, 1/120 (shutter priority, ISO metered by
  the app).
- Sequences: hold the red button. SEQ MODE PHOTO (numbered JPEGs in
  Pictures/EtherCam/SEQ_<time>/) or VIDEO (H.264 MP4 in Pictures/EtherCam/,
  no sound), SEQ RATE 2-15 fps or 24P (the camera runs at exactly 24 fps).
  1920x1440, upright as held; the look and the stills' grain (made at 2x and
  averaged, so it matches the photos at the same viewing size) are rendered
  on the GPU. While recording, exposure and ATW are locked, the volume keys
  step the exposure by 1/3 EV (AEL), and a tap with a second finger refocuses.
- Exposure dial (EV), zoom by pinch or presets (13/24/35/50/100 mm-equivalent
  on a Pixel: ultrawide, 1x, 35 mm, 2x lossless crop, 4x), tap to focus, AF.

## Tinkering: Lua

`config.lua` (looks, white balance list, shutter presets, capture size) and
`ui.lua` (the whole interface) live on the phone in
`Android/data/com.ethercam.app/files/lua/` and reload within a second of being
saved. A broken script never stops the camera: the last good one keeps running
and the error shows on screen. See the comments at the top of each file for
the `ui.*` drawing API and the `cam.*` actions.

## Build

JDK 17 and the Android SDK (platform 35, build-tools 35). With `local.properties`
pointing at the SDK:

    ./gradlew assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

`dev.sh` wraps install / pull / push of the Lua scripts / log.

## Credits

- VCR OSD Mono by Riciery Leal (MrManet), dafont.com, listed as 100% free.
- CMU Typewriter Text, SIL Open Font License.
- Looks and processing ported from the EtherCam firmware, itself based on
  OptoCam Zero by Doruk Kumkumoğlu.
