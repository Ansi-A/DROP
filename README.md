# DROP

**Fast, 100% offline, peer-to-peer file sharing for Android, Windows, Linux, and macOS.**

[![Platform](https://img.shields.io/badge/platform-Android%20%7C%20Windows%20%7C%20Linux%20%7C%20macOS-black)](#installation)
[![Android](https://img.shields.io/badge/Android-API%2026%2B-black)](#installation)
[![Engine](https://img.shields.io/badge/transport-Multi--Lane%20TLS%201.3-black)](#security--reliability)
[![Privacy](https://img.shields.io/badge/telemetry-Zero%20Analytics%20%2F%20Zero%20Cloud-black)](#privacy-first-by-construction)

DROP transfers files directly between devices over **Wi-Fi Direct**, **Mobile Hotspot / LAN**, or **USB-C Cable Turbo** — with **no internet, no accounts, no cloud servers, no ads, and no tracking**. Both the Android app and Desktop app run on the same pure-Kotlin multi-lane TLS 1.3 transfer engine.

---

## Features

- **Phone ↔ Phone (Android 8.0+ / API 26–35)**
  - Automatic 5 GHz Wi-Fi Direct with automatic 2.4 GHz / Local-Only Hotspot fallback.
  - Offline BLE discovery and built-in QR code pairing.
  - Persistent paired sessions, multi-file & APK transfers, and 1-tap APK install for received apps.
  - Public `Downloads/DROP` storage via `MediaStore.Downloads` (Android 10+) and legacy public storage (Android 8–9).
- **Phone ↔ PC (Windows · Linux · macOS)**
  - **2-way transfers** (Phone → PC and PC → Phone) with QR pairing, drag-and-drop send, and live link diagnostics.
  - **1-Click USB-C Cable Turbo:** Uses scoped `adb forward` / `adb reverse` tunnels (`tcp:44590` / `tcp:44591` → `44589`) to transfer directly over a USB cable — works completely offline, even in **Airplane Mode**.
- **Resilient Multi-Lane Engine**
  - Parallel TLS 1.3 streaming (up to 6 lanes depending on transfer size) with work-stealing and automatic lane failover.
  - Exact chunk-level resume with per-chunk SHA-256 verification and on-disk integrity checks.
  - Deterministic `Cancel` / `Cancel-ACK` handshake so both devices stop immediately without leaving corrupted files behind.
- **Minimal Footprint**
  - Monochrome UI with zero bloatware, zero Google Play Services, and zero third-party analytics SDKs.
  - ~1.2 MB minified Android release APK · ~3.4 MB portable Desktop JAR.

---

## Security & Reliability

DROP is built around verifiable, defense-in-depth guarantees rather than trust-on-first-packet shortcuts:

| Layer | Implementation |
|---|---|
| **Transport Encryption** | Mutual-auth TLS 1.3 over ephemeral per-session X.509 certificates (strict certificate validity checks; TLS 1.2 fallback restricted to older Android runtimes where required). |
| **Peer Authentication** | 6-digit Short Authentication String (SAS) confirmation + SHA-256 certificate fingerprint pinning (`PeerTrustPolicy`). Unknown peers—including `127.0.0.1` / `::1`—never bypass explicit approval. Helper lanes must present the exact same certificate identity as the primary lane. |
| **Data Integrity & Resume** | Every chunk is verified with SHA-256 before acknowledgement. On resume, DROP re-verifies on-disk `.drop.part` bytes against stored chunk digests—deleted, truncated, or tampered partial files are never silently trusted. |
| **Atomic File Publication** | Incoming files stream to isolated `.drop.part` files and are synced and atomically published to their final name only after 100% chunk verification. Filename collisions preserve existing files (`file (1).ext`), and symlink/path-traversal escapes are blocked. |
| **BLE Discovery Privacy** | BLE advertising and GATT discovery never broadcast or expose hotspot passwords to unauthenticated clients. |
| **Scoped USB-C Cleanup** | USB-C bridge uses `adb -s <serial>` and removes only DROP's own port mappings—never `adb --remove-all`. |

---

## Privacy-First by Construction

Every build runs `./gradlew verifyHygiene`, which enforces at compile time:
- Zero analytics, telemetry, crash-reporting, advertising, or Google Play Services dependencies.
- Zero Android framework dependencies in `:core-protocol`, `:core-transport`, and `:core-engine`.
- `minSdk >= 26` and release R8 code & resource shrinking enabled.

---

## Architecture

```text
Discovery (Wi-Fi Direct / Hotspot / LAN / BLE / QR / USB-C ADB)
   └─▶ Mutual-Auth TLS 1.3 Handshake & Certificate Validity Check
        └─▶ Peer Identity Pinning (SHA-256 Fingerprint + 6-Digit SAS Approval)
             └─▶ Manifest Exchange & Resume Bitmap + On-Disk Digest Verification
                  └─▶ Multi-Lane Work-Stealing Chunk Transfer (SHA-256 per Chunk)
                       └─▶ fsync & Atomic .drop.part → Final Destination Commit
```

### Gradle Modules

| Module | Responsibility |
|---|---|
| `:core-protocol` | Pure Kotlin/JVM binary wire framing, manifest negotiation, chunk offsets, SHA-256 hashing, and resume bitmap codec. |
| `:core-transport` | Pure Kotlin/JVM TCP + mutual-auth TLS 1.3 transport, ephemeral X.509 identity generator, and SAS derivation. |
| `:core-engine` | Shared multi-lane transfer coordinator, `PeerTrustPolicy`, bounded buffer pool, verified resume store, safe file handles, error translator, and QR encoder. |
| `:discovery-local` | Android Wi-Fi Direct, Local-Only Hotspot, sanitized BLE auto-discovery, LAN NSD, and link telemetry. |
| `:app` | Monochrome Jetpack Compose + MVVM Android app, Foreground Service, `MediaStore` / SAF storage, and top-right **PC** transfer flow. |
| `:desktop` | Pure-JVM monochrome Desktop app (Windows / Linux / macOS) with QR receive, drag-and-drop send, and 1-click USB-C Cable Turbo. |

---

## Installation

Download the latest installers from the **[GitHub Releases](https://github.com/Ansi-A/DROP/releases)** page:

- **Android:** Install `DROP-android-release.apk` (Android 8.0 / API 26 or newer).
- **Windows:** Run the `.exe` installer (bundles its own runtime—no separate Java install needed).
- **Linux (Debian / Ubuntu / Pop!_OS):**
  ```bash
  sudo apt install ./drop_*.deb
  ```
- **macOS:** Open the `.dmg` image and drag **DROP** to Applications.
- **Portable (Any OS with Java 17+):**
  ```bash
  java -jar DROP-desktop-portable.jar
  ```

### Tips for Maximum Transfer Speed
1. **USB-C Cable (Fastest, Works Offline / Airplane Mode):** Connect your phone via USB-C with USB Debugging enabled, open the **USB-C CABLE** tab on Desktop, and click **Connect**.
2. **Phone Hotspot (Fastest Wireless):** Turn on your phone's Mobile Hotspot (set band to **5 GHz** if available) and connect the other device directly to it—avoiding slow shared Wi-Fi routers.

---

## Building & Testing from Source

### Prerequisites
- **JDK 17** (Temurin / OpenJDK 17)
- **Android SDK** (compileSdk 35) for building `:app`

### Commands
```bash
# 1. Verify zero-bloat hygiene & run all unit/integration tests across all 6 modules
./gradlew verifyHygiene test

# 2. Launch DROP Desktop directly from source
./gradlew :desktop:run

# 3. Build portable Desktop JAR (desktop/build/libs/DROP-desktop.jar)
./gradlew :desktop:fatJar

# 4. Build Android Debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew :app:assembleDebug

# 5. Build Linux .deb package locally
./desktop/packaging/build-linux-deb.sh
```

---

## Automated Cross-Platform Releases

Pushing a version tag (e.g., `v2.0.0`) triggers [`.github/workflows/release.yml`](.github/workflows/release.yml), which:
1. Runs `./gradlew verifyHygiene test`.
2. Builds the signed Android release APK and verifies it via [`scripts/verify-release-apk.sh`](scripts/verify-release-apk.sh) using Android SDK `apksigner verify --verbose --print-certs` (rejecting unsigned, tampered, or debug-signed APKs).
3. Builds `DROP-desktop-portable.jar` and native `.exe` (Windows), `.deb` (Linux), and `.dmg` (macOS) installers via `jpackage`.
4. Publishes all artifacts to GitHub Releases.

> **Note for Maintainers:** Tagged production releases (`v*`) require the following GitHub Actions repository secrets to sign the Android release APK: `DROP_KEYSTORE_BASE64`, `DROP_KEYSTORE_PASSWORD`, `DROP_KEY_ALIAS`, and `DROP_KEY_PASSWORD`.

---

## License

Open source — see repository license terms for details.
