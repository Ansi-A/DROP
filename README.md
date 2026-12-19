# DROP

Ultra-lightweight, zero-analytics, 100% offline file-sharing app for **Android** (`minSdk 26`) and **Desktop** (**Windows · Linux · macOS**) powered by a shared pure-Kotlin **6-lane TLS 1.3** engine with per-chunk SHA-256 verification, exact bitset resume, and **1-click USB-C Cable Turbo Mode**.

## Highlights
- **Zero tracking, zero ads, zero cloud, zero Google Play Services.**
- **Phone ↔ Phone:** Automatic 5 GHz Wi-Fi Direct (with automatic 2.4 GHz / Local-Only Hotspot fallback), offline BLE auto-discovery, built-in QR scanner, persistent session, and 1-click APK install for received apps.
- **Phone ↔ PC (Windows · Linux · macOS):** Same-Wi-Fi QR / LAN transfer or **1-click USB-C Cable Turbo** (`adb forward` / `adb reverse`) that works completely offline (even in Airplane Mode).
- **Tiny footprint:** ~1.2 MB minified Android release APK, ~3.4 MB portable Desktop JAR.

## Modules
- `:core-protocol` — Pure Kotlin/JVM binary wire framing, manifest negotiation, chunk offsets, per-chunk SHA-256 verification, and resume bitmap/state codec.
- `:core-transport` — Pure Kotlin/JVM `Transport` abstraction with TCP + TLS 1.3 mutual-auth ephemeral sockets and Short Authentication String (SAS) pairing.
- `:core-engine` — Pure Kotlin/JVM shared 6-lane work-stealing transfer engine, bounded buffer pool, resume checkpoint store, QR matrix encoder, and bootstrap codec (0 Android dependencies).
- `:discovery-local` — Android 5 GHz Wi-Fi Direct, Local-Only Hotspot, offline BLE auto-discovery, LAN NSD, and link telemetry.
- `:app` — Monochrome Jetpack Compose + MVVM Android app, Foreground Service, SAF streaming, top-right **PC** transfer chip, and build-type-gated benchmark harness.
- `:desktop` — Lightweight pure-JVM monochrome Desktop app (Windows / Linux / macOS) with QR receive, drag-and-drop send, and 1-click USB-C Cable Turbo.

## Commands
- `./gradlew verifyHygiene` — Enforces `minSdk >= 26`, zero Android deps in pure-Kotlin modules, release R8 shrinking, and zero analytics/GMS/ads/DI/ORM dependencies.
- `./gradlew test` — Runs unit and integration tests across all modules.
- `./gradlew :app:assembleRelease` — Builds minified, resource-shrunk Android release APK (`app/build/outputs/apk/release/`).
- `./gradlew :desktop:run` — Launches DROP Desktop directly from source.
- `./gradlew :desktop:fatJar` — Builds portable `desktop/build/libs/DROP-desktop.jar` (`java -jar desktop/build/libs/DROP-desktop.jar`).

## Automated Multi-Platform Releases
Pushing a tag like `v2.0.0` triggers `.github/workflows/release.yml`, which verifies hygiene & tests and automatically publishes:
- `DROP-android-release.apk` (Android)
- `DROP-desktop-portable.jar` (Cross-platform JVM)
- Native `.msi` (Windows), `.deb` (Linux), and `.dmg` (macOS) installers via `jpackage`.
