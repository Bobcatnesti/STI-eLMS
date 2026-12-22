#!/usr/bin/env bash
# Builds a .deb from the compiled Linux binary.
# Usage: build-deb.sh <version> <path-to-sti-elms-binary>
set -euo pipefail

VERSION="${1:?usage: build-deb.sh <version> <binary>}"
BIN="${2:?usage: build-deb.sh <version> <binary>}"
HERE="$(cd "$(dirname "$0")/../.." && pwd)" # repo root
ARCH="$(dpkg --print-architecture)"

ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT

mkdir -p "$ROOT/DEBIAN" \
         "$ROOT/usr/bin" \
         "$ROOT/usr/share/applications" \
         "$ROOT/usr/share/icons/hicolor/256x256/apps" \
         "$ROOT/usr/share/sti-elms"

install -m755 "$BIN" "$ROOT/usr/bin/sti-elms"
install -m644 "$HERE/linux/data/ph.sti.elmscache.desktop" \
    "$ROOT/usr/share/applications/"
install -m644 "$HERE/linux/data/sti-elms.png" \
    "$ROOT/usr/share/icons/hicolor/256x256/apps/sti-elms.png"
install -m644 "$HERE/assets/elms-dict.zstd" \
    "$ROOT/usr/share/sti-elms/elms-dict.zstd"

INSTALLED_SIZE=$(du -sk "$ROOT" | cut -f1)

cat > "$ROOT/DEBIAN/control" <<EOF
Package: sti-elms
Version: $VERSION
Section: web
Priority: optional
Architecture: $ARCH
Installed-Size: $INSTALLED_SIZE
Depends: libglib2.0-0 (>= 2.74), libgtk-3-0 (>= 3.24), libwebkit2gtk-4.1-0 (>= 2.40), libsoup-3.0-0 (>= 3.4), libzstd1
Maintainer: STI eLMS <noreply@localhost>
Description: STI eLMS desktop wrapper with offline caching
 WebView wrapper for elms.sti.edu with a persistent session,
 an offline crawler and Wi-Fi aware caching.
EOF

# mktemp creates the staging root as 0700; the .deb's "/" entry must be 0755.
chmod 755 "$ROOT"
dpkg-deb --build --root-owner-group "$ROOT" "sti-elms_${VERSION}_${ARCH}.deb"
echo "built sti-elms_${VERSION}_${ARCH}.deb"
