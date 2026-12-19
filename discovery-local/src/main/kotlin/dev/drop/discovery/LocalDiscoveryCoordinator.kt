package dev.drop.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.charset.StandardCharsets

/**
 * Coordinates local peer discovery & advertising with deterministic hardware fallback:
 *   1. Wi-Fi Aware (feature-checked, API 29+ data path)
 *   2. Wi-Fi Direct (feature-checked P2P fallback)
 *   3. Local LAN NSD (`_drop._tcp.`)
 *   4. QR / Direct IP out-of-band bootstrap (always generated alongside radio discovery)
 */
class LocalDiscoveryCoordinator(
    private val context: Context,
) {
    private val _state = MutableStateFlow(DiscoveryState())
    val state: StateFlow<DiscoveryState> = _state.asStateFlow()

    private var nsdManager: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null

    private var awareSession: WifiAwareSession? = null
    private var awarePublish: PublishDiscoverySession? = null
    private var awareSubscribe: SubscribeDiscoverySession? = null

    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null

    fun probeCapabilities(): DeviceCapabilities {
        val pm = context.packageManager
        val hasAwareFeature = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        val awareMgr = if (hasAwareFeature) {
            context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        } else {
            null
        }
        val awareAvailable = awareMgr?.isAvailable == true
        val hasDirectFeature = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        val hasPerm = DropPermissions.hasDiscoveryPermissions(context)
        val ip = LocalNetworkUtil.findLocalIpv4Address()

        return DeviceCapabilities(
            sdkInt = Build.VERSION.SDK_INT,
            hasWifiAwareFeature = hasAwareFeature,
            isWifiAwareAvailable = awareAvailable,
            hasWifiDirectFeature = hasDirectFeature,
            hasDiscoveryPermission = hasPerm,
            localIpv4Address = ip,
        )
    }

    /**
     * Receiver mode: prepares advertising state. Never publishes 127.0.0.1 — waits for a real
     * 5 GHz Direct / Hotspot IP (via [attachHotspot]) or real LAN IP before exposing a QR/BLE URI.
     */
    fun startAdvertising(deviceName: String, port: Int, fingerprintHex: String, enableLanNsd: Boolean = false) {
        stop()
        val caps = probeCapabilities()
        val resolution = DiscoveryPolicy.resolve(caps)
        val realLanHost = caps.localIpv4Address?.takeIf { it != "127.0.0.1" }
        val fpPrefix = fingerprintHex.take(16).lowercase()
        val bootstrap = if (enableLanNsd && realLanHost != null) {
            BootstrapPayload(
                host = realLanHost,
                port = port,
                deviceName = deviceName,
                fingerprintPrefix = fpPrefix,
            ).toUriString()
        } else {
            null
        }

        _state.value = DiscoveryState(
            isActive = true,
            activeBackend = if (enableLanNsd) DiscoveryBackend.LAN_NSD else DiscoveryBackend.WIFI_DIRECT,
            fallbackChain = resolution.chain,
            fallbackReason = if (enableLanNsd) "LAN fallback active" else "Starting Direct 5 GHz / Hotspot…",
            bootstrapUri = bootstrap,
            localHost = realLanHost,
            localPort = port,
        )

        if (enableLanNsd && DiscoveryBackend.LAN_NSD in resolution.chain) {
            startNsdRegister(deviceName, port, fpPrefix)
        }
    }

    /**
     * Sender mode: scans for nearby DROP receivers (preferring BLE + Direct Hotspot/P2P over slow LAN).
     */
    fun startScanning(enableLanNsd: Boolean = false) {
        stop()
        val caps = probeCapabilities()
        val resolution = DiscoveryPolicy.resolve(caps)

        _state.value = DiscoveryState(
            isActive = true,
            activeBackend = DiscoveryBackend.WIFI_DIRECT,
            fallbackChain = resolution.chain,
            fallbackReason = "",
            localHost = caps.localIpv4Address,
        )

        if (enableLanNsd && DiscoveryBackend.LAN_NSD in resolution.chain) {
            startNsdDiscovery()
        }
    }

    fun addDiscoveredPeer(peer: DiscoveredPeer) {
        upsertPeer(peer)
    }

    fun parseBootstrapPeer(rawInput: String): DiscoveredPeer? =
        BootstrapPayload.parse(rawInput)?.toDiscoveredPeer(DiscoveryBackend.QR_BOOTSTRAP)

    /**
     * Updates receiver advertisement state when an offline Local-Only Hotspot is started,
     * embedding SSID + passphrase into the live QR / bootstrap URI for 1-tap sender join.
     */
    fun attachHotspot(deviceName: String, port: Int, fingerprintHex: String, hotspot: HotspotInfo) {
        val fpPrefix = fingerprintHex.take(16).lowercase()
        val uri = BootstrapPayload(
            host = hotspot.host,
            port = port,
            deviceName = deviceName,
            fingerprintPrefix = fpPrefix,
            hotspotSsid = hotspot.ssid,
            hotspotPassword = hotspot.passphrase,
        ).toUriString()
        _state.update { current ->
            current.copy(
                activeBackend = DiscoveryBackend.WIFI_DIRECT,
                fallbackReason = "Instant Offline Hotspot active (${hotspot.ssid})",
                bootstrapUri = uri,
                localHost = hotspot.host,
                localPort = port,
                hotspot = hotspot,
            )
        }
    }

    fun stop() {
        runCatching { regListener?.let { nsdManager?.unregisterService(it) } }
        runCatching { discListener?.let { nsdManager?.stopServiceDiscovery(it) } }
        regListener = null
        discListener = null

        runCatching { awarePublish?.close() }
        runCatching { awareSubscribe?.close() }
        runCatching { awareSession?.close() }
        awarePublish = null
        awareSubscribe = null
        awareSession = null

        runCatching {
            p2pChannel?.let { ch -> p2pManager?.stopPeerDiscovery(ch, null) }
        }
        p2pChannel = null
        p2pManager = null

        _state.update { it.copy(isActive = false) }
    }

    private fun upsertPeer(peer: DiscoveredPeer) {
        _state.update { current ->
            val filtered = current.peers.filterNot { existing ->
                existing.id == peer.id ||
                    (existing.deviceName.equals(peer.deviceName, ignoreCase = true) && peer.hotspotSsid.isNotBlank())
            }
            // Prefer 5 GHz Direct / Hotspot peers at the top of the list
            val sorted = (filtered + peer).sortedByDescending { it.hotspotSsid.isNotBlank() }
            current.copy(peers = sorted)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiAwarePublish(deviceName: String, host: String, port: Int, fpPrefix: String) {
        val mgr = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager ?: return
        if (!mgr.isAvailable) return
        val payload = BootstrapPayload(host, port, deviceName, fpPrefix).toUriString()
            .toByteArray(StandardCharsets.UTF_8)

        runCatching {
            mgr.attach(
                object : AttachCallback() {
                    override fun onAttached(session: WifiAwareSession) {
                        awareSession = session
                        val config = PublishConfig.Builder()
                            .setServiceName(AWARE_SERVICE_NAME)
                            .setServiceSpecificInfo(payload)
                            .build()
                        session.publish(
                            config,
                            object : DiscoverySessionCallback() {
                                override fun onPublishStarted(session: PublishDiscoverySession) {
                                    awarePublish = session
                                }
                            },
                            null,
                        )
                    }

                    override fun onAttachFailed() {
                        fallbackFromAware("Wi-Fi Aware attach failed")
                    }
                },
                null,
            )
        }.onFailure { fallbackFromAware("Wi-Fi Aware unavailable: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiAwareSubscribe() {
        val mgr = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager ?: return
        if (!mgr.isAvailable) return
        runCatching {
            mgr.attach(
                object : AttachCallback() {
                    override fun onAttached(session: WifiAwareSession) {
                        awareSession = session
                        val config = SubscribeConfig.Builder()
                            .setServiceName(AWARE_SERVICE_NAME)
                            .build()
                        session.subscribe(
                            config,
                            object : DiscoverySessionCallback() {
                                override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                                    awareSubscribe = session
                                }

                                override fun onServiceDiscovered(
                                    peerHandle: PeerHandle,
                                    serviceSpecificInfo: ByteArray?,
                                    matchFilter: MutableList<ByteArray>?,
                                ) {
                                    val raw = serviceSpecificInfo?.toString(StandardCharsets.UTF_8) ?: return
                                    val peer = BootstrapPayload.parse(raw)
                                        ?.toDiscoveredPeer(DiscoveryBackend.WIFI_AWARE)
                                        ?: return
                                    upsertPeer(peer)
                                }
                            },
                            null,
                        )
                    }

                    override fun onAttachFailed() {
                        fallbackFromAware("Wi-Fi Aware attach failed")
                    }
                },
                null,
            )
        }.onFailure { fallbackFromAware("Wi-Fi Aware unavailable: ${it.message}") }
    }

    private fun fallbackFromAware(reason: String) {
        _state.update { current ->
            val next = current.fallbackChain.firstOrNull { it != DiscoveryBackend.WIFI_AWARE }
                ?: DiscoveryBackend.QR_BOOTSTRAP
            current.copy(activeBackend = next, fallbackReason = reason)
        }
        if (_state.value.activeBackend == DiscoveryBackend.WIFI_DIRECT) {
            startWifiDirectDiscovery()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiDirectDiscovery() {
        val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        p2pManager = mgr
        val channel = mgr.initialize(context, context.mainLooper, null) ?: return
        p2pChannel = channel
        runCatching {
            mgr.discoverPeers(
                channel,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mgr.requestConnectionInfo(channel) { info ->
                            val ownerHost = info?.groupOwnerAddress?.hostAddress
                            if (info?.groupFormed == true && !ownerHost.isNullOrBlank()) {
                                upsertPeer(
                                    DiscoveredPeer(
                                        id = "p2p:$ownerHost",
                                        deviceName = "Wi-Fi Direct Peer ($ownerHost)",
                                        host = ownerHost,
                                        port = DEFAULT_DIRECT_PORT,
                                        backend = DiscoveryBackend.WIFI_DIRECT,
                                    ),
                                )
                            }
                        }
                    }

                    override fun onFailure(reasonCode: Int) {
                        _state.update { current ->
                            val next = current.fallbackChain.firstOrNull {
                                it == DiscoveryBackend.LAN_NSD || it == DiscoveryBackend.QR_BOOTSTRAP
                            } ?: DiscoveryBackend.QR_BOOTSTRAP
                            current.copy(
                                activeBackend = next,
                                fallbackReason = "Wi-Fi Direct busy/error ($reasonCode); using ${next.label}",
                            )
                        }
                    }
                },
            )
        }
    }

    private fun startNsdRegister(deviceName: String, port: Int, fpPrefix: String) {
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        val info = NsdServiceInfo().apply {
            serviceName = "DROP-${deviceName.take(20)}"
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
            setAttribute("n", deviceName.take(32))
            setAttribute("fp", fpPrefix)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        regListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun startNsdDiscovery() {
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = mgr
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType != NSD_SERVICE_TYPE &&
                    !serviceInfo.serviceType.startsWith(NSD_SERVICE_TYPE.trimEnd('.'))
                ) {
                    return
                }
                @Suppress("DEPRECATION")
                runCatching {
                    mgr.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = resolved.host?.hostAddress ?: return
                                val port = resolved.port
                                if (port !in 1..65535) return
                                val nameAttr = resolved.attributes["n"]?.toString(StandardCharsets.UTF_8)
                                val fpAttr = resolved.attributes["fp"]?.toString(StandardCharsets.UTF_8).orEmpty()
                                upsertPeer(
                                    DiscoveredPeer(
                                        id = "$host:$port",
                                        deviceName = nameAttr?.ifBlank { resolved.serviceName } ?: resolved.serviceName,
                                        host = host,
                                        port = port,
                                        backend = DiscoveryBackend.LAN_NSD,
                                        fingerprintPrefix = fpAttr,
                                    ),
                                )
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discListener = listener
        runCatching { mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    companion object {
        const val NSD_SERVICE_TYPE = "_drop._tcp."
        const val AWARE_SERVICE_NAME = "dev.drop.v1"
        const val DEFAULT_DIRECT_PORT = 44589
    }
}
