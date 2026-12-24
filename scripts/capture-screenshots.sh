#!/usr/bin/env bash
# Regenerate docs/screenshots and the Play listing's watch screenshots from a booted Wear OS emulator.
#
# An emulator cannot pair with a phone (GMS will not deliver a data item back to the node that
# wrote it), so the decks come from DemoDeckSeeder. The walk below drives the real app by label with
# scripts/watch.py. Rerun after UI changes: `just screenshots [serial]`.
set -euo pipefail

serial="${1:-emulator-5554}"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
adb="$sdk/platform-tools/adb"
root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/docs/screenshots"
play="$root/fastlane/metadata/android/en-US/images/wearScreenshots"

command -v cwebp >/dev/null || { echo "error: install cwebp (brew install webp)" >&2; exit 1; }
command -v magick >/dev/null || { echo "error: install magick (brew install imagemagick)" >&2; exit 1; }

watch() { "$root/scripts/watch.py" "$serial" "$@"; }

# Takes the README name and the Play listing number. Lossless WebP, because lossy smears the small
# grade text. Play wants 24-bit PNGs without an alpha channel.
shot() {
  local png
  png="$(mktemp -d)/shot.png"
  watch shot "$png"
  cwebp -quiet -lossless -z 9 -metadata none "$png" -o "$out/$1.webp"
  magick "$png" -alpha off -strip -define png:color-type=2 "$play/$2.png"
}

mkdir -p "$out" "$play"
"$adb" -s "$serial" wait-for-device
until [ "$("$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
  sleep 2
done

"$adb" -s "$serial" install -r "$root/wear/build/outputs/apk/debug/wear-debug.apk" >/dev/null
"$adb" -s "$serial" install -r "$root/wear/build/outputs/apk/androidTest/debug/wear-debug-androidTest.apk" >/dev/null
# Clears the app first, so the captures always show the same decks, counts and session.
watch seed

watch launch
shot decks 1
watch tap Settings
shot settings 2

# Spanish has four plain cards, so one session covers the review screens.
watch launch
watch tap Spanish
watch tap "Start review"
shot question 3
watch tap "Tap to show answer"
shot answer 4
watch tap Good
for _ in 1 2 3; do
  watch tap "Tap to show answer"
  watch tap Good
done
sleep 2
shot finished 5
