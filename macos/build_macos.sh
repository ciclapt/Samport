#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DIST_DIR="$REPO_ROOT/dist"
APP_BUNDLE="$DIST_DIR/Samport.app"

rm -rf "$APP_BUNDLE"
mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"

cp "$SCRIPT_DIR/Info.plist" "$APP_BUNDLE/Contents/Info.plist"
cp -X "$SCRIPT_DIR/AppIcon.icns" "$APP_BUNDLE/Contents/Resources/AppIcon.icns"
cp -X "$REPO_ROOT/cli/samport-dex.py" "$APP_BUNDLE/Contents/Resources/fold8-dex.py"

if [ -f "$DIST_DIR/Samport.apk" ]; then
  cp -X "$DIST_DIR/Samport.apk" "$APP_BUNDLE/Contents/Resources/Samport.apk"
  cp -X "$DIST_DIR/Samport.apk" "$APP_BUNDLE/Contents/Resources/Fold8DeX.apk"
fi
if [ -f "$DIST_DIR/fold8-dex-daemon.jar" ]; then
  cp -X "$DIST_DIR/fold8-dex-daemon.jar" "$APP_BUNDLE/Contents/Resources/fold8-dex-daemon.jar"
fi

swiftc -O \
  -target arm64-apple-macos12.0 \
  -framework Cocoa \
  -framework AVFoundation \
  -framework CoreMedia \
  -framework VideoToolbox \
  -framework AudioToolbox \
  -framework UserNotifications \
  "$SCRIPT_DIR/SamportApp.swift" \
  -o "/tmp/Samport-arm64"

swiftc -O \
  -target x86_64-apple-macos12.0 \
  -framework Cocoa \
  -framework AVFoundation \
  -framework CoreMedia \
  -framework VideoToolbox \
  -framework AudioToolbox \
  -framework UserNotifications \
  "$SCRIPT_DIR/SamportApp.swift" \
  -o "/tmp/Samport-x86_64"

/usr/bin/lipo -create "/tmp/Samport-arm64" "/tmp/Samport-x86_64" -output "$APP_BUNDLE/Contents/MacOS/Samport"
rm -f "/tmp/Samport-arm64" "/tmp/Samport-x86_64"

rm -rf "/tmp/Samport-clean.app"
/usr/bin/ditto --norsrc "$APP_BUNDLE" "/tmp/Samport-clean.app"
/usr/bin/xattr -cr "/tmp/Samport-clean.app"
/usr/bin/codesign --force --deep --sign - "/tmp/Samport-clean.app"
rm -rf "$APP_BUNDLE"
/usr/bin/ditto --norsrc "/tmp/Samport-clean.app" "$APP_BUNDLE"
rm -rf "/tmp/Samport-clean.app"

echo "Built macOS Application: $APP_BUNDLE"
