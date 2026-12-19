#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
JAR_PATH="$ROOT_DIR/desktop/build/libs/DROP-desktop.jar"
STAGE="$ROOT_DIR/build/deb-pkg"
OUT_DEB="$ROOT_DIR/build/deb-out/drop_2.0.0_all.deb"

if [[ ! -f "$JAR_PATH" ]]; then
  echo "Missing $JAR_PATH — run ./gradlew :desktop:fatJar first." >&2
  exit 1
fi

rm -rf "$STAGE"
mkdir -p \
  "$STAGE/DEBIAN" \
  "$STAGE/opt/drop" \
  "$STAGE/usr/bin" \
  "$STAGE/usr/share/applications" \
  "$STAGE/usr/share/icons/hicolor/scalable/apps" \
  "$ROOT_DIR/build/deb-out"

cp "$JAR_PATH" "$STAGE/opt/drop/DROP-desktop.jar"

cat > "$STAGE/usr/bin/drop" <<'EOF'
#!/usr/bin/env bash
exec java -jar /opt/drop/DROP-desktop.jar "$@"
EOF
chmod 755 "$STAGE/usr/bin/drop"

cat > "$STAGE/usr/share/icons/hicolor/scalable/apps/drop.svg" <<'EOF'
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
  <rect width="108" height="108" rx="22" fill="#000000"/>
  <path fill="#FFFFFF" d="M28,23 C26,23 25,25 26,27 L30,33 C31,34 32,35 34,35 L55,35 C66,35 72,43 72,54 C72,65 66,73 55,73 L32,73 C30,73 29,74 28,76 L24,82 C23,84 24,86 26,86 L56,86 C75,86 85,73 85,54 C85,35 75,23 56,23 Z"/>
  <path fill="#FFFFFF" d="M21,51 C23,44 27,40 33,40 L51,40 L51,35.5 C51,34.4 52.3,33.8 53.1,34.5 L63.5,43.5 C64.2,44.1 64.2,45.2 63.5,45.8 L53.1,54.5 C52.3,55.2 51,54.6 51,53.5 L51,49 L30,49 C26,49 23.5,50 21,51 Z"/>
  <path fill="#FFFFFF" d="M65,58 C63,64 59,67 53,67 L35,67 L35,71.5 C35,72.6 33.7,73.2 32.9,72.5 L22.5,63.5 C21.8,62.9 21.8,61.8 22.5,61.2 L32.9,52.5 C33.7,51.8 35,52.4 35,53.5 L35,58 L56,58 C60,58 62.5,57.5 65,58 Z"/>
</svg>
EOF

cat > "$STAGE/usr/share/applications/drop.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=DROP
Comment=Offline 6-lane TLS 1.3 file sharing + USB-C Turbo
Exec=/usr/bin/drop
Icon=drop
Terminal=false
Categories=Network;Utility;
EOF

cat > "$STAGE/DEBIAN/control" <<'EOF'
Package: drop
Version: 2.0.0
Section: net
Priority: optional
Architecture: all
Maintainer: DROP Open Source
Description: Ultra-lightweight offline file sharing (6-lane TLS 1.3 + USB-C)
 Direct, zero-tracking offline file transfer between Android, Linux, Windows, and macOS.
EOF

chmod 755 "$STAGE/DEBIAN"
chmod 644 "$STAGE/DEBIAN/control"
dpkg-deb --build "$STAGE" "$OUT_DEB"
ls -lh "$OUT_DEB"
