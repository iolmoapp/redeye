#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MACOS_DIR="$ROOT_DIR/macos"
BUILD_DIR="$MACOS_DIR/build"
DIST_DIR="$ROOT_DIR/dist"
APP_BUNDLE="$BUILD_DIR/RedEye.app"

rm -rf "$BUILD_DIR"
mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources" "$DIST_DIR"

SOURCES=(
  "$MACOS_DIR/Sources/SleepController.swift"
  "$MACOS_DIR/Sources/DashboardView.swift"
  "$MACOS_DIR/Sources/main.swift"
)

echo "Compiling arm64 slice..."
swiftc -O -target arm64-apple-macosx14.0 \
  -framework AppKit -framework SwiftUI -framework IOKit \
  "${SOURCES[@]}" -o "$BUILD_DIR/RedEye-arm64"

echo "Compiling x86_64 slice..."
swiftc -O -target x86_64-apple-macosx14.0 \
  -framework AppKit -framework SwiftUI -framework IOKit \
  "${SOURCES[@]}" -o "$BUILD_DIR/RedEye-x86_64"

echo "Creating Universal binary..."
lipo -create "$BUILD_DIR/RedEye-arm64" "$BUILD_DIR/RedEye-x86_64" \
  -output "$APP_BUNDLE/Contents/MacOS/RedEye"

cp "$MACOS_DIR/Resources/Info.plist" "$APP_BUNDLE/Contents/Info.plist"
cp "$ROOT_DIR/assets/icons/redeye.icns" "$APP_BUNDLE/Contents/Resources/AppIcon.icns"
cp "$ROOT_DIR/assets/icons/redeye-512.png" "$APP_BUNDLE/Contents/Resources/mug-hero.png"

echo "Ad-hoc signing RedEye.app..."
codesign --force --deep --sign - "$APP_BUNDLE"
codesign -v "$APP_BUNDLE"

echo "Packaging ZIP..."
ditto -c -k --sequesterRsrc --keepParent "$APP_BUNDLE" "$DIST_DIR/RedEye-macOS-Universal.zip"

echo "Packaging DMG..."
DMG_STAGING="$BUILD_DIR/dmg-staging"
rm -rf "$DMG_STAGING"
mkdir -p "$DMG_STAGING"
cp -R "$APP_BUNDLE" "$DMG_STAGING/"
ln -s /Applications "$DMG_STAGING/Applications"
hdiutil create -volname "RedEye" -srcfolder "$DMG_STAGING" -ov -format UDZO \
  "$DIST_DIR/RedEye-macOS-Universal.dmg"

echo "Done:"
ls -lh "$DIST_DIR/RedEye-macOS-Universal.zip" "$DIST_DIR/RedEye-macOS-Universal.dmg"
