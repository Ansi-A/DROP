package dev.drop.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Phase 5 Forensic Repair Regression Tests:
 * - FOR-11: Locale-independent Windows netsh parsing & dynamic macOS Wi-Fi interface detection
 */
class ForensicRepairPhase5Test {

    @Test
    fun `FOR-11 - Parses localized non-English Windows netsh wlan output accurately`() {
        val germanNetsh = """
            Es ist 1 Schnittstelle auf dem System vorhanden:

                Name                   : WLAN
                Beschreibung           : Intel(R) Wi-Fi 6 AX201 160MHz
                Status                 : Verbunden
                SSID                   : Galaxy-A52-5G
                BSSID                  : aa:bb:cc:dd:ee:ff
                Funktyp                : 802.11ax
                Empfangsrate (MBit/s)  : 866.7
                Übertragungsrate (Mbps): 866.7
        """.trimIndent()
        val (ssid, band, rate) = DesktopNetworkInspector.parseWindowsWlanOutput(germanNetsh)
        assertEquals("Galaxy-A52-5G", ssid)
        assertEquals("5 GHz", band)
        assertEquals(866, rate)
    }

    @Test
    fun `FOR-11 - Parses macOS networksetup hardware ports dynamically when Wi-Fi is not en0`() {
        val macPorts = """
            Hardware Port: Thunderbolt Ethernet
            Device: en0
            Ethernet Address: 00:11:22:33:44:55

            Hardware Port: Wi-Fi
            Device: en2
            Ethernet Address: aa:bb:cc:dd:ee:ff
        """.trimIndent()
        assertEquals("en2", DesktopNetworkInspector.parseMacWifiDevice(macPorts))
        assertNull(DesktopNetworkInspector.parseMacWifiDevice("Hardware Port: Ethernet\nDevice: en0"))
    }
}
