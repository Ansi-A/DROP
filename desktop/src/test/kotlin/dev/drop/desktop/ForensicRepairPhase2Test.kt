package dev.drop.desktop

import dev.drop.discovery.LocalNetworkUtil
import dev.drop.discovery.LocalNetworkUtil.NetworkInterfaceCandidate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Phase 2 Forensic Repair Regression Tests:
 * - FOR-01: Reachable IPv4 network interface selection (excluding Docker/VPN/VM/CGNAT/loopback/cellular)
 * - FOR-15: Multi-device ADB parsing and scoped -s <serial> tunnel command construction
 */
class ForensicRepairPhase2Test {

    @Test
    fun `FOR-01 - Excludes Docker, VPN, Tailscale, VM bridges, CGNAT, link-local, and cellular interfaces`() {
        val candidates = listOf(
            NetworkInterfaceCandidate("lo", "127.0.0.1", isUp = true, isLoopback = true),
            NetworkInterfaceCandidate("docker0", "172.17.0.1"),
            NetworkInterfaceCandidate("br-91ab42f01234", "172.22.0.1"),
            NetworkInterfaceCandidate("virbr0", "192.168.122.1"),
            NetworkInterfaceCandidate("veth8a3bc1", "10.244.0.5"),
            NetworkInterfaceCandidate("tailscale0", "100.88.12.34"),
            NetworkInterfaceCandidate("wg0", "10.200.0.2", isPointToPoint = true),
            NetworkInterfaceCandidate("utun3", "10.8.0.6"),
            NetworkInterfaceCandidate("vboxnet0", "192.168.56.1"),
            NetworkInterfaceCandidate("vmnet8", "192.168.145.1"),
            NetworkInterfaceCandidate("rmnet_data0", "10.45.22.11"),
            NetworkInterfaceCandidate("wlan0", "169.254.10.20"), // link-local must be ignored
            NetworkInterfaceCandidate("enp0s3", "192.168.1.50"),
            NetworkInterfaceCandidate("wlp3s0", "192.168.1.77"),
        )
        assertEquals("192.168.1.77", LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = false))
    }

    @Test
    fun `FOR-01 - Prefers Android hotspot interface when preferHotspot is true`() {
        val candidates = listOf(
            NetworkInterfaceCandidate("rmnet_data1", "10.12.34.56"),
            NetworkInterfaceCandidate("wlan0", "192.168.1.44"),
            NetworkInterfaceCandidate("swlan0", "192.168.137.1"),
        )
        assertEquals("192.168.137.1", LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = true))
    }

    @Test
    fun `FOR-01 - Returns null when only virtual, down, or unreachable interfaces exist`() {
        val candidates = listOf(
            NetworkInterfaceCandidate("docker0", "172.17.0.1"),
            NetworkInterfaceCandidate("tailscale0", "100.100.100.100"),
            NetworkInterfaceCandidate("wlp3s0", "192.168.1.77", isUp = false),
            NetworkInterfaceCandidate("eth0", "192.168.1.50", isVirtual = true),
        )
        assertNull(LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = false))
    }

    @Test
    fun `FOR-01 - Helper predicates classify private LAN, CGNAT, and virtual names accurately`() {
        assertTrue(LocalNetworkUtil.isExcludedInterfaceName("docker0"))
        assertTrue(LocalNetworkUtil.isExcludedInterfaceName("br-abcdef"))
        assertTrue(LocalNetworkUtil.isExcludedInterfaceName("vEthernet (WSL)"))
        assertTrue(LocalNetworkUtil.isExcludedInterfaceName("tailscale0"))
        assertFalse(LocalNetworkUtil.isExcludedInterfaceName("wlp3s0"))
        assertFalse(LocalNetworkUtil.isExcludedInterfaceName("en0"))
        assertTrue(LocalNetworkUtil.isPrivateLanIpv4("192.168.43.1"))
        assertTrue(LocalNetworkUtil.isPrivateLanIpv4("10.0.0.5"))
        assertTrue(LocalNetworkUtil.isPrivateLanIpv4("172.20.10.2"))
        assertFalse(LocalNetworkUtil.isPrivateLanIpv4("8.8.8.8"))
        assertTrue(LocalNetworkUtil.isCgnatIpv4("100.64.0.1"))
        assertTrue(LocalNetworkUtil.isCgnatIpv4("100.127.255.254"))
        assertFalse(LocalNetworkUtil.isCgnatIpv4("100.128.0.1"))
    }

    @Test
    fun `FOR-15 - UsbCBridge parses multiple devices and scopes forward, reverse, and remove commands to selected serial`() {
        val adbOutput = """
            List of devices attached
            R58RB4PD1DK            device usb:1-2 product:a52qnsxx model:SM_A525F device:a52q transport_id:1
            emulator-5554          device product:sdk_gphone64_x86_64 model:sdk_gphone64_x86_64 device:emu64x transport_id:2
            192.168.1.9:5555       offline transport_id:3
        """.trimIndent()
        val devices = UsbCBridge.parseAdbDevicesOutput(adbOutput)
        assertEquals(2, devices.size)
        assertEquals("R58RB4PD1DK", devices[0].serial)
        assertEquals("SM A525F", devices[0].model)
        assertEquals("emulator-5554", devices[1].serial)

        assertEquals(
            listOf("adb", "-s", "R58RB4PD1DK", "forward", "tcp:44591", "tcp:44589"),
            UsbCBridge.buildForwardCommand("adb", "R58RB4PD1DK"),
        )
        assertEquals(
            listOf("adb", "-s", "R58RB4PD1DK", "reverse", "tcp:44590", "tcp:44589"),
            UsbCBridge.buildReverseCommand("adb", "R58RB4PD1DK"),
        )
        assertEquals(
            listOf("adb", "-s", "R58RB4PD1DK", "forward", "--remove", "tcp:44591"),
            UsbCBridge.buildRemoveForwardCommand("adb", "R58RB4PD1DK"),
        )
        assertEquals(
            listOf("adb", "-s", "R58RB4PD1DK", "reverse", "--remove", "tcp:44590"),
            UsbCBridge.buildRemoveReverseCommand("adb", "R58RB4PD1DK"),
        )
    }
}
