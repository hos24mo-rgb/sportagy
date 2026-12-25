#!/bin/bash
# Build sportagy-v7.apk with aapt2 + javac + d8 + zipalign + apksigner (debug key)
set -e
APP=$HOME/workspace/sportagy-app
TOOLS=$HOME/workspace/tools/android
export JAVA_HOME=$TOOLS/jdk17
export PATH=$JAVA_HOME/bin:$PATH
BT=$TOOLS/sdk/build-tools/android-14
JAR=$TOOLS/sdk/platforms/android-34/android.jar
OUT=$APP/build
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

# 1. compile resources
find "$APP/res" -type f > "$OUT/reslist.txt"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$JAR" \
  --manifest "$APP/AndroidManifest.xml" -A "$APP/assets" \
  --min-sdk-version 24 --target-sdk-version 31 "$OUT/res.zip"

# 2. compile java
javac -encoding UTF-8 --release 8 -cp "$JAR" -d "$OUT/classes" \
  "$APP/src/com/azez/sportagy/MainActivity.java"

# 3. dex
"$BT/d8" --lib "$JAR" --min-api 24 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

# 4. add dex to apk, align, sign (debug key, generated once)
cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f "$APP/debug.keystore" ]; then
  keytool -genkeypair -keystore "$APP/debug.keystore" -storepass android -keypass android \
    -alias sportagy -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Sportagy, O=Azez, C=SA" >/dev/null 2>&1
fi
mkdir -p "$HOME/workspace/your_files"
"$BT/apksigner" sign --ks "$APP/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$HOME/workspace/your_files/sportagy-v7.apk" "$OUT/aligned.apk"
echo "BUILD OK"
ls -la "$HOME/workspace/your_files/sportagy-v7.apk"
