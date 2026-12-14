#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
PREFIX="${PREFIX:-$HOME/.local}"

mkdir -p "$PREFIX/bin" "$PREFIX/share/redeye/icons" "$PREFIX/share/applications" "$PREFIX/share/icons/hicolor/512x512/apps"
install -m 755 "$HERE/bin/redeye" "$PREFIX/bin/redeye"
install -m 644 "$HERE/share/redeye/icons/"*.png "$PREFIX/share/redeye/icons/"
install -m 644 "$HERE/share/redeye/icons/mug-hero.png" "$PREFIX/share/icons/hicolor/512x512/apps/redeye.png"
sed "s|^Exec=.*|Exec=$PREFIX/bin/redeye|" "$HERE/redeye.desktop" > "$PREFIX/share/applications/redeye.desktop"

echo "Installed RedEye to $PREFIX/bin/redeye"
echo "Run '$PREFIX/bin/redeye' or launch RedEye from your applications menu."
