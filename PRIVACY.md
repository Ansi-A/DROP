# Privacy Policy for DROP

**Last updated:** December 31, 2026

DROP is an offline, peer-to-peer file transfer application for Android, Windows, Linux, and macOS. It transfers files directly between your devices on a local network, hotspot, Wi-Fi Direct link, or USB-C cable.

## Data We Collect

**None.** DROP does not collect, store, transmit, or sell any personal data, usage analytics, crash reports, advertising identifiers, or device telemetry.

- There are no user accounts or sign-ins.
- There are no remote cloud servers or relay servers.
- There are no third-party advertising, analytics, or tracking SDKs. Every build runs an automated Gradle hygiene check (`./gradlew verifyHygiene`) to verify that no telemetry or advertising dependencies are included.

## How Transfers Work

- **Native transfers (Android to Android, Android to PC, PC to PC):** Files stream directly between the two devices over mutual-authenticated TLS 1.3 with ephemeral per-session certificates, 6-digit Short Authentication String (SAS) confirmation, and per-chunk SHA-256 verification.
- **WebDrop browser mode:** Starts a temporary local HTTP server on your current Wi-Fi or mobile hotspot, protected by a per-session token and a rate-limited 6-digit PIN. Traffic stays on your local network and is not sent to the internet. Because local browser sessions use HTTP, use WebDrop only on trusted local networks or your own mobile hotspot.

## Files and Local Storage

- Incoming files are written locally to your device's `Downloads/DROP` folder.
- Temporary resume checkpoints (`.drop.part` and chunk hash metadata) are stored only in local app cache during interrupted transfers and are deleted automatically after completion or cancellation.
- DROP never uploads your files, photos, videos, audio, or installed app lists to any external server.

## Permissions Used on Android

DROP requests only the permissions required for direct local transfers:

| Permission | Purpose |
|---|---|
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `INTERNET` | Create and discover local Wi-Fi Direct, hotspot, and LAN sockets. No internet servers are contacted. |
| `NEARBY_WIFI_DEVICES` (`neverForLocation`, Android 13+) / `ACCESS_FINE_LOCATION` (Android 8-12 only) | Required by Android to discover nearby Wi-Fi Direct and Wi-Fi Aware peers. Location coordinates are never read, stored, or shared. |
| `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` (Android 12+) / `BLUETOOTH` (Android 8-11) | Offline nearby peer discovery without broadcasting hotspot passwords. |
| `CAMERA` | Scan QR codes displayed by another DROP device to pair directly. Camera frames are processed locally in memory and never saved or uploaded. |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, `READ_MEDIA_VISUAL_USER_SELECTED` (Android 13+) / `READ_EXTERNAL_STORAGE` (Android 8-12) | Let you browse and choose local photos, videos, and audio files to send. |
| `WRITE_EXTERNAL_STORAGE` (Android 8-9 only) | Save received files to the public `Downloads/DROP` folder on older Android versions. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK` | Keep active multi-GB transfers running with a progress notification when the screen turns off. |

### Google Play vs Direct Distribution

- **Google Play (`play` flavor):** Does not include `REQUEST_INSTALL_PACKAGES` or `QUERY_ALL_PACKAGES`. Received `.apk` files open your system Downloads/Files app instead of installing from inside DROP.
- **Direct / GitHub (`direct` flavor):** Includes `REQUEST_INSTALL_PACKAGES` and `QUERY_ALL_PACKAGES` so users who sideload DROP from GitHub can share and install APK/APKS files directly.

## Children's Privacy

Because DROP collects no personal data of any kind and requires no accounts or internet access, it does not knowingly collect information from children or any other users.

## Changes to This Policy

If DROP's data handling ever changes, this document will be updated in the repository along with the updated date at the top of the page.

## Contact

For privacy questions or security reports, open an issue on the project repository:
https://github.com/Ansi-A/DROP/issues
