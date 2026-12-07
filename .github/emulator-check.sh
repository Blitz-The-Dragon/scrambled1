#!/usr/bin/env bash
# Runs the debug APK in the Android emulator and saves screenshots to out/screens.
#   1. Reopening the app with an area saved from before (downtown Milwaukee).
#   2. A fresh install that uses the device's location (Naperville, Chicago suburbs).
set -u
PKG=io.github.blitzthedragon.bustracker
OUT=out/screens
mkdir -p "$OUT"

shot() {
  adb exec-out screencap -p > "$OUT/$1.png"
  echo "saved $1.png"
}

# Taps the view with the given content description, found through a UI dump.
tap_desc() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  adb pull /sdcard/ui.xml "$OUT/ui.xml" > /dev/null 2>&1
  local nums
  nums=$(grep -o "content-desc=\"$1\"[^>]*bounds=\"[^\"]*\"" "$OUT/ui.xml" | grep -o 'bounds="[^"]*"' | head -1 | grep -oE '[0-9]+' | tr '\n' ' ')
  # shellcheck disable=SC2086
  set -- $nums
  if [ $# -eq 4 ]; then
    adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))
  else
    echo "no view described as: $1"
  fi
}

adb install -r app/build/outputs/apk/debug/app-debug.apk

# 1. Saved area
cat > /tmp/bus_tracker.xml <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="area_lat">43.0389</string>
    <string name="area_lon">-87.9065</string>
    <float name="zoom" value="14.0" />
</map>
EOF
adb push /tmp/bus_tracker.xml /data/local/tmp/bus_tracker.xml
adb shell run-as "$PKG" mkdir -p shared_prefs
adb shell run-as "$PKG" cp /data/local/tmp/bus_tracker.xml shared_prefs/bus_tracker.xml
adb shell am start -W -n "$PKG/.MainActivity"
sleep 75
shot 1-milwaukee
tap_desc "Live feeds near here"
sleep 3
shot 2-milwaukee-feeds
adb shell input keyevent KEYCODE_BACK
sleep 1

# 2. Fresh install using the device location
adb shell am force-stop "$PKG"
adb shell pm clear "$PKG"
adb shell pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION
adb shell pm grant "$PKG" android.permission.ACCESS_COARSE_LOCATION
adb emu geo fix -88.1535 41.7508
adb shell am start -W -n "$PKG/.MainActivity"
for _ in 1 2 3 4 5 6; do
  sleep 5
  adb emu geo fix -88.1535 41.7508
done
sleep 60
shot 3-naperville-my-location

adb logcat -d -v time > "$OUT/logcat-full.txt" 2>&1
grep -E "AndroidRuntime|FATAL|$PKG|osmdroid|OsmDroid|MapTile" "$OUT/logcat-full.txt" | tail -400 > "$OUT/logcat.txt"
ls -la "$OUT"
exit 0
