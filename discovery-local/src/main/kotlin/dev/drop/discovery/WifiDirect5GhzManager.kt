package dev.drop.discovery

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 5 GHz Wi-Fi Direct Group Owner / Client manager (API 29+ explicit 5 GHz band selection).
 *
 * Advantages over 2.4 GHz Local-Only Hotspot:
 * - Explicitly requests [WifiP2pConfig.GROUP_OWNER_BAND_5GHZ] (433–866 Mbps -> 45–80 MB/s).
 * - Deterministic Group Owner IP (192.168.49.1) without Android 11+ random subnet delays.
 * - Joins directly via [WifiP2pConfig] networkName + passphrase without Settings navigation.
 */
class WifiDirect5GhzManager(private val context: Context) {

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var activeReceiver: BroadcastReceiver? = null

    @SuppressLint("MissingPermission")
    fun create5GhzGroup(
        prefer5Ghz: Boolean = true,
        onStatus: (String) -> Unit,
        onStarted: (HotspotInfo) -> Unit,
        onFailed: (String) -> Unit,
    ) {
        stop()
        val mgr = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            onFailed("Wi-Fi Direct unsupported on this device")
            return
        }
        val ch = mgr.initialize(context.applicationContext, Looper.getMainLooper(), null)
        if (ch == null) {
            onFailed("Wi-Fi Direct channel initialization failed")
            return
        }
        manager = mgr
        channel = ch

        val suffix = randomAlphaNum(4)
        val ssid = "DIRECT-DP-$suffix"
        val pass = randomAlphaNum(10)

        onStatus(if (prefer5Ghz) "Starting 5 GHz Wi-Fi Direct group…" else "Switching to 2.4 GHz Wi-Fi Direct for peer compatibility…")

        // Clear any stale group before creating a fresh group (brief settle avoids BUSY=2 on Samsung/Xiaomi)
        mgr.removeGroup(
            ch,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Handler(Looper.getMainLooper()).postDelayed(
                        { startGroupWithBand(mgr, ch, ssid, pass, prefer5Ghz = prefer5Ghz, busyRetried = false, onStatus, onStarted, onFailed) },
                        250L,
                    )
                }

                override fun onFailure(reason: Int) {
                    startGroupWithBand(mgr, ch, ssid, pass, prefer5Ghz = prefer5Ghz, busyRetried = false, onStatus, onStarted, onFailed)
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private fun startGroupWithBand(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        ssid: String,
        pass: String,
        prefer5Ghz: Boolean,
        busyRetried: Boolean,
        onStatus: (String) -> Unit,
        onStarted: (HotspotInfo) -> Unit,
        onFailed: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val band = if (prefer5Ghz) {
                WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
            } else {
                WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
            }
            val config = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(pass)
                    .setGroupOperatingBand(band)
                    .build()
            }.getOrElse {
                onFailed("Unable to build Wi-Fi Direct config: ${it.message}")
                return
            }

            mgr.createGroup(
                ch,
                config,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        val bandLabel = if (prefer5Ghz) "5 GHz" else "2.4 GHz"
                        onStatus("$bandLabel Wi-Fi Direct started — resolving group IP…")
                        resolveCreatedGroupInfo(mgr, ch, ssid, pass, attempt = 0, onStarted)
                    }

                    override fun onFailure(reason: Int) {
                        if (reason == WifiP2pManager.BUSY && !busyRetried) {
                            onStatus("Wi-Fi Direct radio busy — retrying in 0.5s…")
                            Handler(Looper.getMainLooper()).postDelayed(
                                { startGroupWithBand(mgr, ch, ssid, pass, prefer5Ghz, busyRetried = true, onStatus, onStarted, onFailed) },
                                500L,
                            )
                        } else if (prefer5Ghz) {
                            onStatus("5 GHz Wi-Fi Direct unavailable (code $reason) — retrying 2.4 GHz P2P…")
                            startGroupWithBand(mgr, ch, ssid, pass, prefer5Ghz = false, busyRetried = false, onStatus, onStarted, onFailed)
                        } else {
                            onFailed("Wi-Fi Direct createGroup failed (code $reason)")
                        }
                    }
                },
            )
        } else {
            mgr.createGroup(
                ch,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        resolveCreatedGroupInfo(mgr, ch, "", "", attempt = 0, onStarted)
                    }

                    override fun onFailure(reason: Int) {
                        onFailed("Wi-Fi Direct createGroup failed (code $reason)")
                    }
                },
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveCreatedGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        fallbackSsid: String,
        fallbackPass: String,
        attempt: Int,
        onStarted: (HotspotInfo) -> Unit,
    ) {
        Handler(Looper.getMainLooper()).postDelayed({
            mgr.requestGroupInfo(ch) { group ->
                val actualSsid = group?.networkName?.takeIf { it.isNotBlank() } ?: fallbackSsid
                val actualPass = group?.passphrase?.takeIf { it.isNotBlank() } ?: fallbackPass
                val freqMhz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    group?.frequency ?: 0
                } else {
                    0
                }
                mgr.requestConnectionInfo(ch) { info ->
                    val goIp = info?.groupOwnerAddress?.hostAddress
                        ?: LocalNetworkUtil.findHotspotIpv4Address()
                    if (goIp.isNullOrBlank() && attempt < 4) {
                        resolveCreatedGroupInfo(mgr, ch, actualSsid, actualPass, attempt + 1, onStarted)
                    } else {
                        onStarted(
                            HotspotInfo(
                                ssid = actualSsid,
                                passphrase = actualPass,
                                host = goIp ?: "192.168.49.1",
                                is5GhzDirect = freqMhz >= 4900 || freqMhz == 0,
                                frequencyMhz = freqMhz,
                            ),
                        )
                    }
                }
            }
        }, 300L)
    }

    /**
     * Sender-side automatic Wi-Fi Direct join using known [ssid] + [passphrase] (API 29+).
     * Returns the Group Owner IPv4 address (usually 192.168.49.1) on success, or null on timeout/failure.
     */
    @SuppressLint("MissingPermission")
    fun joinGroupBlocking(
        ssid: String,
        passphrase: String,
        timeoutMs: Long = 12_000L,
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (!ssid.startsWith("DIRECT-", ignoreCase = true) || passphrase.length < 8) return null

        stop()
        val mgr = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return null
        val ch = mgr.initialize(context.applicationContext, Looper.getMainLooper(), null) ?: return null
        manager = mgr
        channel = ch

        val config = runCatching {
            WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .build()
        }.getOrNull() ?: return null

        val latch = CountDownLatch(1)
        val ownerIp = AtomicReference<String?>(null)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                    mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                        if (info?.groupFormed == true) {
                            val ip = info.groupOwnerAddress?.hostAddress
                            if (!ip.isNullOrBlank()) {
                                ownerIp.set(ip)
                                latch.countDown()
                            }
                        }
                    }
                }
            }
        }
        activeReceiver = receiver
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.applicationContext.registerReceiver(receiver, filter)
        }

        val initiated = CountDownLatch(1)
        var connectOk = false
        mgr.connect(
            ch,
            config,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    connectOk = true
                    initiated.countDown()
                }

                override fun onFailure(reason: Int) {
                    initiated.countDown()
                }
            },
        )
        initiated.await(4, TimeUnit.SECONDS)
        if (!connectOk) {
            unregisterReceiverSafe()
            return null
        }

        // Wait for groupFormed broadcast or poll requestConnectionInfo
        val deadline = System.currentTimeMillis() + timeoutMs
        while (ownerIp.get() == null && System.currentTimeMillis() < deadline) {
            if (latch.await(600, TimeUnit.MILLISECONDS)) break
            mgr.requestConnectionInfo(ch) { info ->
                if (info?.groupFormed == true) {
                    info.groupOwnerAddress?.hostAddress?.let {
                        ownerIp.set(it)
                        latch.countDown()
                    }
                }
            }
        }
        unregisterReceiverSafe()
        return ownerIp.get()
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        unregisterReceiverSafe()
        val mgr = manager
        val ch = channel
        if (mgr != null && ch != null) {
            runCatching { mgr.cancelConnect(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
        }
        manager = null
        channel = null
    }

    private fun unregisterReceiverSafe() {
        activeReceiver?.let { r -> runCatching { context.applicationContext.unregisterReceiver(r) } }
        activeReceiver = null
    }

    private fun randomAlphaNum(len: Int): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        val rng = SecureRandom()
        return CharArray(len) { chars[rng.nextInt(chars.length)] }.concatToString()
    }
}
