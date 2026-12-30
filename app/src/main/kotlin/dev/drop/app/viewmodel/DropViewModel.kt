package dev.drop.app.viewmodel

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.drop.app.service.DropTransferService
import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.LocalMediaRepository
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ReceivedFileItem
import dev.drop.app.transfer.ReceivedFilesRepository
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafUriHelper
import dev.drop.app.transfer.ShareCategory
import dev.drop.app.transfer.ShareableItem
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferProgress
import dev.drop.app.transfer.TransferResult
import dev.drop.discovery.BleAutoDiscovery
import dev.drop.discovery.DiscoveredPeer
import dev.drop.discovery.DiscoveryBackend
import dev.drop.discovery.DiscoveryState
import dev.drop.discovery.DropPermissions
import dev.drop.discovery.LinkTelemetryInspector
import dev.drop.discovery.LocalDiscoveryCoordinator
import dev.drop.discovery.LocalHotspotManager
import dev.drop.discovery.LocalNetworkUtil
import dev.drop.discovery.WifiDirect5GhzManager
import dev.drop.protocol.DropFrame
import dev.drop.protocol.ProtocolConstants
import dev.drop.transport.SasCode
import dev.drop.transport.SasPairing
import dev.drop.transport.TcpTlsTransport
import dev.drop.transport.TransportServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class DropRole { SENDER, RECEIVER }

enum class PcTransferMode { NONE, PC_WIFI, PC_USB }

enum class DropScreen {
    HOME,
    FILE_SELECTION,
    DISCOVERY,
    CONFIRM_CONNECTION,
    TRANSFER_PROGRESS,
    TRANSFER_DONE,
    RECEIVED_FILES,
    WEBDROP,
    EXTREME_TURBO,
}

data class PendingConnectionInfo(
    val peerName: String,
    val sasCode: SasCode,
    val tlsProtocol: String,
    val files: List<DropFrame.FileEntry>,
    val totalBytes: Long,
    val isReceiver: Boolean,
)

enum class SystemActionKind {
    ENABLE_WIFI,
    ENABLE_BLUETOOTH,
    OPEN_HOTSPOT_SETTINGS,
    OPEN_LOCATION_SETTINGS,
    RETRY_CONNECT,
}

data class StatusAction(
    val label: String,
    val kind: SystemActionKind,
)

data class PermissionIndicators(
    val wifi: Boolean = false,
    val bluetooth: Boolean = false,
    val camera: Boolean = false,
    val media: Boolean = false,
    val notifications: Boolean = false,
)

data class DropUiState(
    val screen: DropScreen = DropScreen.HOME,
    val role: DropRole = DropRole.SENDER,
    val pcMode: PcTransferMode = PcTransferMode.NONE,
    val deviceName: String = Build.MODEL?.take(24)?.ifBlank { "DROP-Android" } ?: "DROP-Android",
    val chunkSizeBytes: Int = 2 * 1024 * 1024,
    val activeCategory: ShareCategory = ShareCategory.APPS,
    val includeSystemApps: Boolean = false,
    val searchQuery: String = "",
    val catalogByCategory: Map<ShareCategory, List<ShareableItem>> = emptyMap(),
    val loadingCategory: ShareCategory? = null,
    val hasMediaPermission: Boolean = false,
    val hasPartialMediaAccess: Boolean = false,
    val permissions: PermissionIndicators = PermissionIndicators(),
    val isSessionConnected: Boolean = false,
    val connectedPeerName: String? = null,
    val selectedItemIds: Set<String> = emptySet(),
    val selectedFiles: List<OutgoingFileSpec> = emptyList(),
    val receivedFiles: List<ReceivedFileItem> = emptyList(),
    val autoAcceptIncoming: Boolean = false,
    val extremeTurboEnabled: Boolean = false,
    val turboUsbReady: Boolean = false,
    val turboUsbCapacityMbps: Int = 0,
    val turboWifiReady: Boolean = false,
    val turboWifiLabel: String = "Off",
    val turboWifiCapacityMbps: Int = 0,
    val isQrScannerOpen: Boolean = false,
    val webDropUrl: String? = null,
    val webDropShortAddress: String? = null,
    val webDropPin: String? = null,
    val webDropState: dev.drop.app.transfer.WebDropServer.WebDropStateSnapshot? = null,
    val discovery: DiscoveryState = DiscoveryState(),
    val pendingConnection: PendingConnectionInfo? = null,
    val progress: TransferProgress? = null,
    val result: TransferResult? = null,
    val linkSummary: String = "",
    val linkHint: String = "",
    val liveStatus: String = "",
    val statusAction: StatusAction? = null,
    val errorBanner: String? = null,
    val pendingBootstrapUri: String? = null,
    val lastPeer: DiscoveredPeer? = null,
)

class DropViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val discoveryCoordinator = LocalDiscoveryCoordinator(appContext)
    private val wifiDirect5Ghz = WifiDirect5GhzManager(appContext)
    private val hotspotManager = LocalHotspotManager(appContext)
    private val bleDiscovery = BleAutoDiscovery(appContext)
    private val resumeStore = ResumeStore(File(appContext.cacheDir, "drop-resume"))
    val mediaRepository = LocalMediaRepository(appContext)
    private val receivedRepository = ReceivedFilesRepository(appContext)

    private val selectedById = LinkedHashMap<String, OutgoingFileSpec>()
    private val peerTrustPolicy = dev.drop.app.transfer.PeerTrustPolicy()
    private var activeServerFingerprintHex: String = ""

    // Persistent session state: keeps Direct Hotspot / 5 GHz P2P alive across multiple transfers
    private var activeConnectedPeer: DiscoveredPeer? = null
    private var activeTargetHost: String? = null
    private var activeSocketFactory: javax.net.SocketFactory? = null
    @Volatile
    private var pairedPcWirelessHost: String? = null
    @Volatile
    private var pairedPcWirelessPort: Int = LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT
    private val receiverSessionActive = AtomicBoolean(false)

    private val _uiState = MutableStateFlow(DropUiState())
    val uiState: StateFlow<DropUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private var pcBackchannelJob: Job? = null
    private var sessionMonitorJob: Job? = null
    private var activeServer: TransportServer? = null
    private var activeWebDrop: dev.drop.app.transfer.WebDropServer? = null
    private var webDropNetworkMonitorJob: Job? = null
    private var cancelFlag = AtomicBoolean(false)
    private val isTransferring = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val hotspotStartInFlight = AtomicBoolean(false)
    private var approvalDeferred: CompletableDeferred<Boolean>? = null

    init {
        viewModelScope.launch {
            discoveryCoordinator.state.collect { dState ->
                _uiState.update { it.copy(discovery = dState) }
            }
        }
        refreshPermissionIndicators()
        refreshReceivedFiles()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                dev.drop.app.transfer.SafeFileNaming.cleanupStalePartials(File(appContext.cacheDir, "drop-staging"))
                dev.drop.app.transfer.SafeFileNaming.cleanupStalePartials(File(appContext.cacheDir, "drop-resume"))
            }
        }
        // Keep port 44589 ready immediately so Laptop -> Android USB-C works for the very first file.
        ensurePcBackchannelListener()
    }

    fun refreshPermissionIndicators() {
        val wifiOk = DropPermissions.hasDiscoveryPermissions(appContext)
        val btOk = DropPermissions.hasBlePermissions(appContext)
        val camOk = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mediaOk = DropPermissions.hasMediaPermissions(appContext)
        val partialMedia = DropPermissions.hasPartialMediaAccess(appContext)
        val notifOk = DropPermissions.requiredNotificationPermissions().all { perm ->
            ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
        }
        _uiState.update {
            it.copy(
                hasMediaPermission = mediaOk,
                hasPartialMediaAccess = partialMedia,
                permissions = PermissionIndicators(
                    wifi = wifiOk,
                    bluetooth = btOk,
                    camera = camOk,
                    media = mediaOk,
                    notifications = notifOk,
                ),
            )
        }
    }

    fun refreshReceivedFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            val files = receivedRepository.listReceivedFiles()
            _uiState.update { it.copy(receivedFiles = files) }
        }
    }

    fun openReceivedScreen() {
        refreshReceivedFiles()
        _uiState.update { it.copy(screen = DropScreen.RECEIVED_FILES, errorBanner = null) }
    }

    fun openOrInstallReceivedFile(file: File) {
        val hint = receivedRepository.openOrInstall(file)
        if (!hint.isNullOrBlank()) {
            _uiState.update { it.copy(errorBanner = hint) }
        }
    }

    fun deleteReceivedFile(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            receivedRepository.deleteFile(file)
            refreshReceivedFiles()
        }
    }

    fun toggleIncludeSystemApps() {
        _uiState.update { it.copy(includeSystemApps = !it.includeSystemApps) }
        loadCategory(ShareCategory.APPS, forceRefresh = true)
    }

    fun refreshActiveCategory() {
        loadCategory(_uiState.value.activeCategory, forceRefresh = true)
    }

    fun startWebDropSession() {
        stopWebDropSession()
        val host = LocalNetworkUtil.findHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address()
        if (host.isNullOrBlank()) {
            val msg = "Turn on Mobile Hotspot or Wi-Fi first to start Browser / iPhone WebDrop."
            _uiState.update { it.copy(errorBanner = msg) }
            setStatus(msg, StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS))
            return
        }
        val recvDir = File(appContext.cacheDir, "drop-staging").apply { mkdirs() }
        val server = dev.drop.app.transfer.WebDropServer(
            deviceName = _uiState.value.deviceName,
            receiveDir = recvDir,
            onEvent = { msg -> setStatus(msg) },
            uploadTargetFactory = { rawName, contentLength, uploadId ->
                val freeBytes = appContext.cacheDir.usableSpace
                if (freeBytes > 0L && contentLength > freeBytes - 32L * 1024L * 1024L) {
                    throw dev.drop.app.transfer.WebDropServer.InsufficientStorageException(
                        "File exceeds available storage on device",
                    )
                }
                val (file, handle) = SafUriHelper.openReceiveTarget(
                    context = appContext,
                    relativeName = rawName,
                    expectedSizeBytes = contentLength,
                    transferIdHex = "webdrop",
                    fileIndex = uploadId,
                )
                file.absolutePath to handle
            },
            onFileUploadedPath = { path ->
                receivedRepository.scanReceivedPaths(listOf(path))
                refreshReceivedFiles()
            },
            onStateChanged = { snap ->
                _uiState.update { it.copy(webDropState = snap) }
            },
        )
        server.setSharedFiles(_uiState.value.selectedFiles)
        server.startPreferred()
        activeWebDrop = server
        val url = server.buildUrl(host)
        val shortAddr = server.buildShortAddress(host)
        // FOR-07: Keep foreground service + WakeLock/WifiLock active while WebDrop serves browser transfers.
        DropTransferService.updateProgress(
            appContext,
            "DROP WebDrop Active",
            "Browser: $shortAddr · PIN ${server.formattedPin}",
            0,
        )
        _uiState.update {
            it.copy(
                screen = DropScreen.WEBDROP,
                webDropUrl = url,
                webDropShortAddress = shortAddr,
                webDropPin = server.formattedPin,
                errorBanner = null,
            )
        }
        setStatus("WebDrop active · Scan QR on phone or open $shortAddr (PIN ${server.formattedPin}) on laptop")

        // FOR-08: Monitor Wi-Fi / Hotspot network changes and live-update the WebDrop URL & QR.
        var lastHost = host
        webDropNetworkMonitorJob?.cancel()
        webDropNetworkMonitorJob = viewModelScope.launch(Dispatchers.IO) {
            while (activeWebDrop === server) {
                kotlinx.coroutines.delay(2_000L)
                if (activeWebDrop !== server) break
                val currentHost = LocalNetworkUtil.findHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address()
                if (currentHost.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(errorBanner = "Network offline — reconnect Wi-Fi or Mobile Hotspot so browsers can reach WebDrop.")
                    }
                } else if (currentHost != lastHost) {
                    lastHost = currentHost
                    val updatedUrl = server.buildUrl(currentHost)
                    val updatedShort = server.buildShortAddress(currentHost)
                    _uiState.update {
                        it.copy(
                            webDropUrl = updatedUrl,
                            webDropShortAddress = updatedShort,
                            errorBanner = null,
                        )
                    }
                    setStatus("Network changed · WebDrop updated to $updatedShort")
                } else if (_uiState.value.errorBanner?.startsWith("Network offline") == true) {
                    _uiState.update { it.copy(errorBanner = null) }
                }
            }
        }
    }

    fun stopWebDropSession() {
        webDropNetworkMonitorJob?.cancel()
        webDropNetworkMonitorJob = null
        val hadServer = activeWebDrop != null
        runCatching { activeWebDrop?.stop() }
        activeWebDrop = null
        if (hadServer) {
            DropTransferService.stop(appContext)
        }
        _uiState.update {
            it.copy(
                webDropUrl = null,
                webDropShortAddress = null,
                webDropPin = null,
                webDropState = null,
                screen = if (it.screen == DropScreen.WEBDROP) DropScreen.HOME else it.screen,
            )
        }
    }

    fun toggleAutoAccept() {
        _uiState.update { it.copy(autoAcceptIncoming = !it.autoAcceptIncoming) }
    }

    fun toggleExtremeTurbo() {
        _uiState.update { it.copy(extremeTurboEnabled = !it.extremeTurboEnabled) }
    }

    fun openExtremeTurboScreen() {
        refreshExtremeTurboCapacities()
        _uiState.update {
            it.copy(
                screen = DropScreen.EXTREME_TURBO,
                extremeTurboEnabled = true,
                errorBanner = null,
            )
        }
    }

    fun refreshExtremeTurboCapacities() {
        val usbConnected = isUsbCableConnected()
        val usbMbps = if (usbConnected) 240 else 0 // ~30 MB/s realistic USB 2.0/ADB throughput
        val hotspotIp = LocalNetworkUtil.findStrictHotspotIpv4Address()
        val wifiIp = LocalNetworkUtil.findLocalIpv4Address()
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val linkMbps = runCatching { wm?.connectionInfo?.linkSpeed ?: 0 }.getOrDefault(0).coerceAtLeast(0)
        val freqMhz = runCatching { wm?.connectionInfo?.frequency ?: 0 }.getOrDefault(0)
        val (wifiReady, wifiLabel, wifiMbps) = when {
            hotspotIp != null -> Triple(true, "Hotspot Active ($hotspotIp)", if (freqMhz >= 4900) 400 else 280)
            wifiIp != null && linkMbps > 0 -> {
                val band = if (freqMhz >= 4900) "5 GHz" else if (freqMhz in 2400..2500) "2.4 GHz" else "Wi-Fi"
                // Real TCP goodput is ~60% of Wi-Fi PHY link speed
                Triple(true, "$band Wi-Fi ($linkMbps Mbps PHY)", (linkMbps * 6) / 10)
            }
            wifiIp != null -> Triple(true, "Wi-Fi LAN ($wifiIp)", 160)
            else -> Triple(false, "Off — Turn on Hotspot or Wi-Fi", 0)
        }
        _uiState.update {
            it.copy(
                turboUsbReady = usbConnected,
                turboUsbCapacityMbps = usbMbps,
                turboWifiReady = wifiReady,
                turboWifiLabel = wifiLabel,
                turboWifiCapacityMbps = wifiMbps,
            )
        }
    }

    fun establishExtremeTurboLink() {
        refreshExtremeTurboCapacities()
        ensurePcBackchannelListener()
        val s = _uiState.value
        val msg = when {
            s.turboUsbReady && s.turboWifiReady ->
                "Dual-Pipe Ready · USB-C (~${s.turboUsbCapacityMbps / 8} MB/s) + ${s.turboWifiLabel} (~${s.turboWifiCapacityMbps / 8} MB/s)"
            s.turboUsbReady ->
                "USB-C Ready · Turn on Hotspot or Wi-Fi to bond the 2nd pipe (or send over USB-C now)"
            s.turboWifiReady ->
                "Wireless Ready · Plug in USB-C cable to bond the 2nd pipe (or send over Wireless now)"
            else ->
                "Plug in USB-C cable and/or turn on Mobile Hotspot or Wi-Fi."
        }
        val action = if (!s.turboWifiReady) StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS) else null
        setStatus(msg, action)
        if (s.turboUsbReady) {
            val localWirelessIp = LocalNetworkUtil.findStrictHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address()
            val localName = _uiState.value.deviceName
            viewModelScope.launch(Dispatchers.IO) {
                val res = runCatching {
                    MultiLaneTransferCoordinator.pairWithPeer(
                        host = "127.0.0.1",
                        port = 44590,
                        localDeviceName = localName,
                        connectTimeoutMs = 2_500,
                        localSecondaryHost = localWirelessIp,
                        localSecondaryPort = LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT,
                    )
                }.getOrNull()
                if (res != null) {
                    peerTrustPolicy.approvePeer(res.remoteFingerprintHex)
                    res.remoteSecondaryHost?.let {
                        pairedPcWirelessHost = it
                        pairedPcWirelessPort = res.remoteSecondaryPort.takeIf { p -> p in 1..65535 }
                            ?: LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT
                    }
                    val bondMsg = if (pairedPcWirelessHost != null) {
                        "Extreme Turbo bonded with ${res.remoteDeviceName} · USB-C + Wireless ($pairedPcWirelessHost)"
                    } else {
                        "USB-C paired with ${res.remoteDeviceName} · Ready to Send or Receive"
                    }
                    _uiState.update { it.copy(connectedPeerName = res.remoteDeviceName, isSessionConnected = true) }
                    setStatus(bondMsg)
                }
            }
        }
    }

    fun startExtremeTurboSend() {
        _uiState.update { it.copy(extremeTurboEnabled = true) }
        if (isUsbCableConnected()) {
            startSendToPcUsbFlow()
        } else {
            startSendFlow()
        }
    }

    fun startExtremeTurboReceive() {
        _uiState.update { it.copy(extremeTurboEnabled = true) }
        startReceiveFlow()
    }

    fun setQrScannerOpen(open: Boolean) {
        _uiState.update { it.copy(isQrScannerOpen = open) }
    }

    private fun isWifiEnabled(): Boolean {
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return true
        return runCatching { wm.isWifiEnabled }.getOrDefault(true)
    }

    private fun isHotspotActive(): Boolean =
        runCatching { LocalNetworkUtil.findHotspotIpv4Address() != null }.getOrDefault(false)

    private fun isLocationEnabled(): Boolean {
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            ?: return true
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            runCatching { lm.isLocationEnabled }.getOrDefault(true)
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                android.provider.Settings.Secure.getInt(
                    appContext.contentResolver,
                    android.provider.Settings.Secure.LOCATION_MODE,
                    android.provider.Settings.Secure.LOCATION_MODE_OFF,
                ) != android.provider.Settings.Secure.LOCATION_MODE_OFF
            }.getOrDefault(true)
        }
    }

    private fun isWifiOrHotspotActive(): Boolean = isWifiEnabled() || isHotspotActive()

    private fun isUsbCableConnected(): Boolean {
        val usbIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        }.getOrNull()
        if (usbIntent?.getBooleanExtra("connected", false) == true) return true
        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
    }

    private fun setStatus(message: String, action: StatusAction? = null) {
        _uiState.update { it.copy(liveStatus = message, statusAction = action) }
    }

    fun retryLastTransfer() {
        val peer = _uiState.value.lastPeer ?: return
        connectToPeer(peer)
    }

    /**
     * Called when MainActivity resumes (e.g., right after user turns on Wi-Fi or Bluetooth in the
     * inline system panel): automatically resumes 5 GHz Direct or BLE/Wi-Fi discovery hands-free.
     */
    fun onAppResumed() {
        refreshPermissionIndicators()
        val current = _uiState.value
        if (current.screen != DropScreen.DISCOVERY) return
        if (current.role == DropRole.RECEIVER) {
            if (current.pcMode == PcTransferMode.PC_WIFI && activeServer != null) {
                val server = activeServer!!
                discoveryCoordinator.startAdvertising(
                    current.deviceName,
                    server.port,
                    activeServerFingerprintHex,
                    enableLanNsd = true,
                )
                val host = LocalNetworkUtil.findHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address()
                if (!host.isNullOrBlank()) {
                    setStatus("PC Ready · $host:${server.port} (Hotspot/Wi-Fi) or USB-C")
                }
            } else if (isWifiEnabled() && current.discovery.hotspot == null && activeServer != null) {
                startInstantHotspot(silentOnFail = true)
            }
        } else {
            if (current.pcMode == PcTransferMode.PC_WIFI && !isConnecting.get()) {
                discoveryCoordinator.startScanning(enableLanNsd = true)
                when {
                    isHotspotActive() -> setStatus("Mobile Hotspot active · Connect PC to it & scan Desktop QR")
                    isWifiEnabled() -> setStatus(
                        "Scan Desktop QR · Tip: Phone Hotspot is faster than router",
                        StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS),
                    )
                    else -> setStatus(
                        "Turn on Mobile Hotspot (fastest) or Wi-Fi to reach PC",
                        StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS),
                    )
                }
            } else if (isWifiOrHotspotActive() && !isConnecting.get()) {
                discoveryCoordinator.startScanning()
                bleDiscovery.startScanning(
                    onPeerFound = { peer ->
                        discoveryCoordinator.addDiscoveredPeer(peer)
                        setStatus("Found ${peer.deviceName} nearby — tap to send!")
                    },
                    onStatus = { msg -> setStatus(msg) },
                )
            }
        }
    }

    fun startInstantHotspot(silentOnFail: Boolean = false, prefer5Ghz: Boolean = true) {
        val server = activeServer ?: return
        val deviceName = _uiState.value.deviceName
        if (prefer5Ghz && _uiState.value.discovery.hotspot != null) return
        if (!isWifiEnabled()) {
            setStatus(
                "Wi-Fi is off — tap Enable Wi-Fi to start 5 GHz Direct / Hotspot",
                StatusAction("Enable Wi-Fi", SystemActionKind.ENABLE_WIFI),
            )
            return
        }
        if (!isLocationEnabled()) {
            val msg = "Location is OFF — Android requires Location ON to start Direct Hotspot / Wi-Fi Direct."
            setStatus(msg, StatusAction("Enable Location", SystemActionKind.OPEN_LOCATION_SETTINGS))
            _uiState.update { it.copy(errorBanner = msg) }
            return
        }
        if (!hotspotStartInFlight.compareAndSet(false, true)) return

        // 1. Try 5 GHz Wi-Fi Direct first (automatically downgrades to 2.4 GHz if a 2.4 GHz-only peer asks via BLE)
        setStatus(if (prefer5Ghz) "Starting 5 GHz Wi-Fi Direct…" else "Switching to 2.4 GHz Direct for peer…")
        wifiDirect5Ghz.create5GhzGroup(
            prefer5Ghz = prefer5Ghz,
            onStatus = { msg -> setStatus(msg) },
            onStarted = { directInfo ->
                hotspotStartInFlight.set(false)
                discoveryCoordinator.attachHotspot(
                    deviceName = deviceName,
                    port = server.port,
                    fingerprintHex = activeServerFingerprintHex,
                    hotspot = directInfo,
                )
                val uri = _uiState.value.discovery.bootstrapUri.orEmpty()
                if (uri.isNotBlank()) {
                    bleDiscovery.startAdvertising(
                        bootstrapUri = uri,
                        onDowngradeTo24GhzRequested = {
                            if (prefer5Ghz) {
                                startInstantHotspot(silentOnFail = true, prefer5Ghz = false)
                            }
                        },
                    ) { bleMsg ->
                        setStatus("${directInfo.bandLabel} ready · $bleMsg")
                    }
                }
                setStatus("${directInfo.bandLabel} ready (${directInfo.ssid}) · Waiting for sender")
            },
            onFailed = { directReason ->
                if (_uiState.value.discovery.hotspot != null) {
                    hotspotStartInFlight.set(false)
                    return@create5GhzGroup
                }
                wifiDirect5Ghz.stop()
                // 2. Automatic fallback to Android Local-Only Hotspot
                setStatus("$directReason -> Falling back to Instant Offline Hotspot…")
                hotspotManager.startReceiverHotspot(
                    onStarted = { hotspot ->
                        hotspotStartInFlight.set(false)
                        discoveryCoordinator.attachHotspot(
                            deviceName = deviceName,
                            port = server.port,
                            fingerprintHex = activeServerFingerprintHex,
                            hotspot = hotspot,
                        )
                        val uri = _uiState.value.discovery.bootstrapUri.orEmpty()
                        if (uri.isNotBlank()) {
                            bleDiscovery.startAdvertising(uri) { bleMsg ->
                                setStatus("Offline Hotspot ready · $bleMsg")
                            }
                        }
                        setStatus("Offline Hotspot ready (${hotspot.ssid}) · Waiting for sender")
                    },
                    onFailed = { hsReason ->
                        hotspotStartInFlight.set(false)
                        // Both 5 GHz Direct & Local-Only Hotspot failed — fall back to Wi-Fi LAN
                        discoveryCoordinator.startAdvertising(deviceName, server.port, activeServerFingerprintHex, enableLanNsd = true)
                        val lanUri = _uiState.value.discovery.bootstrapUri.orEmpty()
                        if (lanUri.isNotBlank()) {
                            bleDiscovery.startAdvertising(lanUri) { }
                        }
                        val localIp = _uiState.value.discovery.localHost ?: "LAN"
                        val action = when {
                            !isLocationEnabled() -> StatusAction("Enable Location", SystemActionKind.OPEN_LOCATION_SETTINGS)
                            hsReason.contains("hotspot", ignoreCase = true) || hsReason.contains("tether", ignoreCase = true) ->
                                StatusAction("Hotspot Settings", SystemActionKind.OPEN_HOTSPOT_SETTINGS)
                            else -> StatusAction("Wi-Fi Settings", SystemActionKind.ENABLE_WIFI)
                        }
                        val friendlyMsg = when {
                            !isLocationEnabled() ->
                                "Turn on Location (GPS) so DROP can start Direct Hotspot — currently on Wi-Fi ($localIp)."
                            hsReason.contains("incompatible", ignoreCase = true) || hsReason.contains("tether", ignoreCase = true) ->
                                "Mobile Hotspot is already ON — turn it OFF for 1-tap Direct Hotspot, or connect the sender to your Hotspot."
                            else ->
                                "Direct Hotspot unavailable ($hsReason) — using Wi-Fi ($localIp)."
                        }
                        setStatus(friendlyMsg, action)
                        if (!silentOnFail) {
                            _uiState.update { it.copy(errorBanner = friendlyMsg) }
                        }
                    },
                )
            },
        )
    }

    fun setChunkSize(bytes: Int) {
        if (bytes in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
            _uiState.update { it.copy(chunkSizeBytes = bytes) }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorBanner = null) }
    }

    fun startSendFlow() {
        startSendFlowInternal(PcTransferMode.NONE)
    }

    fun startSendToPcWifiFlow() {
        // Pair-first 2-way flow: scan Desktop QR once, unlock both Send & Receive immediately (no dummy file needed!)
        startReceiveFromPcFlow()
    }

    fun startSendToPcUsbFlow() {
        startSendFlowInternal(PcTransferMode.PC_USB)
        ensurePcBackchannelListener()
    }

    /**
     * Keeps port 44589 listening during a PC session so DROP Desktop can also send files
     * straight back to this phone without re-scanning or switching modes (true 2-way session).
     */
    private fun ensurePcBackchannelListener() {
        if (receiverSessionActive.get() || activeServer != null) return
        val chunkSize = _uiState.value.chunkSizeBytes
        val deviceName = _uiState.value.deviceName
        pcBackchannelJob?.cancel()
        pcBackchannelJob = viewModelScope.launch(Dispatchers.IO) {
            receiverSessionActive.set(true)
            try {
                val transport = TcpTlsTransport(requireTls13 = false)
                val server = runCatching { transport.bindServer(LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT) }.getOrNull()
                    ?: return@launch
                activeServer = server
                while (receiverSessionActive.get()) {
                    val conn = try {
                        server.accept()
                    } catch (e: Throwable) {
                        if (!receiverSessionActive.get()) break
                        if (e is java.net.SocketException && e.message?.contains("closed", ignoreCase = true) == true) break
                        continue
                    }
                    cancelFlag = AtomicBoolean(false)
                    conn.use { activeConn ->
                        val multiLane = MultiLaneTransferCoordinator(
                            config = TransferConfig(chunkSizeBytes = chunkSize),
                            resumeStore = resumeStore,
                            maxLanes = 4,
                        )
                        var pcTransferIdHex = ""
                        var pcTransferIdBytes: ByteArray? = null
                        val pcPendingUris = java.util.concurrent.ConcurrentHashMap<Int, String>()
                        val result = multiLane.receiveFiles(
                            server = server,
                            primaryConnection = activeConn,
                            localDeviceName = deviceName,
                            openTarget = { entry ->
                                val (file, handle) = SafUriHelper.openReceiveTarget(
                                    appContext,
                                    entry.relativePath,
                                    entry.sizeBytes,
                                    transferIdHex = pcTransferIdHex,
                                    fileIndex = entry.fileIndex,
                                    existingPendingUri = pcPendingUris[entry.fileIndex],
                                    onPendingUriCreated = { uriStr ->
                                        pcPendingUris[entry.fileIndex] = uriStr
                                        pcTransferIdBytes?.let { tid -> resumeStore.savePendingUris(tid, pcPendingUris) }
                                    },
                                )
                                file.absolutePath to handle
                            },
                            onApprovalRequired = { peerName, sasCode, manifest ->
                                val freeBytes = appContext.cacheDir.usableSpace
                                val requiredBytes = manifest.totalBytes + 100L * 1024L * 1024L
                                if (freeBytes > 0L && requiredBytes > freeBytes) {
                                    setStatus("Storage is low — need ${dev.drop.app.ui.Formatters.formatBytes(requiredBytes)} free (includes 100 MB buffer)")
                                    return@receiveFiles false
                                }
                                val peerFpHex = dev.drop.protocol.ChunkHasher.toHex(activeConn.peerFingerprintSha256)
                                // VAL-NEW-01: Never auto-approve based on localhost IP (127.0.0.1 / ::1).
                                // Only trust peers whose TLS certificate fingerprint was explicitly approved in this session.
                                val approved = if (peerTrustPolicy.isTrusted(peerFpHex, _uiState.value.autoAcceptIncoming)) {
                                    true
                                } else {
                                    val deferred = CompletableDeferred<Boolean>()
                                    approvalDeferred = deferred
                                    _uiState.update {
                                        it.copy(
                                            screen = DropScreen.CONFIRM_CONNECTION,
                                            pendingConnection = PendingConnectionInfo(
                                                peerName = peerName,
                                                sasCode = sasCode,
                                                tlsProtocol = activeConn.tlsProtocol,
                                                files = manifest.files,
                                                totalBytes = manifest.totalBytes,
                                                isReceiver = true,
                                            ),
                                        )
                                    }
                                    runBlocking { deferred.await() }
                                }
                                if (approved) {
                                    peerTrustPolicy.approvePeer(peerFpHex)
                                    pcTransferIdBytes = manifest.transferId
                                    pcTransferIdHex = dev.drop.protocol.ChunkHasher.toHex(manifest.transferId)
                                    pcPendingUris.clear()
                                    pcPendingUris.putAll(resumeStore.loadPendingUris(manifest.transferId))
                                    _uiState.update {
                                        it.copy(
                                            connectedPeerName = peerName,
                                            isSessionConnected = true,
                                            screen = DropScreen.TRANSFER_PROGRESS,
                                        )
                                    }
                                    setStatus("Receiving from $peerName (2-way PC session)…")
                                }
                                approved
                            },
                            cancelFlag = cancelFlag,
                            onProgress = { prog ->
                                _uiState.update { it.copy(screen = DropScreen.TRANSFER_PROGRESS, progress = prog) }
                            },
                            localSecondaryHost = LocalNetworkUtil.findStrictHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address(),
                            localSecondaryPort = LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT,
                        )
                        if (MultiLaneTransferCoordinator.isHeartbeat(result)) {
                            continue
                        }
                        val pairedInfo = MultiLaneTransferCoordinator.extractPairedPeerInfo(result)
                        if (pairedInfo != null) {
                            val peerFpHex = dev.drop.protocol.ChunkHasher.toHex(activeConn.peerFingerprintSha256)
                            peerTrustPolicy.approvePeer(peerFpHex)
                            pairedInfo.secondaryHost?.let {
                                pairedPcWirelessHost = it
                                pairedPcWirelessPort = pairedInfo.secondaryPort.takeIf { p -> p in 1..65535 }
                                    ?: LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT
                            }
                            _uiState.update {
                                it.copy(
                                    connectedPeerName = pairedInfo.deviceName,
                                    isSessionConnected = true,
                                )
                            }
                            val bondNote = if (pairedPcWirelessHost != null) " · Dual-Pipe ($pairedPcWirelessHost)" else ""
                            setStatus("Paired with ${pairedInfo.deviceName}$bondNote · Ready for 2-way Extreme Turbo")
                            continue
                        }
                        if (result is TransferResult.Completed) {
                            receivedRepository.scanReceivedPaths(result.savedPaths)
                            refreshReceivedFiles()
                            setStatus("Received ${result.totalFiles} file(s) from PC · 2-way session active")
                        } else if (result is TransferResult.Cancelled) {
                            if (cancelFlag.get()) {
                                cleanupCancelledPendingUris(pcTransferIdBytes, pcPendingUris)
                            }
                            setStatus("Transfer cancelled: ${result.reason}")
                        }
                        _uiState.update {
                            it.copy(screen = DropScreen.TRANSFER_DONE, result = result, pendingConnection = null)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Silent close when returning home
            } finally {
                receiverSessionActive.set(false)
                runCatching { activeServer?.close() }
                activeServer = null
            }
        }
    }

    private fun startSendFlowInternal(mode: PcTransferMode) {
        val keepExistingLink = mode == PcTransferMode.NONE && activeConnectedPeer != null && activeTargetHost != null
        if (!keepExistingLink) {
            stopActiveWork()
        } else {
            selectedById.clear()
        }
        refreshPermissionIndicators()
        _uiState.update {
            it.copy(
                role = DropRole.SENDER,
                pcMode = mode,
                screen = DropScreen.FILE_SELECTION,
                selectedItemIds = emptySet(),
                selectedFiles = emptyList(),
                searchQuery = "",
                errorBanner = null,
                result = null,
                progress = null,
            )
        }
        loadCategory(_uiState.value.activeCategory, forceRefresh = false)
    }

    fun sendMoreOnActiveConnection() {
        startSendFlow()
    }

    fun readyForNextReceive() {
        _uiState.update {
            it.copy(
                screen = DropScreen.DISCOVERY,
                progress = null,
                result = null,
                pendingConnection = null,
            )
        }
        setStatus("Connected · Ready for next transfer from sender")
    }

    fun selectShareCategory(category: ShareCategory) {
        val hasMedia = DropPermissions.hasMediaPermissions(appContext)
        _uiState.update {
            it.copy(activeCategory = category, hasMediaPermission = hasMedia, searchQuery = "")
        }
        loadCategory(category, forceRefresh = false)
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun refreshMediaAfterPermissionGrant() {
        val hasMedia = DropPermissions.hasMediaPermissions(appContext)
        val partialMedia = DropPermissions.hasPartialMediaAccess(appContext)
        _uiState.update { it.copy(hasMediaPermission = hasMedia, hasPartialMediaAccess = partialMedia) }
        loadCategory(_uiState.value.activeCategory, forceRefresh = true)
    }

    private fun loadCategory(category: ShareCategory, forceRefresh: Boolean) {
        if (!forceRefresh && _uiState.value.catalogByCategory.containsKey(category)) return
        _uiState.update { it.copy(loadingCategory = category) }
        viewModelScope.launch(Dispatchers.IO) {
            val items = when (category) {
                ShareCategory.APPS -> mediaRepository.loadApps(includeSystem = _uiState.value.includeSystemApps)
                ShareCategory.PHOTOS -> mediaRepository.loadPhotos()
                ShareCategory.VIDEOS -> mediaRepository.loadVideos()
                ShareCategory.AUDIO -> mediaRepository.loadAudio()
                ShareCategory.FILES -> mediaRepository.loadDocuments()
            }
            _uiState.update { state ->
                state.copy(
                    catalogByCategory = state.catalogByCategory + (category to items),
                    loadingCategory = if (state.loadingCategory == category) null else state.loadingCategory,
                )
            }
        }
    }

    fun toggleShareableItem(item: ShareableItem) {
        if (selectedById.containsKey(item.id)) {
            selectedById.remove(item.id)
        } else {
            selectedById[item.id] = item.outgoingSpec
        }
        syncSelectionState()
    }

    fun clearSelection() {
        selectedById.clear()
        syncSelectionState()
    }

    fun addSelectedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            var added = false
            for (uri in uris) {
                val spec = SafUriHelper.resolveOutgoingSpec(appContext.contentResolver, uri) ?: continue
                selectedById["saf:$uri"] = spec
                added = true
            }
            if (added) {
                syncSelectionState()
                activeWebDrop?.setSharedFiles(selectedById.values.toList())
                _uiState.update { it.copy(errorBanner = null) }
            }
        }
    }

    fun removeSelectedFile(index: Int) {
        val key = selectedById.keys.elementAtOrNull(index) ?: return
        selectedById.remove(key)
        syncSelectionState()
    }

    private fun syncSelectionState() {
        _uiState.update {
            it.copy(
                selectedItemIds = selectedById.keys.toSet(),
                selectedFiles = selectedById.values.toList(),
            )
        }
    }

    fun proceedToSenderDiscovery() {
        if (_uiState.value.selectedFiles.isEmpty()) {
            _uiState.update { it.copy(errorBanner = "Select at least one file to send.") }
            return
        }
        // If we are ALREADY connected to a receiver's Direct Hotspot / 5 GHz link, send immediately!
        val existingPeer = activeConnectedPeer
        if (existingPeer != null && activeTargetHost != null) {
            connectToPeer(existingPeer)
            return
        }

        // Explicit USB-C Cable Turbo mode: enforce cable connection first before connecting to 127.0.0.1:44590
        if (_uiState.value.pcMode == PcTransferMode.PC_USB) {
            if (!isUsbCableConnected()) {
                val msg = "USB-C cable not connected — plug phone into your laptop with a USB-C data cable, allow USB Debugging, and click Connect on DROP Desktop."
                _uiState.update { it.copy(errorBanner = msg) }
                setStatus("Plug in USB-C cable first")
                return
            }
            val usbPeer = DiscoveredPeer(
                id = "usb-c-pc",
                deviceName = "PC (USB-C Cable)",
                host = "127.0.0.1",
                port = 44590,
                backend = DiscoveryBackend.QR_BOOTSTRAP,
            )
            setStatus("Connecting to PC over USB-C cable (127.0.0.1:${usbPeer.port})…")
            connectToPeer(usbPeer)
            return
        }

        val isPcWifi = _uiState.value.pcMode == PcTransferMode.PC_WIFI
        // Enforce Wi-Fi or Hotspot BEFORE entering Discovery so user never lands on a dead screen
        if (!isWifiOrHotspotActive()) {
            val msg = if (isPcWifi) {
                "Hotspot / Wi-Fi is OFF — turn on Mobile Hotspot (fastest) or Wi-Fi first, then tap Send again."
            } else {
                "Wi-Fi is OFF — turn on Wi-Fi first so DROP can connect directly."
            }
            _uiState.update { it.copy(errorBanner = msg) }
            setStatus(
                msg,
                if (isPcWifi) StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS)
                else StatusAction("Enable Wi-Fi", SystemActionKind.ENABLE_WIFI),
            )
            return
        }

        _uiState.update { it.copy(screen = DropScreen.DISCOVERY, isQrScannerOpen = true, errorBanner = null) }
        discoveryCoordinator.startScanning(enableLanNsd = isPcWifi)

        if (isPcWifi) {
            when {
                isHotspotActive() -> setStatus("Mobile Hotspot active · Connect laptop to it & scan Desktop QR")
                isWifiEnabled() -> setStatus(
                    "Scan Desktop QR · Tip: Phone Hotspot is much faster than router",
                    StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS),
                )
                else -> setStatus(
                    "Turn on Mobile Hotspot (fastest) or Wi-Fi to reach your PC",
                    StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS),
                )
            }
        } else if (!isWifiOrHotspotActive()) {
            setStatus(
                "Wi-Fi is off — tap Enable Wi-Fi so DROP can connect directly",
                StatusAction("Enable Wi-Fi", SystemActionKind.ENABLE_WIFI),
            )
        } else {
            val bleStarted = bleDiscovery.startScanning(
                onPeerFound = { peer ->
                    discoveryCoordinator.addDiscoveredPeer(peer)
                    setStatus("Found ${peer.deviceName} nearby — tap to send!")
                },
                onStatus = { msg ->
                    val btAction = if (!bleDiscovery.isBluetoothEnabled()) {
                        StatusAction("Enable Bluetooth", SystemActionKind.ENABLE_BLUETOOTH)
                    } else {
                        null
                    }
                    setStatus(msg, btAction)
                },
            )
            if (!bleStarted && !bleDiscovery.isBluetoothEnabled()) {
                setStatus(
                    "Bluetooth off — scan QR or enable Bluetooth for auto-discovery",
                    StatusAction("Enable Bluetooth", SystemActionKind.ENABLE_BLUETOOTH),
                )
            }
        }

        val pendingUri = _uiState.value.pendingBootstrapUri
        if (!pendingUri.isNullOrBlank()) {
            _uiState.update { it.copy(pendingBootstrapUri = null) }
            connectViaBootstrapInput(pendingUri)
        }
    }

    fun handleIncomingDeepLink(uri: Uri?) {
        val raw = uri?.toString() ?: return
        if (!raw.startsWith("drop://v1?", ignoreCase = true)) return
        // Security: require a TLS fingerprint pin on external BROWSABLE deep links to prevent LAN MITM
        val parsed = dev.drop.discovery.BootstrapPayload.parse(raw)
        if (parsed == null || parsed.fingerprintPrefix.isBlank()) {
            _uiState.update { it.copy(errorBanner = "Ignored unverified DROP link (missing TLS fingerprint pin).") }
            return
        }
        if (_uiState.value.selectedFiles.isNotEmpty()) {
            connectViaBootstrapInput(raw)
        } else {
            _uiState.update {
                it.copy(
                    role = DropRole.SENDER,
                    screen = DropScreen.FILE_SELECTION,
                    pendingBootstrapUri = raw,
                    errorBanner = "Bootstrap link ready — pick files to send.",
                )
            }
        }
    }

    fun connectViaBootstrapInput(rawInput: String) {
        val peer = discoveryCoordinator.parseBootstrapPeer(rawInput)
        if (peer == null) {
            _uiState.update { it.copy(errorBanner = "Invalid QR link or IP:port format.") }
            return
        }
        _uiState.update { it.copy(isQrScannerOpen = false) }
        // Instant 2-way Receive-from-PC pairing: if user is in Receive-from-PC mode, pair without sending a dummy file!
        if (_uiState.value.role == DropRole.RECEIVER && _uiState.value.pcMode == PcTransferMode.PC_WIFI) {
            pairWithPcForReceive(peer)
            return
        }
        connectToPeer(peer)
    }

    private fun pairWithPcForReceive(peer: DiscoveredPeer) {
        viewModelScope.launch(Dispatchers.IO) {
            setStatus("Pairing with ${peer.deviceName} (${peer.host}:${peer.port})…")
            try {
                val res = MultiLaneTransferCoordinator.pairWithPeer(
                    host = peer.host,
                    port = peer.port,
                    localDeviceName = _uiState.value.deviceName,
                    expectedFingerprintPrefix = peer.fingerprintPrefix,
                )
                peerTrustPolicy.approvePeer(res.remoteFingerprintHex)
                activeConnectedPeer = peer.copy(deviceName = res.remoteDeviceName)
                activeTargetHost = peer.host
                activeSocketFactory = null
                _uiState.update {
                    it.copy(
                        isSessionConnected = true,
                        connectedPeerName = res.remoteDeviceName,
                        errorBanner = null,
                    )
                }
                setStatus("Paired with ${res.remoteDeviceName} · Receive now or tap Send Files to PC!")
            } catch (t: Throwable) {
                val friendly = dev.drop.app.transfer.DropErrorTranslator.explain(t.message, isUsbC = false)
                _uiState.update { it.copy(errorBanner = "${friendly.title}: ${friendly.actionHint}") }
                setStatus(friendly.formatCompact())
            }
        }
    }

    fun connectToPeer(peer: DiscoveredPeer) {
        val files = _uiState.value.selectedFiles
        if (files.isEmpty()) {
            _uiState.update { it.copy(errorBanner = "Select files first.") }
            return
        }
        val isUsbLoopback = peer.host == "127.0.0.1"
        if (!isUsbLoopback && !isWifiOrHotspotActive()) {
            val isPc = _uiState.value.pcMode == PcTransferMode.PC_WIFI
            setStatus(
                if (isPc) "Turn on Mobile Hotspot or Wi-Fi to connect to ${peer.deviceName}" else "Wi-Fi is off — tap Enable Wi-Fi to connect to ${peer.deviceName}",
                if (isPc) StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS) else StatusAction("Enable Wi-Fi", SystemActionKind.ENABLE_WIFI),
            )
            return
        }
        if (!isConnecting.compareAndSet(false, true)) return

        discoveryCoordinator.stop()
        bleDiscovery.stopScanning()
        cancelFlag = AtomicBoolean(false)
        val chunkSize = _uiState.value.chunkSizeBytes
        val deviceName = _uiState.value.deviceName
        _uiState.update { it.copy(lastPeer = peer, isQrScannerOpen = false, errorBanner = null) }

        activeJob?.cancel()
        activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val alreadyLinked = activeConnectedPeer?.id == peer.id && activeTargetHost != null
                var targetHost = if (alreadyLinked) activeTargetHost!! else peer.host
                var socketFactory: javax.net.SocketFactory? = if (alreadyLinked) activeSocketFactory else null
                var activeModeLabel = when {
                    isUsbLoopback -> "USB-C Cable"
                    peer.hotspotSsid.startsWith("DIRECT-", true) -> "Wi-Fi Direct"
                    peer.hotspotSsid.isNotBlank() -> "Direct Hotspot"
                    isHotspotActive() && !isWifiEnabled() -> "Mobile Hotspot"
                    else -> "Wi-Fi LAN"
                }

                if (!alreadyLinked && peer.hotspotSsid.isNotBlank()) {
                    var p2pIp: String? = null
                    if (peer.hotspotSsid.startsWith("DIRECT-", ignoreCase = true)) {
                        setStatus("Joining ${peer.deviceName} on 5 GHz Wi-Fi Direct…")
                        p2pIp = wifiDirect5Ghz.joinGroupBlocking(peer.hotspotSsid, peer.hotspotPassword)
                    }

                    if (!p2pIp.isNullOrBlank()) {
                        targetHost = p2pIp
                        activeModeLabel = "Wi-Fi Direct"
                        setStatus("Connected on Wi-Fi Direct ($targetHost) · Starting TLS 1.3…")
                    } else {
                        setStatus("Switching to direct Wi-Fi join (${peer.hotspotSsid})…")
                        val joined = hotspotManager.joinHotspotBlocking(peer.hotspotSsid, peer.hotspotPassword)
                        if (joined != null) {
                            targetHost = joined.gatewayHost?.takeIf { it.isNotBlank() } ?: peer.host
                            socketFactory = joined.network.socketFactory
                            activeModeLabel = "Direct Hotspot"
                            setStatus("Joined ${peer.hotspotSsid} ($targetHost) · Starting TLS 1.3…")
                        } else {
                            activeModeLabel = "Direct IP"
                            setStatus("Wi-Fi join skipped -> Trying direct ${peer.host}:${peer.port}…")
                        }
                    }
                } else if (alreadyLinked) {
                    setStatus("Reusing active direct link ($targetHost) · Sending immediately…")
                } else {
                    setStatus("Connecting to ${peer.deviceName} (${peer.host}:${peer.port})…")
                }

                activeConnectedPeer = peer
                activeTargetHost = targetHost
                activeSocketFactory = socketFactory
                _uiState.update { it.copy(isSessionConnected = true, connectedPeerName = peer.deviceName) }
                startSessionLivenessMonitor()

                val transport = TcpTlsTransport(requireTls13 = false)
                val preparedFiles = files.map { it.prepareBeforeSend?.invoke() ?: it }
                val transferConfig = TransferConfig(chunkSizeBytes = chunkSize)
                val manifestPreview = DropTransferEngine(transferConfig).buildManifest(preparedFiles, chunkSize)
                val multiLane = MultiLaneTransferCoordinator(config = transferConfig, maxLanes = 4)

                var primaryConn: dev.drop.transport.TransportConnection? = null
                var lastErr: Throwable? = null
                for (attempt in 1..3) {
                    try {
                        setStatus("Opening encrypted TLS 1.3 stream ($attempt/3)…")
                        primaryConn = transport.connect(
                            host = targetHost,
                            port = peer.port,
                            baseSocketFactory = socketFactory,
                        )
                        break
                    } catch (e: Throwable) {
                        lastErr = e
                        if (attempt < 3) {
                            setStatus("Waiting for link settle ($attempt/3) -> retrying…")
                            kotlinx.coroutines.delay(500L * attempt)
                        }
                    }
                }
                val conn = primaryConn ?: throw (lastErr ?: IllegalStateException("Unable to reach $targetHost:${peer.port}"))

                conn.use { activeConn ->
                    if (peer.fingerprintPrefix.isNotBlank() &&
                        !SasPairing.matchesFingerprintPrefix(peer.fingerprintPrefix, activeConn.peerFingerprintSha256)
                    ) {
                        setStatus("TLS fingerprint mismatch — transfer blocked for safety")
                        _uiState.update {
                            it.copy(
                                screen = DropScreen.TRANSFER_DONE,
                                result = TransferResult.Failed("Peer TLS fingerprint did not match QR/BLE pin."),
                            )
                        }
                        return@launch
                    }

                    // Bind this authenticated peer's TLS fingerprint to our session trust policy
                    // so legitimate 2-way USB-C/Wi-Fi replies from this exact peer are recognized without IP trust.
                    peerTrustPolicy.approvePeer(dev.drop.protocol.ChunkHasher.toHex(activeConn.peerFingerprintSha256))

                    _uiState.update {
                        it.copy(
                            screen = DropScreen.CONFIRM_CONNECTION,
                            pendingConnection = PendingConnectionInfo(
                                peerName = peer.deviceName,
                                sasCode = activeConn.sasCode,
                                tlsProtocol = activeConn.tlsProtocol,
                                files = manifestPreview.files,
                                totalBytes = manifestPreview.totalBytes,
                                isReceiver = false,
                            ),
                        )
                    }

                    DropTransferService.updateProgress(appContext, "DROP Sending", "Connecting to ${peer.deviceName}", 0)

                    isTransferring.set(true)
                    val pinnedPeerFp = activeConn.peerFingerprintSha256
                    val primaryIsUsb = targetHost == "127.0.0.1"
                    val primaryMed = if (primaryIsUsb) {
                        MultiLaneTransferCoordinator.LaneMedium.WIRED
                    } else {
                        MultiLaneTransferCoordinator.LaneMedium.WIRELESS
                    }
                    // Extreme Turbo: always refresh PC's live wireless IP over USB-C (~20ms) so switching
                    // between campus Wi-Fi and Mobile Hotspot immediately bonds the new IP instead of a stale one!
                    if (_uiState.value.extremeTurboEnabled && primaryIsUsb) {
                        val localWirelessIp = LocalNetworkUtil.findStrictHotspotIpv4Address() ?: LocalNetworkUtil.findLocalIpv4Address()
                        val freshPair = runCatching {
                            MultiLaneTransferCoordinator.pairWithPeer(
                                host = targetHost,
                                port = peer.port,
                                localDeviceName = deviceName,
                                connectTimeoutMs = 1_500,
                                localSecondaryHost = localWirelessIp,
                                localSecondaryPort = LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT,
                            )
                        }.getOrNull()
                        if (freshPair != null) {
                            pairedPcWirelessHost = freshPair.remoteSecondaryHost
                            pairedPcWirelessPort = freshPair.remoteSecondaryPort.takeIf { it in 1..65535 }
                                ?: LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT
                        }
                    }
                    val bondWifiFromUsb = _uiState.value.extremeTurboEnabled && primaryIsUsb && !pairedPcWirelessHost.isNullOrBlank()
                    val bondUsbFromWifi = _uiState.value.extremeTurboEnabled && !primaryIsUsb && isUsbCableConnected()
                    val secondaryWifiHost = pairedPcWirelessHost
                    val secondaryWifiPort = pairedPcWirelessPort
                    val result = try {
                        var attemptRes = multiLane.sendFiles(
                            primaryConnection = activeConn,
                            localDeviceName = deviceName,
                            files = preparedFiles,
                            primaryMedium = primaryMed,
                            openHelperConnectionForLane = { laneId ->
                                if (bondWifiFromUsb && laneId >= 2 && secondaryWifiHost != null) {
                                    // Extreme Turbo (USB primary): Lanes 0-1 over USB-C, Lanes 2-3 over Wi-Fi/Hotspot
                                    runCatching {
                                        transport.connect(
                                            host = secondaryWifiHost,
                                            port = secondaryWifiPort,
                                            connectTimeoutMs = 2_500,
                                            baseSocketFactory = socketFactory,
                                        ) to MultiLaneTransferCoordinator.LaneMedium.WIRELESS
                                    }.getOrElse {
                                        transport.connect(
                                            host = targetHost,
                                            port = peer.port,
                                            connectTimeoutMs = 4_000,
                                            baseSocketFactory = socketFactory,
                                        ) to primaryMed
                                    }
                                } else if (bondUsbFromWifi && laneId >= 2) {
                                    // Extreme Turbo (Wi-Fi primary): Lanes 0-1 over Wi-Fi, Lanes 2-3 over USB-C
                                    runCatching {
                                        transport.connect(
                                            host = "127.0.0.1",
                                            port = 44590,
                                            connectTimeoutMs = 2_500,
                                        ) to MultiLaneTransferCoordinator.LaneMedium.WIRED
                                    }.getOrElse {
                                        transport.connect(
                                            host = targetHost,
                                            port = peer.port,
                                            connectTimeoutMs = 4_000,
                                            baseSocketFactory = socketFactory,
                                        ) to primaryMed
                                    }
                                } else {
                                    transport.connect(
                                        host = targetHost,
                                        port = peer.port,
                                        connectTimeoutMs = 4_000,
                                        baseSocketFactory = socketFactory,
                                    ) to primaryMed
                                }
                            },
                            cancelFlag = cancelFlag,
                            onLanesActivated = { lanes ->
                                val telemetry = LinkTelemetryInspector.inspect(
                                    context = appContext,
                                    modeLabel = activeModeLabel,
                                    targetHost = targetHost,
                                )
                                val summary = telemetry.formatCompact(lanes, activeConn.tlsProtocol)
                                _uiState.update { it.copy(linkSummary = summary, linkHint = telemetry.hint) }
                                setStatus(summary)
                            },
                            onProgress = { prog ->
                                val pct = (prog.fraction * 100f).toInt()
                                DropTransferService.updateProgress(
                                    appContext,
                                    "Sending ${prog.currentFileName}",
                                    "$pct% · ${dev.drop.app.ui.Formatters.formatSpeed(prog.speedBytesPerSec)}",
                                    pct,
                                )
                                _uiState.update {
                                    it.copy(screen = DropScreen.TRANSFER_PROGRESS, progress = prog)
                                }
                            },
                        )
                        // Self-healing auto-reconnect & resume (up to 2 automatic retries on transient Wi-Fi blips)
                        var retry = 1
                        while (attemptRes is TransferResult.Failed && !cancelFlag.get() && retry <= 2) {
                            setStatus("Link blip — auto-reconnecting & resuming ($retry/2)…")
                            kotlinx.coroutines.delay(1_500L * retry)
                            if (cancelFlag.get()) break
                            val retryRes = runCatching {
                                transport.connect(
                                    host = targetHost,
                                    port = peer.port,
                                    baseSocketFactory = socketFactory,
                                ).use { retryConn ->
                                    if (!retryConn.peerFingerprintSha256.contentEquals(pinnedPeerFp)) {
                                        return@use TransferResult.Failed("Peer TLS identity changed during reconnect.")
                                    }
                                    multiLane.sendFiles(
                                        primaryConnection = retryConn,
                                        localDeviceName = deviceName,
                                        files = preparedFiles,
                                        openHelperConnection = {
                                            transport.connect(
                                                host = targetHost,
                                                port = peer.port,
                                                connectTimeoutMs = 4_000,
                                                baseSocketFactory = socketFactory,
                                            )
                                        },
                                        cancelFlag = cancelFlag,
                                        onProgress = { prog ->
                                            val pct = (prog.fraction * 100f).toInt()
                                            DropTransferService.updateProgress(
                                                appContext,
                                                "Resuming ${prog.currentFileName}",
                                                "$pct% · ${dev.drop.app.ui.Formatters.formatSpeed(prog.speedBytesPerSec)}",
                                                pct,
                                            )
                                            _uiState.update {
                                                it.copy(screen = DropScreen.TRANSFER_PROGRESS, progress = prog)
                                            }
                                        },
                                    )
                                }
                            }.getOrElse { e -> TransferResult.Failed(e.message ?: e.javaClass.simpleName, e) }
                            attemptRes = retryRes
                            retry++
                        }
                        attemptRes
                    } finally {
                        isTransferring.set(false)
                    }
                    DropTransferService.stop(appContext)
                    val retryAction = if (result is TransferResult.Failed) {
                        StatusAction("Retry & Resume", SystemActionKind.RETRY_CONNECT)
                    } else {
                        null
                    }
                    setStatus(
                        when (result) {
                            is TransferResult.Completed -> "Transfer complete"
                            is TransferResult.Cancelled -> "Transfer cancelled: ${result.reason}"
                            else -> "Transfer interrupted — checkpoint saved"
                        },
                        retryAction,
                    )
                    _uiState.update {
                        it.copy(screen = DropScreen.TRANSFER_DONE, result = result, pendingConnection = null)
                    }
                }
            } catch (t: Throwable) {
                DropTransferService.stop(appContext)
                val friendly = dev.drop.app.transfer.DropErrorTranslator.explain(
                    rawMessage = t.message,
                    isUsbC = isUsbLoopback,
                )
                setStatus(
                    friendly.formatCompact(),
                    StatusAction("Retry & Resume", SystemActionKind.RETRY_CONNECT),
                )
                _uiState.update {
                    it.copy(
                        screen = DropScreen.TRANSFER_DONE,
                        result = TransferResult.Failed(t.message ?: friendly.title, t),
                        pendingConnection = null,
                    )
                }
            } finally {
                isConnecting.set(false)
            }
        }
    }

    fun startReceiveFlow() {
        startReceiveFlowInternal(forPc = false)
    }

    fun startReceiveFromPcFlow() {
        startReceiveFlowInternal(forPc = true)
    }

    private fun startReceiveFlowInternal(forPc: Boolean) {
        if (!isWifiOrHotspotActive()) {
            val msg = if (forPc) {
                "Hotspot / Wi-Fi is OFF — turn on Mobile Hotspot (fastest) or Wi-Fi first."
            } else {
                "Wi-Fi is OFF — turn on Wi-Fi first so DROP can start direct Receive mode."
            }
            _uiState.update { it.copy(errorBanner = msg) }
            setStatus(
                msg,
                if (forPc) StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS)
                else StatusAction("Enable Wi-Fi", SystemActionKind.ENABLE_WIFI),
            )
            return
        }
        stopActiveWork()
        cancelFlag = AtomicBoolean(false)
        val chunkSize = _uiState.value.chunkSizeBytes
        val deviceName = _uiState.value.deviceName

        _uiState.update {
            it.copy(
                role = DropRole.RECEIVER,
                pcMode = if (forPc) PcTransferMode.PC_WIFI else PcTransferMode.NONE,
                screen = DropScreen.DISCOVERY,
                isQrScannerOpen = forPc,
                errorBanner = null,
                result = null,
                progress = null,
                pendingConnection = null,
            )
        }

        activeJob = viewModelScope.launch(Dispatchers.IO) {
            receiverSessionActive.set(true)
            try {
                val transport = TcpTlsTransport(requireTls13 = false)
                val server = runCatching { transport.bindServer(LocalDiscoveryCoordinator.DEFAULT_DIRECT_PORT) }
                    .getOrElse { transport.bindServer(0) }
                activeServer = server

                val fpHex = dev.drop.protocol.ChunkHasher.toHex(server.localFingerprintSha256)
                activeServerFingerprintHex = fpHex
                if (forPc) {
                    // PC mode: advertise on Wi-Fi LAN / Mobile Hotspot + keep port 44589 open for 1-click USB-C adb forward
                    discoveryCoordinator.startAdvertising(deviceName, server.port, fpHex, enableLanNsd = true)
                    val hostIp = LocalNetworkUtil.findHotspotIpv4Address()
                        ?: LocalNetworkUtil.findLocalIpv4Address()
                        ?: _uiState.value.discovery.localHost
                    if (!hostIp.isNullOrBlank()) {
                        val kind = if (isHotspotActive() && !isWifiEnabled()) "Hotspot" else "Wi-Fi"
                        setStatus("PC Ready · $kind $hostIp:${server.port} or plug USB-C")
                    } else {
                        setStatus(
                            "No Wi-Fi or Hotspot active — open Hotspot or plug USB-C",
                            StatusAction("Open Hotspot", SystemActionKind.OPEN_HOTSPOT_SETTINGS),
                        )
                    }
                } else {
                    // Direct 5 GHz Wi-Fi Direct / Hotspot ONLY (never broadcasts 127.0.0.1 or slow router LAN first)
                    discoveryCoordinator.startAdvertising(deviceName, server.port, fpHex, enableLanNsd = false)
                    startInstantHotspot(silentOnFail = true)
                }

                // Persistent receiver loop: stays connected across multiple consecutive batches until Disconnect!
                while (receiverSessionActive.get()) {
                    val conn = try {
                        server.accept()
                    } catch (e: Throwable) {
                        if (!receiverSessionActive.get()) break
                        if (e is java.net.SocketException && e.message?.contains("closed", ignoreCase = true) == true) break
                        continue
                    }

                    cancelFlag = AtomicBoolean(false)
                    val hs = _uiState.value.discovery.hotspot
                    val recvTelemetry = LinkTelemetryInspector.inspect(
                        context = appContext,
                        modeLabel = if (hs?.is5GhzDirect == true) "Wi-Fi Direct" else if (hs != null) "Direct Hotspot" else "Wi-Fi LAN",
                        targetHost = hs?.host ?: _uiState.value.discovery.localHost.orEmpty(),
                        knownFrequencyMhz = hs?.frequencyMhz ?: 0,
                    )
                    val recvSummary = recvTelemetry.formatCompact(4, conn.tlsProtocol)
                    _uiState.update { it.copy(isSessionConnected = true, linkSummary = recvSummary, linkHint = recvTelemetry.hint) }
                    setStatus(recvSummary)

                    conn.use { activeConn ->
                        val multiLane = MultiLaneTransferCoordinator(
                            config = TransferConfig(chunkSizeBytes = chunkSize),
                            resumeStore = resumeStore,
                            maxLanes = 4,
                        )
                        var recvTransferIdHex = ""
                        var recvTransferIdBytes: ByteArray? = null
                        val recvPendingUris = java.util.concurrent.ConcurrentHashMap<Int, String>()
                        val result = multiLane.receiveFiles(
                            server = server,
                            primaryConnection = activeConn,
                            localDeviceName = deviceName,
                            openTarget = { entry ->
                                val (file, handle) = SafUriHelper.openReceiveTarget(
                                    appContext,
                                    entry.relativePath,
                                    entry.sizeBytes,
                                    transferIdHex = recvTransferIdHex,
                                    fileIndex = entry.fileIndex,
                                    existingPendingUri = recvPendingUris[entry.fileIndex],
                                    onPendingUriCreated = { uriStr ->
                                        recvPendingUris[entry.fileIndex] = uriStr
                                        recvTransferIdBytes?.let { tid -> resumeStore.savePendingUris(tid, recvPendingUris) }
                                    },
                                )
                                file.absolutePath to handle
                            },
                            onApprovalRequired = { peerName, sasCode, manifest ->
                                // Stop BLE GATT advertising once a peer connects to minimize credential exposure
                                bleDiscovery.stopAdvertising()
                                val freeBytes = appContext.cacheDir.usableSpace
                                val requiredBytes = manifest.totalBytes + 100L * 1024L * 1024L
                                if (freeBytes > 0L && requiredBytes > freeBytes) {
                                    setStatus("Storage is low — need ${dev.drop.app.ui.Formatters.formatBytes(requiredBytes)} free (includes 100 MB buffer)")
                                    return@receiveFiles false
                                }
                                val peerFpHex = dev.drop.protocol.ChunkHasher.toHex(activeConn.peerFingerprintSha256)
                                _uiState.update { it.copy(connectedPeerName = peerName) }
                                val approved = if (peerTrustPolicy.isTrusted(peerFpHex, _uiState.value.autoAcceptIncoming)) {
                                    true
                                } else {
                                    val deferred = CompletableDeferred<Boolean>()
                                    approvalDeferred = deferred
                                    _uiState.update {
                                        it.copy(
                                            screen = DropScreen.CONFIRM_CONNECTION,
                                            pendingConnection = PendingConnectionInfo(
                                                peerName = peerName,
                                                sasCode = sasCode,
                                                tlsProtocol = activeConn.tlsProtocol,
                                                files = manifest.files,
                                                totalBytes = manifest.totalBytes,
                                                isReceiver = true,
                                            ),
                                        )
                                    }
                                    runBlocking { deferred.await() }
                                }
                                if (approved) {
                                    peerTrustPolicy.approvePeer(peerFpHex)
                                    recvTransferIdBytes = manifest.transferId
                                    recvTransferIdHex = dev.drop.protocol.ChunkHasher.toHex(manifest.transferId)
                                    recvPendingUris.clear()
                                    recvPendingUris.putAll(resumeStore.loadPendingUris(manifest.transferId))
                                    DropTransferService.updateProgress(
                                        appContext,
                                        "DROP Receiving",
                                        "Starting transfer from $peerName",
                                        0,
                                    )
                                    _uiState.update { it.copy(screen = DropScreen.TRANSFER_PROGRESS) }
                                }
                                approved
                            },
                            cancelFlag = cancelFlag,
                            onProgress = { prog ->
                                val pct = (prog.fraction * 100f).toInt()
                                DropTransferService.updateProgress(
                                    appContext,
                                    "Receiving ${prog.currentFileName}",
                                    "$pct% · ${dev.drop.app.ui.Formatters.formatSpeed(prog.speedBytesPerSec)}",
                                    pct,
                                )
                                _uiState.update {
                                    it.copy(screen = DropScreen.TRANSFER_PROGRESS, progress = prog)
                                }
                            },
                        )
                        DropTransferService.stop(appContext)
                        if (MultiLaneTransferCoordinator.isHeartbeat(result)) {
                            continue
                        }
                        if (result is TransferResult.Completed) {
                            receivedRepository.scanReceivedPaths(result.savedPaths)
                            refreshReceivedFiles()
                            setStatus("Received ${result.totalFiles} file(s) · Still connected & ready for more")
                        } else if (result is TransferResult.Cancelled) {
                            if (cancelFlag.get()) {
                                cleanupCancelledPendingUris(recvTransferIdBytes, recvPendingUris)
                            }
                            setStatus("Transfer cancelled: ${result.reason}")
                        }
                        _uiState.update {
                            it.copy(screen = DropScreen.TRANSFER_DONE, result = result, pendingConnection = null)
                        }
                    }
                }
            } catch (t: Throwable) {
                DropTransferService.stop(appContext)
                if (receiverSessionActive.get() && !cancelFlag.get()) {
                    _uiState.update {
                        it.copy(
                            screen = DropScreen.TRANSFER_DONE,
                            result = TransferResult.Failed(t.message ?: "Receive failed", t),
                            pendingConnection = null,
                        )
                    }
                }
            } finally {
                receiverSessionActive.set(false)
                runCatching { activeServer?.close() }
                activeServer = null
            }
        }
    }

    fun respondToApproval(accepted: Boolean) {
        approvalDeferred?.complete(accepted)
        approvalDeferred = null
    }

    private fun startSessionLivenessMonitor() {
        sessionMonitorJob?.cancel()
        sessionMonitorJob = viewModelScope.launch(Dispatchers.IO) {
            var misses = 0
            while (true) {
                kotlinx.coroutines.delay(4_000L)
                val peer = activeConnectedPeer ?: break
                val host = activeTargetHost ?: break
                if (isTransferring.get() || isConnecting.get()) {
                    misses = 0
                    continue
                }
                val alive = MultiLaneTransferCoordinator.pingPeer(
                    host = host,
                    port = peer.port,
                    connectTimeoutMs = 1_500,
                    baseSocketFactory = activeSocketFactory,
                )
                if (alive) {
                    misses = 0
                } else {
                    misses++
                    if (misses >= 2) {
                        activeConnectedPeer = null
                        activeTargetHost = null
                        activeSocketFactory = null
                        _uiState.update {
                            it.copy(isSessionConnected = false, connectedPeerName = null)
                        }
                        setStatus("Disconnected — ${peer.deviceName} is no longer reachable")
                        break
                    }
                }
            }
        }
    }

    fun cancelActiveTransfer() {
        cancelFlag.set(true)
        approvalDeferred?.complete(false)
        approvalDeferred = null
        // Give MultiLaneTransferCoordinator's cancelWatcher ~120ms to flush DropFrame.Cancel to peer
        viewModelScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(140L)
            if (_uiState.value.screen == DropScreen.TRANSFER_PROGRESS ||
                _uiState.value.screen == DropScreen.CONFIRM_CONNECTION
            ) {
                DropTransferService.stop(appContext)
                _uiState.update {
                    it.copy(
                        screen = DropScreen.TRANSFER_DONE,
                        result = TransferResult.Cancelled("Cancelled by user"),
                        pendingConnection = null,
                    )
                }
            }
        }
    }

    fun returnHome() {
        // If user opened Received Files from an active WebDrop session, return to WebDrop without stopping the server.
        if (_uiState.value.screen == DropScreen.RECEIVED_FILES && activeWebDrop != null) {
            _uiState.update { it.copy(screen = DropScreen.WEBDROP, errorBanner = null) }
            return
        }
        cancelFlag.set(true)
        approvalDeferred?.complete(false)
        approvalDeferred = null
        stopActiveWork()
        selectedById.clear()
        _uiState.update {
            it.copy(
                screen = DropScreen.HOME,
                pcMode = PcTransferMode.NONE,
                selectedItemIds = emptySet(),
                selectedFiles = emptyList(),
                pendingConnection = null,
                progress = null,
                result = null,
                liveStatus = "",
                statusAction = null,
                errorBanner = null,
            )
        }
        // Re-arm port 44589 so PC -> Android USB-C can send files anytime DROP is open on Home.
        ensurePcBackchannelListener()
    }

    /** FOR-03: Deletes uncommitted pending MediaStore entries and resume state on explicit user cancellation. */
    private fun cleanupCancelledPendingUris(transferId: ByteArray?, pendingUris: Map<Int, String>) {
        pendingUris.values.forEach { uriStr ->
            runCatching { appContext.contentResolver.delete(Uri.parse(uriStr), null, null) }
        }
        transferId?.let { runCatching { resumeStore.delete(it) } }
    }

    private fun stopActiveWork() {
        // FOR-06: Always stop any running WebDrop server when switching modes or clearing ViewModel.
        stopWebDropSession()
        isConnecting.set(false)
        receiverSessionActive.set(false)
        activeConnectedPeer = null
        activeTargetHost = null
        activeSocketFactory = null
        peerTrustPolicy.clearAll()
        discoveryCoordinator.stop()
        bleDiscovery.stopAll()
        wifiDirect5Ghz.stop()
        hotspotManager.stopAll()
        runCatching { activeServer?.close() }
        activeServer = null
        sessionMonitorJob?.cancel()
        sessionMonitorJob = null
        pcBackchannelJob?.cancel()
        pcBackchannelJob = null
        activeJob?.cancel()
        activeJob = null
        DropTransferService.stop(appContext)
        _uiState.update { it.copy(isSessionConnected = false, connectedPeerName = null) }
    }

    override fun onCleared() {
        stopActiveWork()
        super.onCleared()
    }
}
