package dev.drop.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class JoinedHotspot(
    val network: Network,
    val gatewayHost: String?,
)

/**
 * Zero-router offline hotspot manager:
 * - Receiver: calls [WifiManager.startLocalOnlyHotspot] (API 26+) to create a temporary offline
 *   Wi-Fi hotspot automatically with zero manual Settings steps.
 * - Sender (API 29+): calls [WifiNetworkSpecifier] + [ConnectivityManager.requestNetwork] to
 *   auto-join the receiver's temporary hotspot and bind sockets directly to that [Network].
 */
class LocalHotspotManager(private val context: Context) {

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @SuppressLint("MissingPermission")
    fun startReceiverHotspot(
        onStarted: (HotspotInfo) -> Unit,
        onFailed: (String) -> Unit,
    ) {
        stopHotspot()
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager == null) {
            onFailed("Wi-Fi service unavailable")
            return
        }
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        reservation = res
                        val (ssid, pass) = extractCredentials(res)
                        // Android 11+ assigns a randomized hotspot subnet ~150-600ms after onStarted()
                        Thread {
                            var host: String? = null
                            repeat(12) {
                                host = LocalNetworkUtil.findHotspotIpv4Address()
                                if (!host.isNullOrBlank()) return@repeat
                                runCatching { Thread.sleep(150) }
                            }
                            val resolvedHost = host ?: "192.168.43.1"
                            Handler(Looper.getMainLooper()).post {
                                onStarted(HotspotInfo(ssid = ssid, passphrase = pass, host = resolvedHost))
                            }
                        }.start()
                    }

                    override fun onStopped() {
                        reservation = null
                    }

                    override fun onFailed(reason: Int) {
                        val msg = when (reason) {
                            ERROR_NO_CHANNEL -> "No free Wi-Fi channel for hotspot"
                            ERROR_INCOMPATIBLE_MODE -> "Turn off existing tether/hotspot first"
                            ERROR_TETHERING_DISALLOWED -> "Hotspot disallowed by device policy"
                            else -> "Hotspot failed (code $reason)"
                        }
                        onFailed(msg)
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (se: SecurityException) {
            onFailed("Nearby Wi-Fi / Location permission required to start instant hotspot.")
        } catch (t: Throwable) {
            onFailed(t.message ?: "Failed to start instant hotspot")
        }
    }

    /**
     * Joins a temporary offline hotspot on Android 10+ (API 29+), binds the process to that
     * Wi-Fi [Network], and extracts the hotspot's real DHCP gateway IPv4 address from [LinkProperties].
     */
    fun joinHotspotBlocking(
        ssid: String,
        passphrase: String,
        timeoutMs: Long = 25_000L,
    ): JoinedHotspot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        releaseJoinedNetwork()

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .apply { if (passphrase.isNotBlank()) setWpa2Passphrase(passphrase) }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val latch = CountDownLatch(1)
        val result = AtomicReference<Network?>(null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                result.set(network)
                latch.countDown()
            }

            override fun onUnavailable() {
                latch.countDown()
            }
        }
        activeNetworkCallback = callback
        return try {
            cm.requestNetwork(request, callback)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val net = result.get() ?: return null
            runCatching { cm.bindProcessToNetwork(net) }

            // Extract the real hotspot gateway IPv4 (handles Android 11+ randomized subnets automatically)
            val linkProps = runCatching { cm.getLinkProperties(net) }.getOrNull()
            val gateway = linkProps?.routes
                ?.mapNotNull { it.gateway as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?.hostAddress
                ?: linkProps?.dhcpServerAddress?.let { (it as? Inet4Address)?.hostAddress }

            JoinedHotspot(network = net, gatewayHost = gateway)
        } catch (_: Throwable) {
            releaseJoinedNetwork()
            null
        }
    }

    fun stopHotspot() {
        runCatching { reservation?.close() }
        reservation = null
    }

    fun releaseJoinedNetwork() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.bindProcessToNetwork(null) }
        activeNetworkCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        activeNetworkCallback = null
    }

    fun stopAll() {
        stopHotspot()
        releaseJoinedNetwork()
    }

    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val softAp = res.softApConfiguration
            val ssid = softAp.ssid.orEmpty()
            val pass = softAp.passphrase.orEmpty()
            if (ssid.isNotBlank()) return ssid to pass
        }
        @Suppress("DEPRECATION")
        val legacy = res.wifiConfiguration
        @Suppress("DEPRECATION")
        return (legacy?.SSID.orEmpty()) to (legacy?.preSharedKey.orEmpty())
    }
}
