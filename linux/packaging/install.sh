#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
PREFIX="${PREFIX:-$HOME/.local}"

mkdir -p \
  "$PREFIX/bin" \
  "$PREFIX/share/redeye/icons" \
  "$PREFIX/share/applications" \
  "$PREFIX/share/icons/hicolor/512x512/apps" \
  "$PREFIX/share/gnome-shell/extensions" \
  "$PREFIX/share/plasma/plasmoids"

install -m 755 "$HERE/bin/redeye" "$PREFIX/bin/redeye"
install -m 644 "$HERE/share/redeye/icons/"*.png "$PREFIX/share/redeye/icons/"
install -m 644 "$HERE/share/redeye/icons/mug-hero.png" "$PREFIX/share/icons/hicolor/512x512/apps/redeye.png"
sed "s|Exec=/usr/bin/redeye|Exec=$PREFIX/bin/redeye|g" "$HERE/redeye.desktop" > "$PREFIX/share/applications/redeye.desktop"

if [ -d "$HERE/share/gnome-shell/extensions/redeye@iolmoapp.com" ]; then
  rm -rf "$PREFIX/share/gnome-shell/extensions/redeye@iolmoapp.com"
  cp -R "$HERE/share/gnome-shell/extensions/redeye@iolmoapp.com" "$PREFIX/share/gnome-shell/extensions/"
fi

if [ -d "$HERE/share/plasma/plasmoids/org.iolmoapp.redeye" ]; then
  rm -rf "$PREFIX/share/plasma/plasmoids/org.iolmoapp.redeye"
  cp -R "$HERE/share/plasma/plasmoids/org.iolmoapp.redeye" "$PREFIX/share/plasma/plasmoids/"
fi

echo "Installed RedEye to $PREFIX/bin/redeye"
echo "Run '$PREFIX/bin/redeye' or launch RedEye from your applications menu."
echo "GNOME Quick Settings toggle: gnome-extensions enable redeye@iolmoapp.com"
echo "KDE Plasma widget: right-click Panel/Desktop -> Add Widgets -> RedEye"
