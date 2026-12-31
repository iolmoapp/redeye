#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MACOS_DIR="$ROOT_DIR/macos"
BUILD_DIR="$MACOS_DIR/build"
DIST_DIR="$ROOT_DIR/dist"
APP_BUNDLE="$BUILD_DIR/RedEye.app"
EXT_BUNDLE="$APP_BUNDLE/Contents/PlugIns/RedEyeControls.appex"

rm -rf "$BUILD_DIR"
mkdir -p \
  "$APP_BUNDLE/Contents/MacOS" \
  "$APP_BUNDLE/Contents/Resources" \
  "$EXT_BUNDLE/Contents/MacOS" \
  "$EXT_BUNDLE/Contents/Resources/Metadata.appintents" \
  "$DIST_DIR"

SOURCES=(
  "$MACOS_DIR/Sources/SleepController.swift"
  "$MACOS_DIR/Sources/DashboardView.swift"
  "$MACOS_DIR/Sources/main.swift"
)

echo "Compiling RedEye arm64 slice..."
swiftc -O -target arm64-apple-macosx14.0 \
  -framework AppKit -framework SwiftUI -framework IOKit -framework WidgetKit \
  "${SOURCES[@]}" -o "$BUILD_DIR/RedEye-arm64"

echo "Compiling RedEye x86_64 slice..."
swiftc -O -target x86_64-apple-macosx14.0 \
  -framework AppKit -framework SwiftUI -framework IOKit -framework WidgetKit \
  "${SOURCES[@]}" -o "$BUILD_DIR/RedEye-x86_64"

echo "Creating RedEye Universal binary..."
lipo -create "$BUILD_DIR/RedEye-arm64" "$BUILD_DIR/RedEye-x86_64" \
  -output "$APP_BUNDLE/Contents/MacOS/RedEye"

cp "$MACOS_DIR/Resources/Info.plist" "$APP_BUNDLE/Contents/Info.plist"
cp "$ROOT_DIR/assets/icons/redeye.icns" "$APP_BUNDLE/Contents/Resources/AppIcon.icns"
cp "$ROOT_DIR/assets/icons/redeye-512.png" "$APP_BUNDLE/Contents/Resources/mug-hero.png"

echo "Compiling RedEyeControls WidgetKit extension (arm64 + x86_64)..."
swiftc -O -parse-as-library -application-extension \
  -module-name RedEyeControls \
  -target arm64-apple-macosx14.0 \
  -Xlinker -e -Xlinker _NSExtensionMain \
  -framework AppKit -framework SwiftUI -framework WidgetKit -framework AppIntents -framework IOKit \
  "$MACOS_DIR/Sources/RedEyeControls.swift" -o "$BUILD_DIR/RedEyeControls-arm64"

swiftc -O -parse-as-library -application-extension \
  -module-name RedEyeControls \
  -target x86_64-apple-macosx14.0 \
  -Xlinker -e -Xlinker _NSExtensionMain \
  -framework AppKit -framework SwiftUI -framework WidgetKit -framework AppIntents -framework IOKit \
  "$MACOS_DIR/Sources/RedEyeControls.swift" -o "$BUILD_DIR/RedEyeControls-x86_64"

echo "Creating RedEyeControls Universal binary..."
lipo -create "$BUILD_DIR/RedEyeControls-arm64" "$BUILD_DIR/RedEyeControls-x86_64" \
  -output "$EXT_BUNDLE/Contents/MacOS/RedEyeControls"

cp "$MACOS_DIR/Resources/RedEyeControls-Info.plist" "$EXT_BUNDLE/Contents/Info.plist"

echo "Generating AppIntents metadata for RedEyeControls..."
extract_mangled_type() {
  local qualified="$1"
  nm "$BUILD_DIR/RedEyeControls-arm64" | awk '{print $3}' | grep -E '^_\$s14RedEyeControls.*Mn$' | while read -r sym; do
    local demangled
    demangled="$(swift demangle "${sym#_}")"
    if [[ "$demangled" == *"${qualified}" ]]; then
      local raw="${sym#_\$s}"
      echo "${raw%Mn}"
      return 0
    fi
  done
}

SET_MANGLED="$(extract_mangled_type 'RedEyeControls.SetRedEyeAwakeIntent')"
TOGGLE_MANGLED="$(extract_mangled_type 'RedEyeControls.ToggleRedEyeIntent')"
if [[ -z "$SET_MANGLED" || -z "$TOGGLE_MANGLED" ]]; then
  echo "ERROR: Failed to extract Swift mangled names (SET=$SET_MANGLED, TOGGLE=$TOGGLE_MANGLED)" >&2
  exit 1
fi
echo "  SetRedEyeAwakeIntent -> $SET_MANGLED"
echo "  ToggleRedEyeIntent   -> $TOGGLE_MANGLED"

cat > "$EXT_BUNDLE/Contents/Resources/Metadata.appintents/version.json" <<'EOF'
{
  "toolsVersion" : "17F42",
  "version" : "3.0"
}
EOF

cat > "$EXT_BUNDLE/Contents/Resources/Metadata.appintents/extract.actionsdata" <<EOF
{"actions":{"SetRedEyeAwakeIntent":{"assistantDefinedSchemaTraits":[],"assistantDefinedSchemas":[],"authenticationPolicy":0,"availabilityAnnotations":{"LNPlatformNameMACOS":{"introducedVersion":"26.0"},"LNPlatformNameWildcard":{"introducedVersion":"*"}},"descriptionMetadata":{"descriptionText":{"alternatives":[],"key":"Cycle RedEye between Off, Kernel Awake, and Kernel + Screen."},"searchKeywords":[]},"effectiveBundleIdentifiers":[],"fullyQualifiedTypeName":"RedEyeControls.SetRedEyeAwakeIntent","identifier":"SetRedEyeAwakeIntent","isAuthPolExplicit":false,"isDiscoverable":true,"mangledTypeName":"${SET_MANGLED}","mangledTypeNameByBundleIdentifier":{},"mangledTypeNameByBundleIdentifierV2":{},"mangledTypeNameV2":"${SET_MANGLED}","openAppWhenRun":false,"outputFlags":0,"parameters":[{"capabilities":0,"dynamicOptionsSupport":0,"inputConnectionBehavior":0,"isInput":false,"isOptional":false,"name":"value","resolvableInputTypes":[{"kindValue":0,"valueType":{"primitive":{"wrapper":{"typeIdentifier":1}}}}],"title":{"alternatives":[],"key":"Keep Awake"},"typeSpecificMetadata":[],"valueType":{"primitive":{"wrapper":{"typeIdentifier":1}}}}],"presentationStyle":0,"requiredCapabilities":[],"supportedModes":1,"systemProtocolMetadata":["com.apple.link.systemProtocol.SetValue",{"empty":{}}],"systemProtocolMetadataV2":["com.apple.link.systemProtocol.SetValue",{"empty":{}}],"systemProtocols":["com.apple.link.systemProtocol.SetValue"],"title":{"alternatives":[],"key":"Cycle RedEye Mode"},"typeSpecificMetadata":[],"visibilityMetadata":{"assistantOnly":false,"isDiscoverable":true}},"ToggleRedEyeIntent":{"assistantDefinedSchemaTraits":[],"assistantDefinedSchemas":[],"authenticationPolicy":0,"availabilityAnnotations":{"LNPlatformNameMACOS":{"introducedVersion":"14.0"},"LNPlatformNameWildcard":{"introducedVersion":"*"}},"descriptionMetadata":{"descriptionText":{"alternatives":[],"key":"Cycle RedEye between Off, Kernel Awake, and Kernel + Screen."},"searchKeywords":[]},"effectiveBundleIdentifiers":[],"fullyQualifiedTypeName":"RedEyeControls.ToggleRedEyeIntent","identifier":"ToggleRedEyeIntent","isAuthPolExplicit":false,"isDiscoverable":true,"mangledTypeName":"${TOGGLE_MANGLED}","mangledTypeNameByBundleIdentifier":{},"mangledTypeNameByBundleIdentifierV2":{},"mangledTypeNameV2":"${TOGGLE_MANGLED}","openAppWhenRun":false,"outputFlags":0,"parameters":[],"presentationStyle":0,"requiredCapabilities":[],"supportedModes":1,"systemProtocolMetadata":[],"systemProtocolMetadataV2":[],"systemProtocols":[],"title":{"alternatives":[],"key":"Cycle RedEye Mode"},"typeSpecificMetadata":[],"visibilityMetadata":{"assistantOnly":false,"isDiscoverable":true}}},"assistantEntities":[],"assistantIntentNegativePhrases":[],"assistantIntents":[],"autoShortcuts":[],"entities":{},"enums":[],"generator":{"name":"redeye-build","version":"17F42"},"negativePhrases":[],"queries":{},"shortcutTileColor":14,"version":1}
EOF

python3 -m json.tool "$EXT_BUNDLE/Contents/Resources/Metadata.appintents/extract.actionsdata" > /dev/null

echo "Ad-hoc signing RedEyeControls.appex (sandboxed) then RedEye.app..."
codesign --force --sign - \
  --entitlements "$MACOS_DIR/Resources/RedEyeControls.entitlements" \
  "$EXT_BUNDLE"
codesign --force --sign - "$APP_BUNDLE"
codesign --verify --deep --strict "$APP_BUNDLE"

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
