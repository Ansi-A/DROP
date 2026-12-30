# DROP

Direct, offline file transfers between Android, Windows, Linux, macOS, and any browser.

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-black.svg)](LICENSE)
[![Platforms](https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20Linux%20%7C%20macOS%20%7C%20Browser-black)](#install)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-black)](#install)
[![Transport](https://img.shields.io/badge/Transport-Multi--Lane%20TLS%201.3-black)](#security)
[![Telemetry](https://img.shields.io/badge/Telemetry-None-black)](#privacy)

DROP sends files, folders, and installed apps directly between nearby devices over Wi-Fi Direct, Mobile Hotspot, local LAN, USB-C cable, or a local browser session. It runs without internet access, accounts, cloud relays, ads, or analytics.

Measured on a Samsung Galaxy A52 (USB 2.0) + Linux laptop with Extreme Turbo bonding (USB-C + 5 GHz Hotspot): **52.4 MB/s peak** and **50.0 MB/s sustained** over a 1.93 GiB transfer, with all 989 chunks verified via SHA-256 over TLS 1.3.

---

## Screenshots

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/android-home.jpg" alt="DROP Android home screen" width="240" /><br />
      <sub>Android home screen</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/extreme-turbo-android.png" alt="DROP Android Extreme Turbo at 52.4 MB/s" width="240" /><br />
      <sub>Extreme Turbo on Android (52.4 MB/s)</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/android-pc-transfer.jpg" alt="DROP Android PC transfer options" width="240" /><br />
      <sub>2-way PC pairing options</sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/desktop-turbo-panel.jpg" alt="DROP Desktop Extreme Turbo mode" width="420" /><br />
      <sub>Desktop Extreme Turbo control panel</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/extreme-turbo-desktop.png" alt="DROP Desktop receiving at 50.0 MB/s" width="420" /><br />
      <sub>Desktop receiving 1.93 GiB at 50.0 MB/s</sub>
    </td>
  </tr>
</table>

---

## Transfer Modes

| Mode | Devices | How it connects |
|---|---|---|
| ↗ Send / ↙ Receive | Android ↔ Android | 5 GHz Wi-Fi Direct, Local Hotspot fallback, BLE auto-discovery, or QR scan |
| ⌘ Phone ↔ PC (Wi-Fi / Hotspot) | Android ↔ Windows / Linux / macOS | Scan Desktop QR once to open a 2-way session for sending and receiving |
| ⌁ USB-C Cable Turbo | Android ↔ PC | Scoped `adb forward` / `adb reverse` tunnels; works offline even in Airplane Mode |
| ◎ Extreme Turbo Drop | Android ↔ PC | Bonds USB-C (Lanes 0-1) + 5 GHz Hotspot or Wi-Fi (Lanes 2-3) with automatic single-pipe failover if either link drops |
| ⊞ PC ↔ PC | Windows / Linux / macOS | Automatic UDP LAN radar or direct IP entry with 6-digit SAS confirmation |
| ◫ WebDrop | Any device with a browser (iPhone, iPad, laptop) | Embedded offline HTTP server with QR code, short `<IP>:8080` entry, 6-digit PIN gate, and pause/resume downloads |

---

## How Transfers Stay Fast and Safe

Every native transfer runs on a shared Kotlin multi-lane engine with up to 4 parallel TLS 1.3 streams, work-stealing chunk scheduling, and independent congestion control for wired and wireless links.

### Security

| Layer | Behavior |
|---|---|
| Transport | Mutual-auth TLS 1.3 using ephemeral per-session X.509 certificates (TLS 1.2 fallback only on older runtimes). |
| Peer identity | 6-digit Short Authentication String (SAS) confirmation and SHA-256 certificate fingerprint pinning. Helper lanes must present the exact same certificate fingerprint as Lane 0. Unknown peers, including `127.0.0.1`, never skip approval unless Auto-Accept is explicitly turned on. |
| Integrity & resume | Every 2 MiB chunk is hashed with SHA-256 before acknowledgement. Interrupted transfers re-verify existing `.drop.part` bytes against stored digests and re-fetch only missing or corrupted chunks. |
| Safe file storage | Incoming files write to temporary `.drop.part` targets (or pending `MediaStore.Downloads` entries on Android 10+) and publish atomically only after 100% verification. Path traversal, symlinks, and illegal filenames are blocked. |
| WebDrop browser mode | Local-network HTTP session protected by a per-session token, a rate-limited 6-digit PIN (5 tries, 30s lockout), strict `Host` header validation, and `HttpOnly` session cookies. Use WebDrop on trusted local networks or your own phone hotspot. |

### Privacy

Every build executes `./gradlew verifyHygiene` to block analytics, crash reporting, advertising SDKs, and Google Play Services from entering the dependency graph. See [PRIVACY.md](PRIVACY.md) for the full privacy policy.

Android builds ship in two flavors:
- `play` flavor: zero restricted Play Store permissions (`REQUEST_INSTALL_PACKAGES` and `QUERY_ALL_PACKAGES` are excluded).
- `direct` flavor: enables in-app APK installation and split-APK (`.apks`) bundling for GitHub and direct installs.

---

## Install

Grab the latest builds from [GitHub Releases](https://github.com/Ansi-A/DROP/releases):

- **Android (8.0 / API 26+):** install `DROP-android-release.apk`.
- **Linux (Debian / Ubuntu / Pop!_OS):**
  ```bash
  sudo apt install ./drop_*.deb
  ```
- **Windows:** run the `.exe` installer (bundled JVM, no separate Java install required).
- **macOS:** open the `.dmg` and move DROP to Applications.
- **Portable Desktop (any OS with Java 17+):**
  ```bash
  java -jar DROP-desktop-portable.jar
  ```

### Getting Maximum Speed

1. For the fastest phone-to-PC transfers, turn on your phone's **5 GHz Mobile Hotspot**, connect your PC to it, plug in a **USB-C cable** with USB Debugging enabled, and use **Extreme Turbo**.
2. On campus or public Wi-Fi routers that throttle peer-to-peer traffic, use **USB-C Cable Turbo** or your phone's **Mobile Hotspot** directly.

---

## Build from Source

Requirements: JDK 17 (OpenJDK / Temurin) and Android SDK (compileSdk 35) for Android builds.

```bash
# Run hygiene checks and automated tests
./gradlew verifyHygiene test

# Build Android debug APKs (direct and play flavors)
./gradlew :app:assembleDirectDebug :app:assemblePlayDebug

# Build portable Desktop JAR (desktop/build/libs/DROP-desktop.jar)
./gradlew :desktop:fatJar
java -jar desktop/build/libs/DROP-desktop.jar
```

---

## License

DROP is open-source software licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for the full text.

The current open-source codebase remains free under GPL-3.0. Any future separate Pro extensions or commercial licensing inquiries remain the sole copyright of the author.
