#!/bin/bash
# Build sportagy-v8.apk with aapt2 + javac + d8 + zipalign + apksigner
# Auto-detects ANDROID_HOME / ANDROID_SDK_ROOT and JAVA_HOME.
# Pass --check to compile & dex MainActivity.java only (useful without binary res/).
set -euo pipefail

APP="$(cd "$(dirname "$0")" && pwd)"
CHECK_ONLY="${1:-}"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -d "$HOME/workspace/tools/android/sdk" ]; then
  SDK="$HOME/workspace/tools/android/sdk"
fi
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "ERROR: Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi

if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/workspace/tools/android/jdk17" ]; then
  export JAVA_HOME="$HOME/workspace/tools/android/jdk17"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

BT="${ANDROID_BUILD_TOOLS:-$(ls -1d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n1 || true)}"
JAR="${ANDROID_JAR:-$(ls -1 "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n1 || true)}"
if [ -z "$BT" ] || [ ! -d "$BT" ] || [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
  echo "ERROR: build-tools or android.jar not found under $SDK" >&2
  exit 1
fi

OUT="$APP/build"
APK_OUT="${APK_OUT:-$OUT/sportagy-v9.apk}"
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

# 1. compile all java sources (always works, even without binary res/)
JAVA_SOURCES=$(find "$APP/src" -name '*.java')
javac -encoding UTF-8 --release 8 -cp "$JAR" -d "$OUT/classes" $JAVA_SOURCES

# 2. dex
"$BT/d8" --lib "$JAR" --min-api 24 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

if [ "$CHECK_ONLY" = "--check" ]; then
  echo "CHECK OK (javac + d8 succeeded using $BT and $JAR)"
  exit 0
fi

if [ ! -d "$APP/res" ]; then
  echo "ERROR: Missing $APP/res directory (binary icon resources are not stored in git)." >&2
  echo "Tip: run './build.sh --check' to verify Java compilation and DEXing." >&2
  exit 1
fi

# 3. compile resources & link
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$JAR" \
  --manifest "$APP/AndroidManifest.xml" -A "$APP/assets" \
  --min-sdk-version 24 --target-sdk-version 31 "$OUT/res.zip"

# 4. add dex, align, sign
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f "$APP/debug.keystore" ]; then
  keytool -genkeypair -keystore "$APP/debug.keystore" -storepass android -keypass android \
    -alias sportagy -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Sportagy, O=Azez, C=SA" >/dev/null 2>&1
fi
mkdir -p "$(dirname "$APK_OUT")"
"$BT/apksigner" sign --ks "$APP/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$APK_OUT" "$OUT/aligned.apk"
echo "BUILD OK"
ls -la "$APK_OUT"
