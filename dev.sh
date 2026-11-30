#!/bin/sh
# EtherCam Android — everyday commands (phone plugged in over USB, USB debugging on).
#   ./dev.sh install   build the app and install + start it on the phone
#   ./dev.sh pull      copy the phone's config.lua / ui.lua into ./lua-phone/
#   ./dev.sh push      send ./lua-phone/*.lua back (the app reloads them within a second)
#   ./dev.sh log       app log (Lua errors also show on the phone's screen)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
T=$HERE/../android-tools
export JAVA_HOME=$T/jdk ANDROID_HOME=$T/sdk GRADLE_USER_HOME=$T/gradle-home
ADB=$T/sdk/platform-tools/adb
PKG=com.ethercam.app
LUA=/sdcard/Android/data/$PKG/files/lua
case "${1:-}" in
  install)
    cd "$HERE" && ./gradlew assembleDebug --console=plain -q
    $ADB install -r app/build/outputs/apk/debug/app-debug.apk
    $ADB shell am start -n $PKG/.MainActivity ;;
  pull) mkdir -p "$HERE/lua-phone" && $ADB pull $LUA/config.lua $LUA/ui.lua "$HERE/lua-phone/" ;;
  push) $ADB push "$HERE"/lua-phone/*.lua $LUA/ ;;
  log)  $ADB logcat --pid="$($ADB shell pidof $PKG)" ;;
  *) sed -n '2,6p' "$0" ;;
esac
