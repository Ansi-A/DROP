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
  <defs>
    <linearGradient id="gTop" x1="20" y1="44" x2="64" y2="44" gradientUnits="userSpaceOnUse">
      <stop offset="0%" stop-color="#666666"/>
      <stop offset="35%" stop-color="#DCDCDC"/>
      <stop offset="100%" stop-color="#FFFFFF"/>
    </linearGradient>
    <linearGradient id="gBot" x1="67" y1="64" x2="22" y2="64" gradientUnits="userSpaceOnUse">
      <stop offset="0%" stop-color="#666666"/>
      <stop offset="35%" stop-color="#DCDCDC"/>
      <stop offset="100%" stop-color="#FFFFFF"/>
    </linearGradient>
  </defs>
  <rect width="108" height="108" rx="22" fill="#000000"/>
  <path fill="#FFFFFF" d="M29,18 C27,18 26,20.2 27.2,22 L32.5,30 C33.4,31.3 34.8,32 36.4,32 L54,32 C66.5,32 73,41.2 73,54 C73,66.8 66.5,76 54,76 L34.5,76 C32.8,76 31.3,76.8 30.4,78.2 L25.2,86 C24,87.8 25.2,90 27.4,90 L55,90 C76.5,90 88,75.5 88,54 C88,32.5 76.5,18 55,18 Z"/>
  <path fill="url(#gTop)" d="M20,51.5 C21.8,43.5 26.2,39 33,39 L49.5,39 L49.5,34.2 C49.5,33 50.9,32.3 51.8,33.1 L63.2,43 C64,43.7 64,44.9 63.2,45.6 L51.8,55.1 C50.9,55.9 49.5,55.2 49.5,54 L49.5,49 L30.5,49 C26,49 22.8,50 20,51.5 Z"/>
  <path fill="url(#gBot)" d="M66.5,57 C64.7,64.8 60.2,69 53.5,69 L37,69 L37,73.8 C37,75 35.6,75.7 34.7,74.9 L23.3,65 C22.5,64.3 22.5,63.1 23.3,62.4 L34.7,52.9 C35.6,52.1 37,52.8 37,54 L37,59 L56,59 C60.5,59 63.7,58.2 66.5,57 Z"/>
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
