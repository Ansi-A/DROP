package dev.drop.discovery

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiscoveryLocalTest {

    @Test
    fun `policy selects Wi-Fi Aware first when supported on API 29+ and falls back deterministically`() {
        val fullCaps = DeviceCapabilities(
            sdkInt = 34,
            hasWifiAwareFeature = true,
            isWifiAwareAvailable = true,
            hasWifiDirectFeature = true,
            hasDiscoveryPermission = true,
            localIpv4Address = "192.168.1.25",
        )
        val fullRes = DiscoveryPolicy.resolve(fullCaps)
        assertEquals(DiscoveryBackend.WIFI_AWARE, fullRes.primary)
        assertEquals(
            listOf(
                DiscoveryBackend.WIFI_AWARE,
                DiscoveryBackend.WIFI_DIRECT,
                DiscoveryBackend.LAN_NSD,
                DiscoveryBackend.QR_BOOTSTRAP,
            ),
            fullRes.chain,
        )
        assertEquals("", fullRes.fallbackReason)

        // API 28 with Wi-Fi Aware falls back to Wi-Fi Direct (data-path requires API 29+)
        val api28 = fullCaps.copy(sdkInt = 28)
        assertEquals(DiscoveryBackend.WIFI_DIRECT, DiscoveryPolicy.resolve(api28).primary)

        // No Aware & no Direct permission falls back to LAN NSD -> QR
        val lanOnly = fullCaps.copy(
            hasWifiAwareFeature = false,
            hasDiscoveryPermission = false,
        )
        assertEquals(
            listOf(DiscoveryBackend.LAN_NSD, DiscoveryBackend.QR_BOOTSTRAP),
            DiscoveryPolicy.resolve(lanOnly).chain,
        )

        // No radio & no IP falls back cleanly to QR bootstrap
        val qrOnly = lanOnly.copy(localIpv4Address = null)
        assertEquals(listOf(DiscoveryBackend.QR_BOOTSTRAP), DiscoveryPolicy.resolve(qrOnly).chain)
    }

    @Test
    fun `bootstrap payload round-trips URI, parses direct host port, and rejects invalid inputs`() {
        val payload = BootstrapPayload(
            host = "192.168.1.42",
            port = 49152,
            deviceName = "Pixel 8 Pro",
            fingerprintPrefix = "0123456789abcdef",
        )
        val uri = payload.toUriString()
        assertTrue(uri.startsWith("drop://v1?"))
        assertEquals(payload, BootstrapPayload.parse(uri))

        val manual = BootstrapPayload.parse("10.0.0.5:44589")
        assertNotNull(manual)
        assertEquals("10.0.0.5", manual!!.host)
        assertEquals(44589, manual.port)

        assertNull(BootstrapPayload.parse(""))
        assertNull(BootstrapPayload.parse("drop://v1?h=1.2.3.4&p=99999"))
        assertNull(BootstrapPayload.parse("drop://v1?h=1.2.3.4&p=443&fp=not-hex!"))
    }

    @Test
    fun `QR matrix encoder produces valid square matrix with finder patterns including hotspot credentials`() {
        val payload = BootstrapPayload(
            host = "192.168.43.1",
            port = 44589,
            deviceName = "DROP-Phone",
            fingerprintPrefix = "deadbeefcafebabe",
            hotspotSsid = "AndroidShare_9421",
            hotspotPassword = "PassWord9876",
        )
        val uri = payload.toUriString()
        assertEquals(payload, BootstrapPayload.parse(uri))

        val matrix = QrMatrixEncoder.encode(uri)
        assertTrue(matrix.size >= 37)
        assertEquals(matrix.size * matrix.size, matrix.modules.size)
        // Top-left finder pattern center (3,3) and border (0,0) must be dark, inner ring (1,1) light
        assertTrue(matrix.get(0, 0))
        assertTrue(matrix.get(3, 3))
        assertTrue(!matrix.get(1, 1))
        // Top-right and bottom-left finder centers must be dark
        assertTrue(matrix.get(matrix.size - 4, 3))
        assertTrue(matrix.get(3, matrix.size - 4))
    }

    @Test
    fun `AUD-HIGH-04 BLE GATT sanitizer strips hotspot password while preserving host, port, fp, and ssid`() {
        val full = "drop://v1?h=192.168.49.1&p=44589&n=GalaxyA52&fp=0123456789abcdef&w=DIRECT-XY-DROP&k=SuperSecret123"
        val sanitized = BleAutoDiscovery.sanitizeForBleGatt(full)
        assertTrue(!sanitized.contains("SuperSecret123"), "Hotspot password must not appear in BLE payload")
        assertTrue(!sanitized.contains("&k="), "k= parameter must be removed")
        val parsed = BootstrapPayload.parse(sanitized)
        assertNotNull(parsed)
        assertEquals("192.168.49.1", parsed!!.host)
        assertEquals(44589, parsed.port)
        assertEquals("0123456789abcdef", parsed.fingerprintPrefix)
        assertEquals("DIRECT-XY-DROP", parsed.hotspotSsid)
        assertEquals("", parsed.hotspotPassword)
    }

    @Test
    fun `FOR-10 BLE BandDowngradeGuard rejects blind unauthenticated writes and enforces 30s rate limit`() {
        val guard = BleAutoDiscovery.BandDowngradeGuard(cooldownMs = 30_000L)
        // Blind write from unknown scanner without reading bootstrap characteristic -> REJECTED
        assertTrue(!guard.shouldAcceptDowngrade("AA:BB:CC:DD:EE:01", nowMs = 1_000L))
        // After legitimate bootstrap read -> ACCEPTED once
        guard.recordBootstrapRead("AA:BB:CC:DD:EE:01")
        assertTrue(guard.shouldAcceptDowngrade("AA:BB:CC:DD:EE:01", nowMs = 2_000L))
        // Immediate repeat spam within cooldown -> REJECTED
        assertTrue(!guard.shouldAcceptDowngrade("AA:BB:CC:DD:EE:01", nowMs = 10_000L))
        // After cooldown elapses -> ACCEPTED
        assertTrue(guard.shouldAcceptDowngrade("AA:BB:CC:DD:EE:01", nowMs = 35_000L))
        // Reset clears session state
        guard.reset()
        assertTrue(!guard.shouldAcceptDowngrade("AA:BB:CC:DD:EE:01", nowMs = 70_000L))
    }
}
