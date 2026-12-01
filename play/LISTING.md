# +12dB — Play Console checklist and store listing

Everything Play Console asks for, ready to paste. The build itself:
`./dev.sh release` → `app/build/outputs/bundle/release/app-release.aab`.

## Before the first upload

1. **Developer account** — https://play.google.com/console (one-time fee).
   New *personal* accounts must run a **closed test with at least 12 testers
   for 14 days** before Production access is granted. Plan for it: Testing →
   Closed testing → add testers' Google accounts → share the opt-in link.
2. **Create app** — name `+12dB`, default language English, App, Free.
3. **Play App Signing** — accept the default (Google manages the app signing
   key). The `.aab` is signed with the *upload* key
   (`~/.android/12db-upload.jks`, password in `keystore.properties`, both
   git-ignored). **Back both up**, e.g. in a password manager. If the upload
   key is lost, Play Console → Setup → App signing → request upload key reset.
4. **Every new release**: raise `versionCode` (and `versionName`) in
   `app/build.gradle.kts`; Play refuses a versionCode it has seen.

## App content (Policy → App content)

| Section | Answer |
|---|---|
| Privacy policy | `https://github.com/lerabot/ethercam-android/blob/main/PRIVACY.md` |
| Ads | No ads |
| App access | All functionality available without special access |
| Content rating | Questionnaire: category *Utility, Productivity, Communication or Other*; answer **No** to everything (no violence, user interaction, sharing, location, purchases) → rated Everyone / PEGI 3 |
| Target audience | 13+ (not designed for children; avoids the Families policy requirements) |
| Data safety | **No data collected, no data shared.** "Is all user data encrypted in transit?" — not applicable (no data leaves the device). "Do you provide a way to request deletion?" — not applicable. |
| Government app / Financial / Health | No |
| News app | No |

## Store listing (Grow → Store presence → Main store listing)

**App name** (30 max)
```
+12dB
```

**Short description** (80 max)
```
A camera with the soul of a 2000s camcorder: grain, detail, OSD and 24p.
```

**Full description** (4000 max)
```
+12dB turns your phone into a 2000s MiniDV camcorder — the look, the grain and
the viewfinder of the cameras that shot a generation of indie films and
skate videos.

LOOKS
Three scene files with their own curves, colour and grain: CineL D (flat,
lifted blacks, long highlights), CineL V (contrasty and warm) and B&W — plus a
library of film and graphic looks you can switch on. Each look remembers its
own settings.

CAMCORDER PROCESSING
Camcorder-style edge "detail" with coring, a 2x upscale from a standard-
definition base, and video noise — tuned to match real tape footage, applied
live in the viewfinder and to every photo.

A REAL CAMERA MENU
Detail level, detail coring, chroma, contrast, master pedestal, noise level —
set them like on a camcorder's scene file menu.

WHITE BALANCE
ATW (auto tracking), fixed 3200K and 5600K presets, and manual white balance:
point at something white and tap.

SHUTTER AND EXPOSURE
Shutter priority at 1/24, 1/48 (the 180° shutter at 24p), 1/60 and 1/120 with
automatic ISO, an exposure dial, and AE lock while recording.

24P VIDEO AND SEQUENCES
Hold the red button: record 24p video (the camera actually runs at 24 fps) or
photo sequences from 2 to 15 fps. Video is silent: picture only, no sound.

ZOOM PRESETS
13 / 24 / 35 / 50 / 100 mm equivalents on phones with an ultrawide and
telephoto, plus pinch zoom.

NO ACCOUNT, NO INTERNET, NO TRACKING
+12dB has no internet access at all. Your photos stay on your phone.

FOR TINKERERS
The whole interface and every look are small Lua scripts on your phone. Edit
them and the app reloads them within a second.
```

**Category**: Photography. **Tags**: Camera, Photo editor/filters, Video.
**Contact email**: required by Play, shown publicly — use one you are happy to
publish.

## Graphics

| Asset | Size | File |
|---|---|---|
| App icon | 512 × 512 PNG | `play/icon_512.png` (regenerate: `python3 -I play/make_icon.py <font> <outdir>`) |
| Feature graphic | 1024 × 500 PNG/JPG | to make |
| Phone screenshots | 2–8, 16:9 or 9:16, 320–3840 px | take on the phone (power + volume down) |

Screenshots taken over `adb screencap` come out with a black viewfinder on
release builds; take them on the phone itself.

## Release notes for 1.4 (first Play release)
```
First release of +12dB.
```
