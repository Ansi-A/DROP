# DROP v1 — Build & Verification Tasks

Ultra-lightweight, zero-analytics, offline Android file-sharing app (`Kotlin + Jetpack Compose + MVVM`, `minSdk 26`, zero GMS/telemetry/ads).

## Phases

- [x] 01. Multi-module Gradle setup & SDK/dependency hygiene check — Configured Gradle 9.5.0 / AGP 9.1.1 / Kotlin 2.2.20 (`compileSdk 35`, `minSdk 26`, `targetSdk 35`) across `:core-protocol`, `:core-transport`, `:discovery-local`, `:app` (`settings.gradle.kts`, `gradle/libs.versions.toml`, `build.gradle.kts`); `./gradlew projects verifyHygiene` PASSED.
- [x] 02. Create `TASKS.md` & repo layout — Created `TASKS.md`, `README.md`, and source/test trees for `:core-protocol`, `:core-transport`, `:discovery-local`, and `:app`.
- [x] 03. AndroidManifest & SDK-gated permissions (Wi-Fi Aware/Direct/LAN) — Added SDK-gated manifests (`discovery-local`, `app`) and `DropPermissions.kt`; `:discovery-local:testDebugUnitTest` & `:app:processDebugManifest` PASSED.
- [x] 04. `:core-protocol` wire framing, chunk hashes & resume codec + unit tests — Implemented `FrameCodec`, `ChunkHasher`, `ChunkBitmap`/`ResumeStateCodec`; `:core-protocol:test` & `:core-protocol:verifyHygiene` PASSED (0 Android deps).
- [x] 05. `:core-transport` TCP + TLS 1.3 socket implementation + SAS pairing helper — Implemented zero-dep DER X.509v3 `EphemeralTlsIdentity`, mutual-auth `TcpTlsTransport` (TLSv1.3), and symmetric `SasPairing`; `:core-transport:test` & `:core-transport:verifyHygiene` PASSED.
- [x] 06. `:discovery-local` discovery + QR/LAN bootstrap + capability fallbacks — Implemented `DiscoveryPolicy`, `BootstrapPayload`, zero-dep `QrMatrixEncoder`, and `LocalDiscoveryCoordinator` (Aware -> Direct -> LAN NSD -> QR); `:discovery-local:testDebugUnitTest` & `:discovery-local:verifyHygiene` PASSED.
- [x] 07. SAF streaming engine (bounded buffers, no default compression, resume) — Implemented `BoundedBufferPool`, `SafReadableHandle`/`SafWritableHandle`, `ResumeStore`, `DropTransferEngine`, and `DropTransferService`; `:app:testDebugUnitTest` PASSED.
- [x] 08. Minimal Compose UI & MVVM screens (Home, Discovery, Files, Confirm, Progress, Done) — Implemented `DropTheme`, `DropScreens`, `DropViewModel`, and `MainActivity` with native QR canvas and SAS confirmation; `:app:compileDebugKotlin` & `:app:testDebugUnitTest` PASSED.
- [x] 09. Build-type-gated benchmark harness (discovery, connect, 100MB/1GB/10GB, MB/s) — Added `benchmark` build type (`BENCHMARK_ENABLED=true`, `release=false`) and `DropBenchmarkHarness`; live 100 MB TLS 1.3 test PASSED (400 chunks, `pool=1/1`, `heapDelta=8.67MiB`, `:app:compileBenchmarkKotlin` PASSED).
- [x] 10. Disconnect/tamper resume verification & APK size/RAM sanity check — Verified mid-stream TLS 1.3 disconnect/resume (4/10 chunks skipped, byte-for-byte SHA-256 match) and 2x wire-tamper auto-retry (`ResilienceAndFootprintTest`); release APK = **1.1 MB** (single `classes.dex`, 0 `DropBenchmarkHarness` refs in R8 mapping), bounded pool = `1/1` (256 KiB/endpoint).

## Verification Gates

- [x] Gate A (Hygiene): Zero analytics/telemetry/ads/GMS dependencies; `minSdk >= 26`; `:core-protocol` has zero Android dependencies. — Verified via `./gradlew verifyHygiene` across all 4 modules (`:core-protocol`=4 modules/0 Android, `:core-transport`=10 modules/0 Android, `:discovery-local`=78, `:app`=312).
- [x] Gate B (Protocol & Transport): `:core-protocol` and `:core-transport` JVM unit tests pass (framing, SHA-256 chunk verification, resume bitmap/state codec, TLS 1.3 loopback + SAS verification). — Verified via `:core-protocol:test` and `:core-transport:test`.
- [x] Gate C (Build & Lint): `./gradlew assembleDebug assembleRelease test` succeeds with clean manifest permission gating across API 26–35. — Verified via `./gradlew verifyHygiene test` (11s) and `./gradlew :app:assembleRelease :app:assembleDebug` (including `lintVitalRelease`, `minifyReleaseWithR8`, `optimizeReleaseResources`).
- [x] Gate D (Resilience & Footprint): Simulated disconnect/resume & corrupted-chunk tamper tests pass; release APK size and baseline RAM footprint verified. — Verified via `ResilienceAndFootprintTest`, `BenchmarkHarnessTest` (`pool=1/1`, `heapDelta=8.67MiB` over 100 MB TLS 1.3), and `app-release-unsigned.apk` = **1.1 MB**.

## Cross-Platform Desktop & USB-C Phases (v2.0)

- [x] 11. Extract shared pure-Kotlin `:core-engine` (6-lane TLS 1.3, resume, QR, bootstrap) — Created pure-JVM `:core-engine` (0 Android deps); `:core-engine:verifyHygiene`, `:discovery-local:testDebugUnitTest`, `:app:testDebugUnitTest` PASSED.
- [x] 12. Build monochrome `:desktop` app (Windows / Linux / macOS) with QR + Drag-and-Drop — Built `DropDesktopMain.kt` & `DesktopTransferController.kt` (monochrome Swing UI, QR, drag-and-drop, 6-lane TLS 1.3); `:desktop:verifyHygiene` (10 modules/0 Android), `:desktop:test`, and `:desktop:fatJar` (`DROP-desktop.jar` = **3.4 MB**) PASSED.
- [x] 13. Add 1-click USB-C Cable Turbo mode (`adb forward/reverse`) in `:desktop` — Implemented `UsbCBridge.kt` (`adb` detection, `forward`/`reverse` tunnels) and verified parsing + live 6-lane loopback in `DesktopEngineTest`; `:desktop:test` PASSED.
- [x] 14. Add minimal top-right `PC` chip on Android Home (Send to PC / Receive from PC) — Added `DropIcons.Laptop`, top-right `PC` pill & `PcTransferDialog` in `DropScreens.kt`, and Wi-Fi/USB-C PC flows in `DropViewModel.kt`/`MainActivity.kt`; `:app:testDebugUnitTest :app:assembleDebug` PASSED.
- [x] 15. Add GitHub Actions cross-platform release CI (`.apk`, `.msi`, `.deb`, `.dmg`) & full verification — Added `.github/workflows/release.yml` & updated `README.md`; `./gradlew verifyHygiene test :desktop:fatJar :app:assembleDebug :app:assembleRelease --max-workers=1` PASSED (`app-release-unsigned.apk` = **1.2M**, `DROP-desktop.jar` = **3.4M**, 0 Android deps in `:core-protocol`/`:core-transport`/`:core-engine`/`:desktop`).
