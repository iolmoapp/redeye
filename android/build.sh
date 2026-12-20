#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_DIR="$ROOT_DIR/android"
DIST_DIR="$ROOT_DIR/dist"
SKIP_TESTS=0

for arg in "$@"; do
  case "$arg" in
    --skip-tests) SKIP_TESTS=1 ;;
  esac
done

# Auto-detect Android SDK when ANDROID_HOME is not set
if [[ -z "${ANDROID_HOME:-}" ]]; then
  if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
    export ANDROID_HOME="$ANDROID_SDK_ROOT"
  elif [[ -d "$HOME/Library/Android/sdk" ]]; then
    export ANDROID_HOME="$HOME/Library/Android/sdk"
  elif [[ -d "/usr/local/lib/android/sdk" ]]; then
    export ANDROID_HOME="/usr/local/lib/android/sdk"
  fi
fi

if [[ -z "${ANDROID_HOME:-}" || ! -d "$ANDROID_HOME" ]]; then
  echo "Error: ANDROID_HOME is not set and Android SDK was not found." >&2
  exit 1
fi
export ANDROID_SDK_ROOT="$ANDROID_HOME"

if [[ -x "$ANDROID_DIR/gradlew" ]]; then
  GRADLE_CMD="$ANDROID_DIR/gradlew"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE_CMD="gradle"
else
  echo "Error: gradle not found on PATH (and no android/gradlew present)." >&2
  exit 1
fi

TMP_KEYSTORE=""
cleanup() {
  if [[ -n "$TMP_KEYSTORE" && -f "$TMP_KEYSTORE" ]]; then
    rm -f "$TMP_KEYSTORE"
  fi
}
trap cleanup EXIT

# Resolve release signing keystore:
# 1. ANDROID_KEYSTORE_BASE64 env var (CI secret for consistent upgrade signatures)
# 2. REDEYE_ANDROID_KEYSTORE file path
# 3. Local auto-generated signing key at ~/.android/redeye-signing.keystore
if [[ -n "${ANDROID_KEYSTORE_BASE64:-}" ]]; then
  TMP_KEYSTORE="$(mktemp "${TMPDIR:-/tmp}/redeye-ks.XXXXXX.jks")"
  printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode > "$TMP_KEYSTORE"
  export REDEYE_ANDROID_KEYSTORE="$TMP_KEYSTORE"
elif [[ -z "${REDEYE_ANDROID_KEYSTORE:-}" ]]; then
  LOCAL_KS="$HOME/.android/redeye-signing.keystore"
  mkdir -p "$(dirname "$LOCAL_KS")"
  if [[ ! -f "$LOCAL_KS" ]]; then
    echo "Generating local Android signing keystore at $LOCAL_KS..."
    keytool -genkeypair -noprompt \
      -keystore "$LOCAL_KS" \
      -alias redeye \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass redeye-local -keypass redeye-local \
      -dname "CN=RedEye,O=iolmoapp"
  fi
  export REDEYE_ANDROID_KEYSTORE="$LOCAL_KS"
  export REDEYE_ANDROID_KEYSTORE_PASS="redeye-local"
  export REDEYE_ANDROID_KEY_ALIAS="redeye"
  export REDEYE_ANDROID_KEY_PASS="redeye-local"
fi

cd "$ANDROID_DIR"

if [[ "$SKIP_TESTS" -eq 0 ]]; then
  echo "Running Android unit tests..."
  "$GRADLE_CMD" --no-daemon testReleaseUnitTest
fi

echo "Building signed release APK..."
"$GRADLE_CMD" --no-daemon assembleRelease

APK_SRC="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "$APK_SRC" ]]; then
  echo "Error: expected signed APK not found at $APK_SRC" >&2
  exit 1
fi

mkdir -p "$DIST_DIR"
cp "$APK_SRC" "$DIST_DIR/RedEye-Android.apk"

# Verify APK signature with Android build-tools apksigner if available
BUILD_TOOLS="$(ls -d "$ANDROID_HOME/build-tools"/* 2>/dev/null | sort -V | tail -n 1 || true)"
if [[ -n "$BUILD_TOOLS" && -x "$BUILD_TOOLS/apksigner" ]]; then
  echo "Verifying APK signature..."
  "$BUILD_TOOLS/apksigner" verify "$DIST_DIR/RedEye-Android.apk"
fi

echo "Done:"
ls -lh "$DIST_DIR/RedEye-Android.apk"
