#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
if [ ! -d "$SDK/build-tools/35.0.0" ] && [ -d "/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0" ]; then
  SDK="/opt/homebrew/share/android-commandlinetools"
fi
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
BUILD_DIR="$SCRIPT_DIR/build"
DIST_DIR="$REPO_ROOT/dist"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/compiled_res" "$BUILD_DIR/gen" "$DIST_DIR"

"$BT/aapt2" compile --dir "$SCRIPT_DIR/res" -o "$BUILD_DIR/compiled_res/res.zip"
"$BT/aapt2" link \
  -o "$BUILD_DIR/unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$SCRIPT_DIR/AndroidManifest.xml" \
  --java "$BUILD_DIR/gen" \
  "$BUILD_DIR/compiled_res/res.zip"

javac --release 11 \
  -cp "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" \
  "$BUILD_DIR/gen/com/fold8/dex/R.java" \
  "$SCRIPT_DIR/src/com/fold8/dex/"*.java

"$BT/d8" \
  --lib "$ANDROID_JAR" \
  --min-api 31 \
  --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/classes/com/fold8/dex/"*.class

cp "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/classes.dex"
rm -f "$DIST_DIR/fold8-dex-daemon.jar"
(cd "$BUILD_DIR" && zip -q "$DIST_DIR/fold8-dex-daemon.jar" classes.dex && zip -q "$BUILD_DIR/unaligned.apk" classes.dex)

"$BT/zipalign" -f -p 4 "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"

KEYSTORE="${SAMPORT_KEYSTORE:-$SCRIPT_DIR/samport-debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias fold8dex \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass fold8dex123 \
    -keypass fold8dex123 \
    -dname "CN=Samport, OU=Mobile, O=Samport, L=HCMC, S=VN, C=VN"
fi

"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias fold8dex \
  --ks-pass pass:fold8dex123 \
  --key-pass pass:fold8dex123 \
  --out "$DIST_DIR/Samport.apk" \
  "$BUILD_DIR/aligned.apk"

echo "Built Android APK: $DIST_DIR/Samport.apk"
