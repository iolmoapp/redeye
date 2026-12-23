#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
LINUX_DIR="$ROOT_DIR/linux"
BUILD_DIR="$LINUX_DIR/build"
DIST_DIR="$ROOT_DIR/dist"

ARCH="$(uname -m)"
case "$ARCH" in
  x86_64)  DEB_ARCH="amd64"; PKG_ARCH="x86_64" ;;
  aarch64) DEB_ARCH="arm64"; PKG_ARCH="arm64" ;;
  *)       DEB_ARCH="$ARCH"; PKG_ARCH="$ARCH" ;;
esac

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR" "$DIST_DIR"

echo "Compiling RedEye for Linux ($PKG_ARCH)..."
gcc -O2 -Wall -Wextra \
  "$LINUX_DIR/src/main.c" \
  -o "$BUILD_DIR/redeye" \
  $(pkg-config --cflags --libs gtk+-3.0 ayatana-appindicator3-0.1)

echo "Checking linked GLIBC symbol floor..."
objdump -T "$BUILD_DIR/redeye" | grep -oE 'GLIBC_[0-9.]+' | sort -Vu | tail -n 5 || true

echo "Building portable tarball..."
TAR_ROOT="$BUILD_DIR/redeye-linux-$PKG_ARCH"
mkdir -p \
  "$TAR_ROOT/bin" \
  "$TAR_ROOT/share/redeye/icons" \
  "$TAR_ROOT/share/gnome-shell/extensions" \
  "$TAR_ROOT/share/plasma/plasmoids"
cp "$BUILD_DIR/redeye" "$TAR_ROOT/bin/redeye"
cp "$ROOT_DIR/assets/icons/tray-awake.png" "$TAR_ROOT/share/redeye/icons/tray-awake.png"
cp "$ROOT_DIR/assets/icons/tray-normal.png" "$TAR_ROOT/share/redeye/icons/tray-normal.png"
cp "$ROOT_DIR/assets/icons/redeye-512.png" "$TAR_ROOT/share/redeye/icons/mug-hero.png"
cp -R "$LINUX_DIR/widgets/gnome-extension/redeye@iolmoapp.com" "$TAR_ROOT/share/gnome-shell/extensions/"
cp -R "$LINUX_DIR/widgets/plasma-plasmoid/org.iolmoapp.redeye" "$TAR_ROOT/share/plasma/plasmoids/"
cp "$LINUX_DIR/packaging/redeye.desktop" "$TAR_ROOT/redeye.desktop"
cp "$LINUX_DIR/packaging/install.sh" "$TAR_ROOT/install.sh"
chmod +x "$TAR_ROOT/bin/redeye" "$TAR_ROOT/install.sh"
tar -C "$BUILD_DIR" -czf "$DIST_DIR/RedEye-Linux-$PKG_ARCH.tar.gz" "redeye-linux-$PKG_ARCH"

echo "Building Debian/Ubuntu .deb package..."
DEB_ROOT="$BUILD_DIR/deb"
mkdir -p \
  "$DEB_ROOT/DEBIAN" \
  "$DEB_ROOT/usr/bin" \
  "$DEB_ROOT/usr/share/applications" \
  "$DEB_ROOT/usr/share/redeye/icons" \
  "$DEB_ROOT/usr/share/icons/hicolor/512x512/apps" \
  "$DEB_ROOT/usr/share/gnome-shell/extensions" \
  "$DEB_ROOT/usr/share/plasma/plasmoids"

cp "$BUILD_DIR/redeye" "$DEB_ROOT/usr/bin/redeye"
cp "$LINUX_DIR/packaging/redeye.desktop" "$DEB_ROOT/usr/share/applications/redeye.desktop"
cp "$ROOT_DIR/assets/icons/tray-awake.png" "$DEB_ROOT/usr/share/redeye/icons/tray-awake.png"
cp "$ROOT_DIR/assets/icons/tray-normal.png" "$DEB_ROOT/usr/share/redeye/icons/tray-normal.png"
cp "$ROOT_DIR/assets/icons/redeye-512.png" "$DEB_ROOT/usr/share/redeye/icons/mug-hero.png"
cp "$ROOT_DIR/assets/icons/redeye-512.png" "$DEB_ROOT/usr/share/icons/hicolor/512x512/apps/redeye.png"
cp -R "$LINUX_DIR/widgets/gnome-extension/redeye@iolmoapp.com" "$DEB_ROOT/usr/share/gnome-shell/extensions/"
cp -R "$LINUX_DIR/widgets/plasma-plasmoid/org.iolmoapp.redeye" "$DEB_ROOT/usr/share/plasma/plasmoids/"

cat > "$DEB_ROOT/DEBIAN/control" <<EOF
Package: redeye
Version: 1.2
Section: utils
Priority: optional
Architecture: $DEB_ARCH
Depends: libgtk-3-0t64 | libgtk-3-0, libayatana-appindicator3-1, polkitd | policykit-1
Maintainer: iolmoapp <https://github.com/iolmoapp/redeye>
Description: One-click system sleep lock for your top bar
 RedEye keeps your Linux laptop awake (including lid close) with a single
 click from the top bar, GNOME Quick Settings, KDE Plasma widget, or dashboard.
EOF

dpkg-deb --build --root-owner-group "$DEB_ROOT" "$DIST_DIR/RedEye-Linux-$PKG_ARCH.deb"

ls -lh "$DIST_DIR/RedEye-Linux-$PKG_ARCH.deb" "$DIST_DIR/RedEye-Linux-$PKG_ARCH.tar.gz"
