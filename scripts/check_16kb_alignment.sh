#!/usr/bin/env bash
# Verify 16 KB page-size compliance for Android 15+ and Wear OS 6: every PT_LOAD segment of the
# 64-bit ABIs must have p_align of at least 0x4000. The 32-bit armeabi-v7a keeps 4 KB pages.
#
# Looks at the Rust core and, once they are built, at the release APKs, which also have the libraries
# of dependencies such as Anki's engine. Other APKs can be given as arguments.
#
# Finds llvm-readelf in $LLVM_READELF, on PATH (including versioned names like llvm-readelf-N), or
# in the NDK's prebuilt toolchain. macOS has no system llvm-readelf and CI runners may only expose
# versioned names.
set -euo pipefail

READELF="${LLVM_READELF:-}"
if [ -z "$READELF" ]; then
  for c in llvm-readelf llvm-readelf-19 llvm-readelf-18 llvm-readelf-17 llvm-readelf-16; do
    if command -v "$c" >/dev/null; then READELF="$c"; break; fi
  done
fi
if [ -z "$READELF" ]; then
  READELF=$(ls -1 \
    "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf \
    2>/dev/null | head -1 || true)
fi
[ -n "$READELF" ] || { echo "error: llvm-readelf not found (set LLVM_READELF or install LLVM/NDK)" >&2; exit 1; }

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
unpacked="$(mktemp -d)"
trap 'rm -r "$unpacked"' EXIT
if [ "$#" -eq 0 ]; then
  set -- "$ROOT"/{phone,wear}/build/outputs/apk/release/*.apk
fi
for apk in "$@"; do
  [ -f "$apk" ] || continue
  mkdir -p "$unpacked/$(basename "$apk")"
  unzip -q "$apk" 'lib/*' -d "$unpacked/$(basename "$apk")"
done
libs=$(find "$ROOT/wear/src/main/jniLibs" "$ROOT/phone/src/main/jniLibs" "$unpacked" -name '*.so' 2>/dev/null | sort)
if [ -z "$libs" ]; then
  echo "error: no .so files found - run ./gradlew generateBindings first" >&2
  exit 1
fi

fail=0
checked=0
for so in $libs; do
  case "$(basename "$(dirname "$so")")" in
    arm64-v8a | x86_64) ;;
    *) continue ;;
  esac
  # Min p_align across LOAD segments; llvm-readelf -W prints it as the last column. Bash
  # arithmetic handles the 0x-prefixed hex, so this stays portable to BSD awk.
  min_align=0
  first=1
  while read -r align_hex; do
    align=$((align_hex))
    if [ "$first" -eq 1 ] || [ "$align" -lt "$min_align" ]; then
      min_align=$align
      first=0
    fi
  done < <("$READELF" -lW "$so" | awk '/^  LOAD/ {print $NF}')
  checked=$((checked + 1))
  if [ "$min_align" -lt 16384 ]; then
    echo "FAIL: $so has a LOAD segment with p_align $min_align < 16384" >&2
    fail=1
  else
    echo "ok: $so (min LOAD p_align: $min_align)"
  fi
done

if [ "$checked" -eq 0 ]; then
  echo "error: no 64-bit .so files (arm64-v8a/x86_64) found" >&2
  exit 1
fi
exit $fail