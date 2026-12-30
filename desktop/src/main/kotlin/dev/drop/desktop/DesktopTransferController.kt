package dev.drop.desktop

import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferProgress
import dev.drop.app.transfer.TransferResult
import dev.drop.discovery.BootstrapPayload
import dev.drop.discovery.LocalNetworkUtil
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.transport.SasCode
import dev.drop.transport.TcpTlsTransport
import dev.drop.transport.TransportServer
import java.io.File
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM Desktop controller powering Windows, Linux, and macOS transfers over
 * Wi-Fi / Hotspot OR 1-click USB-C Cable Turbo using DROP's shared 6-lane TLS 1.3 engine.
 */
class DesktopTransferController(
    val receiveDir: File = File(System.getProperty("user.home"), "Downloads/DROP"),
    private val resumeDir: File = File(System.getProperty("java.io.tmpdir"), "drop-desktop-resume"),
) {
    val deviceName: String = runCatching {
        InetAddress.getLocalHost().hostName.take(24).ifBlank { "DROP-PC" }
    }.getOrDefault("DROP-PC")

    private val resumeStore = ResumeStore(resumeDir)
    private val receiverActive = AtomicBoolean(false)
    private val transferInProgress = AtomicBoolean(false)
    private val approvedPeerFingerprints = ConcurrentHashMap.newKeySet<String>()
    private var activeServer: TransportServer? = null
    private var cancelFlag = AtomicBoolean(false)

    data class ReceiverEndpoint(
        val host: String,
        val port: Int,
        val bootstrapUri: String,
        val fingerprintHex: String,
        val isOffline: Boolean = false,
        val network: DesktopNetworkInspector.NetworkSnapshot? = null,
    )

    data class ConnectedPhoneSession(
        val deviceName: String,
        val host: String,
        val port: Int = UsbCBridge.USB_PORT,
        val viaUsbC: Boolean,
        val tlsProtocol: String,
        val secondaryHost: String? = null,
        val secondaryPort: Int = 0,
    )

    val receiverPort: Int
        get() = activeServer?.port ?: UsbCBridge.USB_PORT

    @Volatile
    var autoAcceptIncoming: Boolean = false

    @Volatile
    var extremeTurboEnabled: Boolean = false

    @Volatile
    var connectedPhone: ConnectedPhoneSession? = null
        private set

    fun setPairedPeer(session: ConnectedPhoneSession, peerFingerprintHex: String = "") {
        connectedPhone = session
        if (peerFingerprintHex.isNotBlank()) {
            approvedPeerFingerprints += peerFingerprintHex
        }
    }

    fun clearConnectedPhone() {
        connectedPhone = null
        approvedPeerFingerprints.clear()
    }

    fun startReceiving(
        onEndpointReady: (ReceiverEndpoint) -> Unit,
        onStatus: (String) -> Unit,
        onLinkInfo: (String) -> Unit = {},
        onPeerConnected: (ConnectedPhoneSession) -> Unit = {},
        onPeerDisconnected: (String) -> Unit = {},
        onApprovalPrompt: ((peerName: String, sasCode: SasCode, manifest: DropFrame.Manifest) -> Boolean)? = null,
        onProgress: (TransferProgress) -> Unit,
        onCompleted: (TransferResult) -> Unit,
    ) {
        stopReceiving()
        receiverActive.set(true)
        receiveDir.mkdirs()
        runCatching {
            SafeFileNaming.cleanupStalePartials(receiveDir)
            SafeFileNaming.cleanupStalePartials(File(receiveDir, ".drop-resume"))
        }

        Thread(
            {
                var ipWatcher: Thread? = null
                try {
                    // Prefer TLS 1.3 (always negotiated with Android 10+ / JVM 17+), allow TLS 1.2 for Android 8-9 peers
                    val transport = TcpTlsTransport(requireTls13 = false)
                    val server = runCatching { transport.bindServer(UsbCBridge.USB_PORT) }
                        .getOrElse { transport.bindServer(0) }
                    activeServer = server

                    val fpHex = ChunkHasher.toHex(server.localFingerprintSha256)
                    var lastKey = ""

                    fun publishEndpoint(force: Boolean = false) {
                        val snap = DesktopNetworkInspector.inspect()
                        val host = snap.ip ?: "127.0.0.1"
                        val key = "$host|${snap.ssid}|${snap.bandLabel}|${snap.speedMbps}"
                        if (!force && key == lastKey) return
                        lastKey = key
                        val uri = BootstrapPayload(
                            host = host,
                            port = server.port,
                            deviceName = deviceName,
                            fingerprintPrefix = fpHex.take(16),
                        ).toUriString()
                        onEndpointReady(
                            ReceiverEndpoint(
                                host = host,
                                port = server.port,
                                bootstrapUri = uri,
                                fingerprintHex = fpHex,
                                isOffline = snap.isOffline,
                                network = snap,
                            ),
                        )
                        if (snap.isOffline) {
                            onStatus("No Wi-Fi/Hotspot detected — click Switch Wi-Fi or use USB-C Turbo")
                        } else {
                            onStatus("Listening on $host:${server.port} · ${snap.headline()}")
                        }
                    }

                    publishEndpoint(force = true)

                    // Auto-watch network changes & paired-peer liveness every 2.5s
                    ipWatcher = Thread(
                        {
                            var consecutiveMisses = 0
                            while (receiverActive.get()) {
                                try {
                                    Thread.sleep(2_500L)
                                    if (!receiverActive.get()) break
                                    publishEndpoint(force = false)

                                    val peer = connectedPhone
                                    if (peer != null && !transferInProgress.get()) {
                                        val alive = if (peer.viaUsbC) {
                                            UsbCBridge.detectConnectedDevices().isNotEmpty() &&
                                                MultiLaneTransferCoordinator.pingPeer("127.0.0.1", peer.port, connectTimeoutMs = 1_200)
                                        } else {
                                            val curIp = LocalNetworkUtil.findLocalIpv4Address()
                                            curIp != null &&
                                                MultiLaneTransferCoordinator.pingPeer(peer.host, peer.port, connectTimeoutMs = 1_200)
                                        }
                                        if (alive) {
                                            consecutiveMisses = 0
                                        } else {
                                            consecutiveMisses++
                                            val instantDrop = if (peer.viaUsbC) {
                                                UsbCBridge.detectConnectedDevices().isEmpty()
                                            } else {
                                                LocalNetworkUtil.findLocalIpv4Address() == null
                                            }
                                            if (instantDrop || consecutiveMisses >= 2) {
                                                consecutiveMisses = 0
                                                clearConnectedPhone()
                                                onPeerDisconnected("${peer.deviceName} disconnected — connection lost")
                                            }
                                        }
                                    } else {
                                        consecutiveMisses = 0
                                    }
                                } catch (_: InterruptedException) {
                                    break
                                } catch (_: Throwable) {
                                    // Keep watching
                                }
                            }
                        },
                        "drop-desktop-ip-watcher",
                    ).apply {
                        isDaemon = true
                        start()
                    }

                    while (receiverActive.get()) {
                        val conn = try {
                            server.accept()
                        } catch (e: Throwable) {
                            if (!receiverActive.get()) break
                            if (e is java.net.SocketException && e.message?.contains("closed", ignoreCase = true) == true) break
                            // Per-client TLS handshake error (e.g. dropped socket / bad peer) — keep server listening!
                            onStatus("Skipped failed connection attempt (${e.message ?: e.javaClass.simpleName}) · Still listening…")
                            continue
                        }
                        cancelFlag = AtomicBoolean(false)
                        val remoteHost = conn.remoteAddress
                            .substringBeforeLast(':')
                            .trimStart('/')
                            .removePrefix("[")
                            .removeSuffix("]")
                        val isUsb = remoteHost == "127.0.0.1" || remoteHost == "::1" || remoteHost == "0:0:0:0:0:0:0:1"
                        val modeLabel = if (isUsb) "USB-C Cable" else "Wi-Fi / Hotspot ($remoteHost)"

                        conn.use { activeConn ->
                            val coordinator = MultiLaneTransferCoordinator(
                                config = TransferConfig(chunkSizeBytes = 2 * 1024 * 1024),
                                resumeStore = resumeStore,
                                maxLanes = 4,
                            )
                            val result = try {
                                var currentTransferIdHex = ""
                                coordinator.receiveFiles(
                                    server = server,
                                    primaryConnection = activeConn,
                                    localDeviceName = deviceName,
                                    openTarget = { entry ->
                                        val partFile = SafeFileNaming.resolvePartFile(
                                            dir = receiveDir,
                                            transferIdHex = currentTransferIdHex,
                                            fileIndex = entry.fileIndex,
                                            rawName = entry.relativePath,
                                        )
                                        val handle = LocalWritableHandle(
                                            file = partFile,
                                            expectedSizeBytes = entry.sizeBytes,
                                            allowedParentDir = receiveDir,
                                            publishTargetResolver = {
                                                SafeFileNaming.resolveTargetFile(
                                                    dir = receiveDir,
                                                    rawName = entry.relativePath,
                                                    allowOverwrite = false,
                                                )
                                            },
                                        )
                                        partFile.absolutePath to handle
                                    },
                                    onApprovalRequired = { peerName, sasCode, manifest ->
                                        receiveDir.mkdirs()
                                        val freeBytes = receiveDir.usableSpace
                                        if (freeBytes > 0L && manifest.totalBytes > freeBytes) {
                                            onStatus("Storage is full — need ${formatBytes(manifest.totalBytes)}, only ${formatBytes(freeBytes)} free")
                                            return@receiveFiles false
                                        }
                                        val peerFpHex = ChunkHasher.toHex(activeConn.peerFingerprintSha256)
                                        val alreadyTrusted = autoAcceptIncoming || peerFpHex in approvedPeerFingerprints
                                        if (!alreadyTrusted) {
                                            val approved = onApprovalPrompt?.invoke(peerName, sasCode, manifest) ?: false
                                            if (!approved) {
                                                onStatus("Declined incoming transfer from $peerName")
                                                return@receiveFiles false
                                            }
                                            approvedPeerFingerprints += peerFpHex
                                        }
                                        currentTransferIdHex = ChunkHasher.toHex(manifest.transferId)
                                        transferInProgress.set(true)
                                        onLinkInfo("$modeLabel · 4L ${activeConn.tlsProtocol}")
                                        val existingSecondaryHost = connectedPhone?.secondaryHost
                                        val existingSecondaryPort = connectedPhone?.secondaryPort ?: 0
                                        val session = ConnectedPhoneSession(
                                            deviceName = peerName,
                                            host = if (isUsb) "127.0.0.1" else remoteHost,
                                            port = if (isUsb) UsbCBridge.USB_PC_TO_PHONE_PORT else UsbCBridge.USB_PORT,
                                            viaUsbC = isUsb,
                                            tlsProtocol = activeConn.tlsProtocol,
                                            secondaryHost = if (isUsb) existingSecondaryHost else existingSecondaryHost,
                                            secondaryPort = if (isUsb) existingSecondaryPort else existingSecondaryPort,
                                        )
                                        connectedPhone = session
                                        onPeerConnected(session)
                                        onStatus("Connected to $peerName ($modeLabel) · Receiving…")
                                        true
                                    },
                                    cancelFlag = cancelFlag,
                                    onProgress = onProgress,
                                    localSecondaryHost = LocalNetworkUtil.findLocalIpv4Address(),
                                    localSecondaryPort = server.port,
                                )
                            } finally {
                                transferInProgress.set(false)
                            }
                            if (MultiLaneTransferCoordinator.isHeartbeat(result)) {
                                continue
                            }
                            val pairedInfo = MultiLaneTransferCoordinator.extractPairedPeerInfo(result)
                            if (pairedInfo != null) {
                                val peerFpHex = ChunkHasher.toHex(activeConn.peerFingerprintSha256)
                                approvedPeerFingerprints += peerFpHex
                                val session = ConnectedPhoneSession(
                                    deviceName = pairedInfo.deviceName,
                                    host = if (isUsb) "127.0.0.1" else remoteHost,
                                    port = if (isUsb) UsbCBridge.USB_PC_TO_PHONE_PORT else UsbCBridge.USB_PORT,
                                    viaUsbC = isUsb,
                                    tlsProtocol = activeConn.tlsProtocol,
                                    secondaryHost = pairedInfo.secondaryHost ?: connectedPhone?.secondaryHost,
                                    secondaryPort = pairedInfo.secondaryPort.takeIf { it in 1..65535 }
                                        ?: connectedPhone?.secondaryPort
                                        ?: UsbCBridge.USB_PORT,
                                )
                                connectedPhone = session
                                onPeerConnected(session)
                                val bondTag = if (session.secondaryHost != null) " · Dual-Pipe (${session.secondaryHost})" else ""
                                onStatus("Paired with ${pairedInfo.deviceName} ($modeLabel$bondTag) · Drop files here to send to phone!")
                                continue
                            }
                            onCompleted(result)
                            if (result is TransferResult.Completed) {
                                onStatus("Saved ${result.totalFiles} file(s) · Still connected to ${connectedPhone?.deviceName ?: "phone"} (2-way ready)")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (receiverActive.get()) {
                        onStatus("Receiver stopped: ${t.message}")
                    }
                } finally {
                    receiverActive.set(false)
                    ipWatcher?.interrupt()
                    runCatching { activeServer?.close() }
                    activeServer = null
                }
            },
            "drop-desktop-receiver",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun sendFiles(
        rawEndpoint: String,
        files: List<File>,
        viaUsbC: Boolean = false,
        onStatus: (String) -> Unit,
        onProgress: (TransferProgress) -> Unit,
        onFinished: (TransferResult) -> Unit,
    ) {
        if (files.isEmpty()) {
            onFinished(TransferResult.Failed("Select at least one file to send."))
            return
        }
        cancelFlag = AtomicBoolean(false)
        transferInProgress.set(true)
        Thread(
            {
                try {
                    val host: String
                    val port: Int
                    if (viaUsbC) {
                        onStatus("Setting up USB-C Cable Turbo tunnel…")
                        val (ok, msg) = UsbCBridge.enableForwardPcToPhone()
                        if (!ok) {
                            onFinished(TransferResult.Failed(msg))
                            return@Thread
                        }
                        host = "127.0.0.1"
                        port = UsbCBridge.USB_PC_TO_PHONE_PORT
                    } else {
                        val parsed = parseEndpointAllowingLocal(rawEndpoint)
                        if (parsed == null) {
                            onFinished(TransferResult.Failed("Enter a valid drop://v1?... link or IP:port"))
                            return@Thread
                        }
                        host = parsed.first
                        port = parsed.second
                    }

                    val specs = SafeFileNaming.expandFilesAndFolders(files)
                    if (specs.isEmpty()) {
                        onFinished(TransferResult.Failed("No readable files or folders selected."))
                        return@Thread
                    }

                    val transport = TcpTlsTransport(requireTls13 = false)
                    val coordinator = MultiLaneTransferCoordinator(
                        config = TransferConfig(chunkSizeBytes = 2 * 1024 * 1024),
                        maxLanes = 4,
                    )
                    val session = connectedPhone
                    var liveSecondaryHost = if (extremeTurboEnabled) {
                        session?.secondaryHost?.takeIf { it.isNotBlank() }
                    } else null
                    var liveSecondaryPort = if (liveSecondaryHost != null) {
                        session?.secondaryPort?.takeIf { it in 1..65535 } ?: UsbCBridge.USB_PORT
                    } else UsbCBridge.USB_PORT
                    val primaryMed = if (viaUsbC) {
                        MultiLaneTransferCoordinator.LaneMedium.WIRED
                    } else {
                        MultiLaneTransferCoordinator.LaneMedium.WIRELESS
                    }
                    val secondaryMed = if (viaUsbC) {
                        MultiLaneTransferCoordinator.LaneMedium.WIRELESS
                    } else {
                        MultiLaneTransferCoordinator.LaneMedium.WIRED
                    }

                    // Self-healing auto-reconnect & resume (up to 3 attempts on transient network drops)
                    val maxAttempts = 3
                    val backoffsMs = longArrayOf(1_500L, 3_000L, 5_000L)
                    var finalResult: TransferResult = TransferResult.Failed("Transfer failed")
                    for (attempt in 1..maxAttempts) {
                        if (cancelFlag.get()) {
                            finalResult = TransferResult.Cancelled("Cancelled by sender")
                            break
                        }
                        if (attempt == 1) {
                            onStatus("Connecting to $host:$port (${if (viaUsbC) "USB-C" else "Wi-Fi"})…")
                        } else {
                            onStatus("Link blip — auto-reconnecting & resuming ($attempt/$maxAttempts)…")
                        }
                        val attemptRes = try {
                            transport.connect(host, port).use { conn ->
                                coordinator.sendFiles(
                                    primaryConnection = conn,
                                    localDeviceName = deviceName,
                                    files = specs,
                                    primaryMedium = primaryMed,
                                    onPeerSecondaryEndpoint = { secHost, secPort ->
                                        if (extremeTurboEnabled && viaUsbC) {
                                            liveSecondaryHost = secHost
                                            liveSecondaryPort = secPort
                                        }
                                    },
                                    openHelperConnectionForLane = { laneId ->
                                        val secHost = liveSecondaryHost
                                        val secPort = liveSecondaryPort
                                        // Extreme Turbo: Lanes 0-1 on primary, Lanes 2-3 on secondary (with clean fallback)
                                        if (extremeTurboEnabled && secHost != null && laneId >= 2) {
                                            runCatching {
                                                transport.connect(secHost, secPort, connectTimeoutMs = 2_000) to secondaryMed
                                            }.getOrElse {
                                                transport.connect(host, port, connectTimeoutMs = 4_000) to primaryMed
                                            }
                                        } else {
                                            transport.connect(host, port, connectTimeoutMs = 4_000) to primaryMed
                                        }
                                    },
                                    cancelFlag = cancelFlag,
                                    onLanesActivated = { lanes ->
                                        val modeTag = if (liveSecondaryHost != null) "EXTREME TURBO (USB + Wi-Fi)" else if (viaUsbC) "USB-C" else host
                                        onStatus("Streaming on $lanes parallel ${conn.tlsProtocol} lanes ($modeTag)")
                                    },
                                    onProgress = onProgress,
                                )
                            }
                        } catch (e: Throwable) {
                            if (cancelFlag.get()) TransferResult.Cancelled("Cancelled by sender")
                            else TransferResult.Failed(e.message ?: e.javaClass.simpleName, e)
                        }
                        finalResult = attemptRes
                        if (attemptRes is TransferResult.Completed ||
                            attemptRes is TransferResult.Cancelled ||
                            attemptRes is TransferResult.Rejected ||
                            attempt >= maxAttempts
                        ) {
                            break
                        }
                        runCatching { Thread.sleep(backoffsMs[(attempt - 1).coerceIn(0, backoffsMs.lastIndex)]) }
                    }
                    onFinished(finalResult)
                } catch (t: Throwable) {
                    onFinished(TransferResult.Failed(t.message ?: "Transfer failed", t))
                } finally {
                    transferInProgress.set(false)
                }
            },
            "drop-desktop-sender",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun cancelActiveTransfer() {
        cancelFlag.set(true)
    }

    fun stopReceiving() {
        receiverActive.set(false)
        runCatching { activeServer?.close() }
        activeServer = null
    }

    fun openReceiveFolder() {
        receiveDir.mkdirs()
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.US)
        val cmd = when {
            os.contains("win") -> listOf("explorer", receiveDir.absolutePath)
            os.contains("mac") -> listOf("open", receiveDir.absolutePath)
            else -> listOf("xdg-open", receiveDir.absolutePath)
        }
        runCatching { ProcessBuilder(cmd).start() }
    }

    /** Opens the native OS Wi-Fi / Hotspot picker so the user can join their phone's 5 GHz Hotspot in 1 click. */
    fun openOsWifiSettings(): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.US)
        val candidates: List<List<String>> = when {
            os.contains("win") -> listOf(listOf("cmd", "/c", "start", "ms-settings:network-wifi"))
            os.contains("mac") -> listOf(
                listOf("open", "x-apple.systempreferences:com.apple.WiFi-Settings.extension"),
                listOf("open", "/System/Library/PreferencePanes/Network.prefPane"),
            )
            else -> listOf(
                listOf("gnome-control-center", "wifi"),
                listOf("nm-connection-editor"),
                listOf("systemsettings5", "kcm_networkmanagement"),
                listOf("systemsettings", "kcm_networkmanagement"),
            )
        }
        for (cmd in candidates) {
            val ok = runCatching {
                ProcessBuilder(cmd).start()
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    companion object {
        fun parseEndpointAllowingLocal(raw: String): Pair<String, Int>? {
            val trimmed = raw.trim()
            BootstrapPayload.parse(trimmed)?.let { return it.host to it.port }
            val colon = trimmed.lastIndexOf(':')
            if (colon > 0 && colon < trimmed.lastIndex) {
                val h = trimmed.substring(0, colon).trim()
                val p = trimmed.substring(colon + 1).trim().toIntOrNull() ?: return null
                if (h.isNotEmpty() && p in 1..65535) return h to p
            }
            return null
        }

        fun formatBytes(bytes: Long): String {
            if (bytes < 0L) return "0 B"
            val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
            var v = bytes.toDouble()
            var idx = 0
            while (v >= 1024.0 && idx < units.lastIndex) {
                v /= 1024.0
                idx++
            }
            return if (idx == 0) "$bytes B" else String.format(Locale.US, "%.2f %s", v, units[idx])
        }

        fun formatSpeed(bytesPerSec: Long): String =
            String.format(Locale.US, "%.1f MB/s", bytesPerSec.toDouble() / (1024.0 * 1024.0))
    }
}
