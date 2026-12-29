package dev.drop.discovery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.net.wifi.WifiManager
import android.os.ParcelUuid
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline Bluetooth Low Energy (BLE) auto-discovery — zero pairing, zero internet.
 *
 * - Receiver advertises the DROP BLE Service UUID and exposes a tiny read-only GATT
 *   characteristic containing its `drop://v1?...` bootstrap URI (5 GHz Wi-Fi Direct / Hotspot
 *   SSID + Password + IP + Port + TLS fingerprint).
 * - Sender scans for the DROP Service UUID, reads the GATT characteristic in ~200ms, and
 *   surfaces the Receiver immediately for 1-tap automatic connection without needing QR scan.
 */
class BleAutoDiscovery(private val context: Context) {

    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var gattServer: BluetoothGattServer? = null

    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val seenAddresses = ConcurrentHashMap<String, Long>()

    @Volatile
    private var currentPayloadBytes: ByteArray = ByteArray(0)
    private val downgradeGuard = BandDowngradeGuard()

    fun isBluetoothEnabled(): Boolean {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        return mgr.adapter?.isEnabled == true
    }

    fun updateAdvertisedBootstrapUri(uri: String) {
        currentPayloadBytes = sanitizeForBleGatt(uri).toByteArray(StandardCharsets.UTF_8)
    }

    @SuppressLint("MissingPermission")
    fun startAdvertising(
        bootstrapUri: String,
        onDowngradeTo24GhzRequested: (() -> Unit)? = null,
        onStatus: (String) -> Unit,
    ): Boolean {
        stopAdvertising()
        if (!DropPermissions.hasBlePermissions(context)) {
            onStatus("Bluetooth permission not granted — QR & Wi-Fi discovery active")
            return false
        }
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter: BluetoothAdapter = btMgr.adapter ?: return false
        if (!adapter.isEnabled) {
            onStatus("Bluetooth is off — QR & Wi-Fi active (turn on Bluetooth for auto-discovery)")
            return false
        }
        val adv = adapter.bluetoothLeAdvertiser ?: run {
            onStatus("BLE advertising unsupported — QR & Wi-Fi discovery active")
            return false
        }

        currentPayloadBytes = sanitizeForBleGatt(bootstrapUri).toByteArray(StandardCharsets.UTF_8)

        val serverCallback = object : BluetoothGattServerCallback() {
            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (characteristic.uuid == CHAR_BOOTSTRAP_UUID) {
                    downgradeGuard.recordBootstrapRead(device.address.orEmpty())
                    val data = currentPayloadBytes
                    val slice = if (offset >= data.size) ByteArray(0) else data.copyOfRange(offset, data.size)
                    runCatching {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                    }
                } else {
                    runCatching {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (characteristic.uuid == CHAR_BAND_REQ_UUID && value?.firstOrNull() == BAND_REQ_24GHZ) {
                    val allowed = downgradeGuard.shouldAcceptDowngrade(device.address.orEmpty())
                    if (responseNeeded) {
                        val status = if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE
                        runCatching { gattServer?.sendResponse(device, requestId, status, 0, null) }
                    }
                    if (allowed) {
                        onDowngradeTo24GhzRequested?.invoke()
                    }
                } else if (responseNeeded) {
                    runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null) }
                }
            }
        }

        val server = runCatching { btMgr.openGattServer(context, serverCallback) }.getOrNull() ?: return false
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val char = BluetoothGattCharacteristic(
            CHAR_BOOTSTRAP_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val bandReqChar = BluetoothGattCharacteristic(
            CHAR_BAND_REQ_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        service.addCharacteristic(char)
        service.addCharacteristic(bandReqChar)
        server.addService(service)
        gattServer = server

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onStatus("BLE auto-discovery active · Receiver visible automatically")
            }

            override fun onStartFailure(errorCode: Int) {
                onStatus("BLE beacon busy (code $errorCode) — QR & Wi-Fi ready")
            }
        }
        advertiser = adv
        advertiseCallback = cb
        return runCatching {
            adv.startAdvertising(settings, data, cb)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun startScanning(
        onPeerFound: (DiscoveredPeer) -> Unit,
        onStatus: (String) -> Unit,
    ): Boolean {
        stopScanning()
        if (!DropPermissions.hasBlePermissions(context)) {
            onStatus("Bluetooth permission needed for auto-discovery (QR still works)")
            return false
        }
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter = btMgr.adapter ?: return false
        if (!adapter.isEnabled) {
            onStatus("Bluetooth off — scan QR or enable Bluetooth for auto-discovery")
            return false
        }
        val bleScanner = adapter.bluetoothLeScanner ?: return false
        seenAddresses.clear()

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val addr = device.address ?: return
                val now = System.currentTimeMillis()
                val prev = seenAddresses[addr]
                // Allow re-reading BLE credentials every 10s in case receiver restarted its 5 GHz group
                if (prev != null && now - prev < 10_000L) return
                seenAddresses[addr] = now
                readBootstrapFromGatt(device, onPeerFound)
            }

            override fun onScanFailed(errorCode: Int) {
                onStatus("BLE scan error (code $errorCode) — use QR or Wi-Fi")
            }
        }
        scanner = bleScanner
        scanCallback = cb
        return runCatching {
            bleScanner.startScan(listOf(filter), settings, cb)
            onStatus("Scanning nearby DROP devices via Bluetooth & Wi-Fi…")
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun readBootstrapFromGatt(
        device: BluetoothDevice,
        onPeerFound: (DiscoveredPeer) -> Unit,
    ) {
        val gattCb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    runCatching { gatt.requestMtu(247) }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    runCatching { gatt.close() }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                runCatching { gatt.discoverServices() }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val svc = gatt.getService(SERVICE_UUID)
                val ch = svc?.getCharacteristic(CHAR_BOOTSTRAP_UUID)
                if (ch != null) {
                    runCatching { gatt.readCharacteristic(ch) }
                } else {
                    runCatching { gatt.disconnect() }
                    runCatching { gatt.close() }
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val uri = characteristic.value?.toString(StandardCharsets.UTF_8).orEmpty()
                    val parsed = BootstrapPayload.parse(uri)
                    if (parsed != null) {
                        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        val supports5Ghz = runCatching { wm?.is5GHzBandSupported != false }.getOrDefault(true)
                        // If this sender is 2.4GHz-only and receiver is on 5GHz Direct, ask receiver to switch to 2.4GHz!
                        val bandChar = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHAR_BAND_REQ_UUID)
                        if (!supports5Ghz && parsed.hotspotSsid.startsWith("DIRECT-", ignoreCase = true) && bandChar != null) {
                            bandChar.value = byteArrayOf(BAND_REQ_24GHZ)
                            runCatching { gatt.writeCharacteristic(bandChar) }
                            seenAddresses.remove(device.address)
                            return
                        }
                        onPeerFound(parsed.toDiscoveredPeer(DiscoveryBackend.WIFI_DIRECT))
                    }
                }
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
        }
        runCatching { device.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE) }
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        downgradeGuard.reset()
        runCatching { advertiseCallback?.let { advertiser?.stopAdvertising(it) } }
        advertiseCallback = null
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        runCatching { scanCallback?.let { scanner?.stopScan(it) } }
        scanCallback = null
        scanner = null
        seenAddresses.clear()
    }

    fun stopAll() {
        stopAdvertising()
        stopScanning()
    }

    /**
     * FOR-10: Guards 2.4 GHz band-downgrade GATT writes against unauthenticated spam/DoS.
     * Requires the requesting BLE peer to have read CHAR_BOOTSTRAP_UUID in this session
     * and enforces a 30-second cooldown between downgrade triggers.
     */
    class BandDowngradeGuard(private val cooldownMs: Long = 30_000L) {
        private val bootstrapReadDevices = ConcurrentHashMap.newKeySet<String>()
        private val lastTriggerMs = java.util.concurrent.atomic.AtomicLong(0L)

        fun recordBootstrapRead(deviceAddress: String) {
            if (deviceAddress.isNotBlank()) bootstrapReadDevices.add(deviceAddress)
        }

        fun shouldAcceptDowngrade(deviceAddress: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            if (deviceAddress.isBlank() || !bootstrapReadDevices.contains(deviceAddress)) return false
            val prev = lastTriggerMs.get()
            if (prev > 0L && nowMs - prev < cooldownMs) return false
            return lastTriggerMs.compareAndSet(prev, nowMs)
        }

        fun reset() {
            bootstrapReadDevices.clear()
            lastTriggerMs.set(0L)
        }
    }

    companion object {
        /**
         * AUD-HIGH-04: Strips the Hotspot password (`&k=...`) before exposing bootstrap info over
         * an unauthenticated BLE GATT characteristic. Full credentials stay out-of-band in QR only.
         */
        fun sanitizeForBleGatt(uri: String): String {
            val qIdx = uri.indexOf('?')
            if (qIdx < 0) return uri
            val prefix = uri.substring(0, qIdx + 1)
            val filtered = uri.substring(qIdx + 1)
                .split('&')
                .filter { part ->
                    val key = part.substringBefore('=').lowercase()
                    key != "k" && part.isNotBlank()
                }
            return prefix + filtered.joinToString("&")
        }

        val SERVICE_UUID: UUID = UUID.fromString("d40b0001-7368-4172-656e-6f7764726f70")
        val CHAR_BOOTSTRAP_UUID: UUID = UUID.fromString("d40b0002-7368-4172-656e-6f7764726f70")
        val CHAR_BAND_REQ_UUID: UUID = UUID.fromString("d40b0003-7368-4172-656e-6f7764726f70")
        const val BAND_REQ_24GHZ: Byte = 0x02
    }
}
