package dev.drop.desktop

import dev.drop.app.transfer.DropErrorTranslator
import dev.drop.app.transfer.TransferResult
import dev.drop.discovery.QrMatrixEncoder
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FileDialog
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * DROP Desktop (Windows · Linux · macOS)
 * Minimalist, effortless monochrome black & white UI:
 * - Zero manual IP forms — just scan once (or plug USB-C) for a live 2-way Phone <-> PC session
 * - Live Network / Hotspot Banner telling you which network is active and guiding to Phone Hotspot for max speed
 * - Drag & drop (or click) anywhere in the Connected Session to send to Phone, while receiving live in the background
 */
fun main() {
    System.setProperty("awt.useSystemAAFontSettings", "on")
    System.setProperty("swing.aatext", "true")
    SwingUtilities.invokeLater {
        DropDesktopFrame().isVisible = true
    }
}

private val BG_BLACK = Color(0x000000)
private val SURFACE = Color(0x0E0E0E)
private val SURFACE_HI = Color(0x161616)
private val BORDER_COL = Color(0x2E2E2E)
private val FG_WHITE = Color(0xFFFFFF)
private val FG_MUTED = Color(0x9E9E9E)

private class DropDesktopFrame : JFrame("DROP") {

    private val controller = DesktopTransferController()
    private val cardLayout = CardLayout()
    private val cardHost = JPanel(cardLayout).apply { background = BG_BLACK }

    private val statusLabel = JLabel("Ready · Offline · 4L TLS 1.3 · Zero Tracking").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
    }

    // Live Network / Hotspot Banner
    private val netHeadlineLabel = JLabel("Checking Wi-Fi / Hotspot…").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 12)
    }
    private val netAdviceLabel = JLabel(
        "<html><body style='width:310px;color:#9E9E9E;font-family:monospace;font-size:10px'>" +
            "Connect PC to your phone's Mobile Hotspot (5 GHz if available) — or use USB-C cable for max speed." +
            "</body></html>",
    )

    // 5 Separate Vertical Sidebar Mode Buttons
    private lateinit var wirelessTabBtn: JButton
    private lateinit var usbTabBtn: JButton
    private lateinit var pcTabBtn: JButton
    private lateinit var webDropTabBtn: JButton
    private lateinit var turboTabBtn: JButton
    private val webDropLogModel = DefaultListModel<String>()
    private val turboUsbCapLabel = JLabel("OFFLINE · 0 MB/s").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.BOLD, 14)
    }
    private val turboWifiCapLabel = JLabel("OFFLINE · 0 MB/s").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.BOLD, 14)
    }
    private val turboCombinedCapLabel = JLabel("~0 MB/s COMBINED").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 18)
        alignmentX = CENTER_ALIGNMENT
    }
    private val turboRingPanel = TurboRingSwingPanel()

    private var lastEndpointHost: String = "127.0.0.1"
    private var lastEndpointPort: Int = 0
    private var lastFingerprintPrefix: String = ""
    private val lanRadar = DesktopLanRadar(
        localDeviceName = controller.deviceName,
        localTcpPortProvider = { lastEndpointPort },
        localFingerprintPrefixProvider = { lastFingerprintPrefix },
        onPeersChanged = { peers ->
            SwingUtilities.invokeLater {
                if (::connectPcBtn.isInitialized) {
                    connectPcBtn.text = if (peers.isEmpty()) "CONNECT TO ANOTHER PC" else "CONNECT TO PC (${peers.size} FOUND)"
                }
            }
        },
    )
    private lateinit var connectPcBtn: JButton
    private var activeWebDrop: dev.drop.app.transfer.WebDropServer? = null
    private var refreshWebDropEndpoint: ((host: String, isOffline: Boolean) -> Unit)? = null
    private val qrPanel = QrSwingPanel()
    private lateinit var wifiOfflineGatePanel: JPanel
    private val recvEndpointLabel = JLabel("Starting TLS 1.3…").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        horizontalAlignment = SwingConstants.CENTER
    }
    private val pcLocalIpLabel = JLabel("Detecting local IP…").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 13)
    }
    private val autoAcceptCheck = JCheckBox("Auto-Accept incoming").apply {
        background = SURFACE
        foreground = FG_WHITE
        font = Font(Font.SANS_SERIF, Font.BOLD, 11)
        isFocusPainted = false
        alignmentX = LEFT_ALIGNMENT
        toolTipText = "Automatically accept incoming files without a confirmation popup"
    }
    private val extremeTurboCheck = JCheckBox("Extreme Turbo (USB+5G)").apply {
        background = SURFACE
        foreground = FG_WHITE
        font = Font(Font.SANS_SERIF, Font.BOLD, 11)
        isFocusPainted = false
        alignmentX = LEFT_ALIGNMENT
        toolTipText = "Bond USB-C and 5 GHz Wi-Fi simultaneously for dual-pipe speed & unplug failover"
        addActionListener {
            controller.extremeTurboEnabled = isSelected
            setStatus(
                if (isSelected) "Extreme Turbo ON · Bonds USB-C + 5 GHz Wi-Fi when both links are active"
                else "Extreme Turbo OFF · Standard adaptive multi-lane mode",
            )
        }
    }

    // Unified 2-Way Connected Session panel
    private val sessionPeerTitle = JLabel("CONNECTED").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 15)
    }
    private val sessionPeerMeta = JLabel("2-Way Live · 4L TLS 1.3").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
    }
    private val sessionLogModel = DefaultListModel<String>()

    // Progress panel
    private val speedHeroLabel = JLabel("0.0 MB/s").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 36)
    }
    private val progressBar = JProgressBar(0, 100).apply {
        background = SURFACE
        foreground = FG_WHITE
        border = BorderFactory.createLineBorder(BORDER_COL, 1)
        preferredSize = Dimension(420, 12)
    }
    private val progressFileLabel = JLabel("Preparing…").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 12)
    }
    private val progressBytesLabel = JLabel("0 B / 0 B").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
    }
    private val progressLinkBadge = JLabel("4L TLS 1.3").apply {
        foreground = FG_WHITE
        background = SURFACE
        isOpaque = true
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER_COL, 1),
            BorderFactory.createEmptyBorder(6, 10, 6, 10),
        )
    }

    // USB-C panel live pre-flight checklist & auto-poller
    private val usbStatusLabel = JLabel("Checking USB-C cable & ADB…").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
    }
    private lateinit var usbConnectBtn: JButton
    private var onUsbTab: Boolean = false
    private val usbPollTimer = javax.swing.Timer(2_000) {
        if (onUsbTab) refreshUsbDevicesAsync()
    }

    // Actionable Error Card (shows exact problem + what to do right now)
    private val errorCardTitle = JLabel("").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 12)
    }
    private val errorCardBody = JLabel("").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
    }
    private lateinit var errorCardPanel: JPanel

    init {
        defaultCloseOperation = WindowConstants.EXIT_ON_CLOSE
        iconImage = renderDropLogoImage(64)
        minimumSize = Dimension(780, 620)
        size = Dimension(920, 680)
        setLocationRelativeTo(null)
        contentPane.background = BG_BLACK
        layout = BorderLayout()

        val sidebarScroll = JScrollPane(buildSidebar()).apply {
            border = BorderFactory.createMatteBorder(0, 0, 0, 1, BORDER_COL)
            viewport.background = SURFACE
            background = SURFACE
            preferredSize = Dimension(246, 620)
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = 16
        }
        add(sidebarScroll, BorderLayout.WEST)

        cardHost.add(wrapCenteredStage(buildPairQrPanel()), "PAIR")
        cardHost.add(wrapCenteredStage(buildConnectedSessionPanel()), "SESSION")
        cardHost.add(wrapCenteredStage(buildUsbPanel()), "USB")
        cardHost.add(wrapCenteredStage(buildPcToPcPanel()), "PC")
        cardHost.add(wrapCenteredStage(buildWebDropPanel()), "WEBDROP")
        cardHost.add(wrapCenteredStage(buildExtremeTurboPanel()), "TURBO")
        cardHost.add(wrapCenteredStage(buildProgressPanel()), "PROGRESS")

        val rightStage = JPanel(BorderLayout()).apply {
            background = BG_BLACK
            add(buildTopErrorHost(), BorderLayout.NORTH)
            add(cardHost, BorderLayout.CENTER)
        }
        add(rightStage, BorderLayout.CENTER)
        add(buildStatusBar(), BorderLayout.SOUTH)

        startReceiverMode()
        lanRadar.start()
        showWirelessView()
        usbPollTimer.start()

        Runtime.getRuntime().addShutdownHook(Thread {
            usbPollTimer.stop()
            lanRadar.stop()
            activeWebDrop?.stop()
            controller.stopReceiving()
            UsbCBridge.clearTunnels()
        })
    }

    /** Wraps any content panel in a centered max-width (580px) dynamically-sized scrollable stage. */
    private fun wrapCenteredStage(inner: JPanel): JScrollPane {
        val wrapper = JPanel(FlowLayout(FlowLayout.CENTER, 0, 22)).apply {
            background = BG_BLACK
        }
        val fixedWidthHost = object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension {
                val innerPref = inner.preferredSize
                return Dimension(560, innerPref.height.coerceAtLeast(480))
            }
        }.apply {
            background = BG_BLACK
            add(inner, BorderLayout.NORTH)
        }
        wrapper.add(fixedWidthHost)
        return JScrollPane(wrapper).apply {
            border = BorderFactory.createEmptyBorder()
            viewport.background = BG_BLACK
            background = BG_BLACK
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = 16
        }
    }

    private fun buildTopErrorHost(): JPanel {
        errorCardPanel = JPanel(BorderLayout(12, 0)).apply {
            background = SURFACE_HI
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, FG_WHITE),
                BorderFactory.createEmptyBorder(12, 24, 12, 24),
            )
            isVisible = false
        }
        val errCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE_HI
        }
        errCol.add(errorCardTitle)
        errCol.add(Box.createVerticalStrut(4))
        errCol.add(errorCardBody)
        val dismissErrBtn = outlineButton("OK") { errorCardPanel.isVisible = false }
        errorCardPanel.add(errCol, BorderLayout.CENTER)
        errorCardPanel.add(dismissErrBtn, BorderLayout.EAST)
        return errorCardPanel
    }

    private fun buildSidebar(): JPanel {
        val sidebar = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createEmptyBorder(14, 14, 14, 14)
        }

        val brandRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            background = SURFACE
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(212, 38)
        }
        brandRow.add(DropLogoPanel().apply { preferredSize = Dimension(28, 28) })
        val titleCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
        }
        titleCol.add(JLabel("DROP").apply {
            foreground = FG_WHITE
            font = Font(Font.SANS_SERIF, Font.BOLD, 20)
        })
        titleCol.add(JLabel("OFFLINE · DIRECT · 2-WAY").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.PLAIN, 9)
        })
        brandRow.add(titleCol)

        val navHeader = JLabel("MODES").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.BOLD, 10)
            alignmentX = LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(12, 2, 6, 0)
        }

        // 4 Separate Vertical Mode Buttons
        wirelessTabBtn = sidebarModeButton("PHONE (QR)", "Android Wi-Fi / Hotspot") {
            showWirelessView()
        }
        usbTabBtn = sidebarModeButton("USB-C CABLE", "2-Way Wired Turbo") {
            onUsbTab = true
            refreshUsbDevicesAsync()
            setActiveMode(1)
            cardLayout.show(cardHost, "USB")
        }
        pcTabBtn = sidebarModeButton("PC TO PC", "LAN Radar & Direct IP") {
            onUsbTab = false
            setActiveMode(2)
            cardLayout.show(cardHost, "PC")
        }
        webDropTabBtn = sidebarModeButton("WEB DROP", "iPhone · iPad · Browser") {
            onUsbTab = false
            setActiveMode(3)
            cardLayout.show(cardHost, "WEBDROP")
        }
        turboTabBtn = sidebarModeButton("EXTREME TURBO", "USB-C + Hotspot / Wi-Fi") {
            onUsbTab = false
            controller.extremeTurboEnabled = true
            extremeTurboCheck.isSelected = true
            refreshTurboCapacitiesAsync()
            setActiveMode(4)
            cardLayout.show(cardHost, "TURBO")
        }

        // Sidebar Footer: Network + Auto-Accept + Receive Folder + About (all visible on 720p/768p+)
        val netCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE_HI
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(8, 10, 8, 10),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(212, 78)
        }
        netHeadlineLabel.alignmentX = LEFT_ALIGNMENT
        netHeadlineLabel.font = Font(Font.SANS_SERIF, Font.BOLD, 11)
        val wifiBtn = outlineButton("Wi-Fi Settings") {
            val opened = controller.openOsWifiSettings()
            setStatus(
                if (opened) "Connect to your phone's Mobile Hotspot — QR updates automatically"
                else "Open your OS Wi-Fi menu and connect to your phone's Hotspot",
            )
        }.apply {
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(190, 28)
            font = Font(Font.SANS_SERIF, Font.BOLD, 11)
            toolTipText = "Open OS Wi-Fi settings"
        }
        netCard.add(netHeadlineLabel)
        netCard.add(Box.createVerticalStrut(5))
        netCard.add(wifiBtn)

        val autoAcceptCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(6, 8, 6, 8),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(212, 66)
            add(autoAcceptCheck)
            add(Box.createVerticalStrut(4))
            add(extremeTurboCheck)
        }

        val folderBtn = outlineButton("OPEN DOWNLOADS/DROP") {
            controller.openReceiveFolder()
        }.apply {
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(212, 34)
            font = Font(Font.SANS_SERIF, Font.BOLD, 11)
            toolTipText = "Open received files folder: ${controller.receiveDir.absolutePath}"
        }

        val infoBtn = outlineButton("About DROP") {
            JOptionPane.showMessageDialog(
                this,
                "DROP Desktop (Windows · Linux · macOS)\n\n" +
                    "• 100% Offline, zero analytics, zero ads, open source.\n" +
                    "• 4 Modes: Phone (QR), USB-C Cable, PC to PC, and WebDrop.\n" +
                    "• All received files save to:\n  ${controller.receiveDir.absolutePath}",
                "About DROP",
                JOptionPane.INFORMATION_MESSAGE,
            )
        }.apply {
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(212, 30)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 11)
        }

        sidebar.add(brandRow)
        sidebar.add(navHeader)
        sidebar.add(wirelessTabBtn)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(usbTabBtn)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(pcTabBtn)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(webDropTabBtn)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(turboTabBtn)
        sidebar.add(Box.createVerticalStrut(14))
        sidebar.add(netCard)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(autoAcceptCard)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(folderBtn)
        sidebar.add(Box.createVerticalStrut(6))
        sidebar.add(infoBtn)
        return sidebar
    }

    private fun sidebarModeButton(title: String, subtitle: String, onClick: () -> Unit): JButton =
        JButton("<html><div style='text-align:left'><b>$title</b><br><span style='font-size:9px'>$subtitle</span></div></html>").apply {
            isFocusPainted = false
            horizontalAlignment = SwingConstants.LEFT
            alignmentX = LEFT_ALIGNMENT
            font = Font(Font.SANS_SERIF, Font.PLAIN, 11)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            maximumSize = Dimension(212, 44)
            preferredSize = Dimension(212, 44)
            toolTipText = "$title — $subtitle"
            styleAsOutline(this)
            addActionListener { onClick() }
        }

    private fun setActiveMode(modeIdx: Int) {
        if (modeIdx == 0) styleAsPrimary(wirelessTabBtn) else styleAsOutline(wirelessTabBtn)
        if (modeIdx == 1) styleAsPrimary(usbTabBtn) else styleAsOutline(usbTabBtn)
        if (modeIdx == 2) styleAsPrimary(pcTabBtn) else styleAsOutline(pcTabBtn)
        if (modeIdx == 3) styleAsPrimary(webDropTabBtn) else styleAsOutline(webDropTabBtn)
        if (modeIdx == 4) styleAsPrimary(turboTabBtn) else styleAsOutline(turboTabBtn)
    }

    /** Dedicated EXTREME TURBO DROP screen with circular animated ring & independent + combined tunnel capacities. */
    private fun buildExtremeTurboPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
        }
        val heading = JLabel("EXTREME TURBO DROP").apply {
            foreground = FG_WHITE
            font = Font(Font.SANS_SERIF, Font.BOLD, 20)
            alignmentX = LEFT_ALIGNMENT
        }
        val sub = JLabel("Bond USB-C + Hotspot / Wi-Fi for dual-pipe speed & auto failover.").apply {
            foreground = FG_MUTED
            font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
            alignmentX = LEFT_ALIGNMENT
        }

        val ringCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(FG_WHITE, 1),
                BorderFactory.createEmptyBorder(18, 18, 18, 18),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 230)
        }
        turboRingPanel.apply {
            preferredSize = Dimension(120, 120)
            maximumSize = Dimension(120, 120)
            alignmentX = CENTER_ALIGNMENT
        }
        ringCard.add(turboRingPanel)
        ringCard.add(Box.createVerticalStrut(10))
        ringCard.add(turboCombinedCapLabel)

        val tunnelsRow = JPanel(GridLayout(1, 2, 12, 0)).apply {
            background = BG_BLACK
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 96)
        }
        val usbCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(12, 14, 12, 14),
            )
            add(JLabel("TUNNEL 1 · USB-C CABLE").apply {
                foreground = FG_MUTED
                font = Font(Font.MONOSPACED, Font.BOLD, 10)
            })
            add(Box.createVerticalStrut(6))
            add(turboUsbCapLabel)
        }
        val wifiCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(12, 14, 12, 14),
            )
            add(JLabel("TUNNEL 2 · HOTSPOT / WI-FI").apply {
                foreground = FG_MUTED
                font = Font(Font.MONOSPACED, Font.BOLD, 10)
            })
            add(Box.createVerticalStrut(6))
            add(turboWifiCapLabel)
        }
        tunnelsRow.add(usbCard)
        tunnelsRow.add(wifiCard)

        val establishBtn = primaryButton("ESTABLISH DUAL-PIPE LINK") {
            controller.extremeTurboEnabled = true
            extremeTurboCheck.isSelected = true
            refreshTurboCapacitiesAsync()
            setStatus("Establishing Extreme Turbo dual-pipe link…")
            Thread({
                val devices = UsbCBridge.detectConnectedDevices()
                if (devices.isNotEmpty()) {
                    val usbDev = if (devices.size == 1) {
                        devices[0]
                    } else {
                        var chosenIndex = -1
                        SwingUtilities.invokeAndWait {
                            val choices = devices.map { "${it.model} (${it.serial})" }.toTypedArray()
                            val picked = JOptionPane.showInputDialog(
                                this@DropDesktopFrame,
                                "Multiple Android devices detected. Select the device for Extreme Turbo:",
                                "Select USB-C Device",
                                JOptionPane.PLAIN_MESSAGE,
                                null,
                                choices,
                                choices.first(),
                            ) as? String
                            if (picked != null) {
                                chosenIndex = choices.indexOf(picked)
                            }
                        }
                        devices.getOrNull(chosenIndex) ?: return@Thread
                    }
                    val (ok1, _) = UsbCBridge.enableForwardPcToPhone(serial = usbDev.serial)
                    val (ok2, _) = UsbCBridge.enableReversePhoneToPc(serial = usbDev.serial)
                    if (ok1 && ok2) {
                        val pcWifiIp = dev.drop.discovery.LocalNetworkUtil.findLocalIpv4Address()
                        val pairRes = runCatching {
                            dev.drop.app.transfer.MultiLaneTransferCoordinator.pairWithPeer(
                                host = "127.0.0.1",
                                port = UsbCBridge.USB_PC_TO_PHONE_PORT,
                                localDeviceName = controller.deviceName,
                                connectTimeoutMs = 3_000,
                                localSecondaryHost = pcWifiIp,
                                localSecondaryPort = controller.receiverPort,
                            )
                        }.getOrNull()
                        val phoneWifiHost = pairRes?.remoteSecondaryHost
                            ?: controller.connectedPhone?.secondaryHost
                            ?: controller.connectedPhone?.host?.takeIf { it != "127.0.0.1" }
                        val phoneWifiPort = pairRes?.remoteSecondaryPort?.takeIf { it in 1..65535 }
                            ?: UsbCBridge.USB_PORT
                        val session = DesktopTransferController.ConnectedPhoneSession(
                            deviceName = pairRes?.remoteDeviceName ?: usbDev.model.ifBlank { "USB-C Phone" },
                            host = "127.0.0.1",
                            port = UsbCBridge.USB_PC_TO_PHONE_PORT,
                            viaUsbC = true,
                            tlsProtocol = pairRes?.tlsProtocol ?: "TLSv1.3",
                            secondaryHost = phoneWifiHost,
                            secondaryPort = phoneWifiPort,
                        )
                        controller.setPairedPeer(session)
                        SwingUtilities.invokeLater {
                            val bondNote = if (phoneWifiHost != null) "USB-C + Wireless ($phoneWifiHost) bonded!" else "USB-C ready (connect same Wi-Fi/Hotspot for 2nd pipe)"
                            setStatus("Extreme Turbo established with ${session.deviceName} · $bondNote")
                            addSessionLog("⚡ Extreme Turbo established: ${session.deviceName} · $bondNote")
                        }
                    } else {
                        SwingUtilities.invokeLater {
                            setStatus("USB-C tunnel setup failed — unlock phone and allow USB Debugging")
                        }
                    }
                } else {
                    SwingUtilities.invokeLater {
                        setStatus("No USB-C cable found — Wireless pipe ready (scan QR or connect Hotspot)")
                    }
                }
            }, "drop-turbo-establish").apply {
                isDaemon = true
                start()
            }
        }.apply {
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 44)
        }

        val actionRow = JPanel(GridLayout(1, 2, 10, 0)).apply {
            background = BG_BLACK
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 44)
        }
        actionRow.add(primaryButton("SEND (EXTREME TURBO)") {
            controller.extremeTurboEnabled = true
            extremeTurboCheck.isSelected = true
            if (controller.connectedPhone == null) {
                showActionableError("Click 'ESTABLISH DUAL-PIPE LINK' (or scan QR) first before sending.", isUsbC = false)
            } else {
                pickAndSendToConnectedPhone()
            }
        })
        actionRow.add(outlineButton("RECEIVE (EXTREME TURBO)") {
            controller.extremeTurboEnabled = true
            extremeTurboCheck.isSelected = true
            showWirelessView()
            setStatus("Extreme Turbo Receiver active — accepting USB-C + Wi-Fi/Hotspot lanes simultaneously")
        })

        panel.add(heading)
        panel.add(Box.createVerticalStrut(6))
        panel.add(sub)
        panel.add(Box.createVerticalStrut(14))
        panel.add(ringCard)
        panel.add(Box.createVerticalStrut(12))
        panel.add(tunnelsRow)
        panel.add(Box.createVerticalStrut(14))
        panel.add(establishBtn)
        panel.add(Box.createVerticalStrut(8))
        panel.add(actionRow)
        return panel
    }

    private fun refreshTurboCapacitiesAsync() {
        Thread(
            {
                val devices = UsbCBridge.detectConnectedDevices()
                val usbReady = devices.isNotEmpty()
                val usbMBs = if (usbReady) 30 else 0
                val snap = DesktopNetworkInspector.inspect()
                val wifiReady = !snap.isOffline && !snap.ip.isNullOrBlank()
                val wifiMBs = when {
                    !wifiReady -> 0
                    snap.speedMbps != null && snap.speedMbps > 0 -> ((snap.speedMbps * 0.6) / 8.0).toInt().coerceAtLeast(8)
                    snap.bandLabel.contains("5 GHz") || snap.bandLabel.contains("6 GHz") -> 40
                    else -> 15
                }
                val combined = usbMBs + wifiMBs
                SwingUtilities.invokeLater {
                    turboUsbCapLabel.text = if (usbReady) "~$usbMBs MB/s (${devices.first().model})" else "OFFLINE · 0 MB/s"
                    turboUsbCapLabel.foreground = if (usbReady) FG_WHITE else FG_MUTED
                    turboWifiCapLabel.text = if (wifiReady) "~$wifiMBs MB/s (${snap.bandLabel.ifBlank { "Wi-Fi" }})" else "OFFLINE · 0 MB/s"
                    turboWifiCapLabel.foreground = if (wifiReady) FG_WHITE else FG_MUTED
                    turboCombinedCapLabel.text = if (usbReady && wifiReady) {
                        "~$combined MB/s COMBINED (DUAL-PIPE)"
                    } else {
                        "~$combined MB/s AVAILABLE"
                    }
                    turboRingPanel.active = usbReady || wifiReady
                }
            },
            "drop-turbo-capacity-probe",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun setActiveTab(wireless: Boolean) {
        setActiveMode(if (wireless) 0 else 1)
    }

    private fun showWirelessView() {
        onUsbTab = false
        setActiveMode(0)
        if (controller.connectedPhone != null) {
            cardLayout.show(cardHost, "SESSION")
        } else {
            cardLayout.show(cardHost, "PAIR")
        }
    }

    /** Dedicated PC-to-PC screen (shows THIS PC's IP + clear 2-method guide + zero text clipping). */
    private fun buildPcToPcPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
        }

        val heading = JLabel("PC TO PC · DIRECT 2-WAY").apply {
            foreground = FG_WHITE
            font = Font(Font.SANS_SERIF, Font.BOLD, 20)
            alignmentX = LEFT_ALIGNMENT
        }
        val sub = JLabel("Transfer files between Windows, Linux, and macOS over Wi-Fi, Ethernet, or Hotspot.").apply {
            foreground = FG_MUTED
            font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
            alignmentX = LEFT_ALIGNMENT
        }

        // Card 1: THIS PC's live IP & Port + Copy IP button
        val myIpCard = JPanel(BorderLayout(12, 0)).apply {
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(FG_WHITE, 1),
                BorderFactory.createEmptyBorder(14, 18, 14, 18),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 74)
        }
        val ipCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            add(JLabel("THIS PC'S ADDRESS (SHARE WITH OTHER PC)").apply {
                foreground = FG_MUTED
                font = Font(Font.MONOSPACED, Font.BOLD, 10)
            })
            add(Box.createVerticalStrut(4))
            add(pcLocalIpLabel)
        }
        val copyIpBtn = outlineButton("COPY IP") {
            val addr = if (lastEndpointHost.isNotBlank() && lastEndpointHost != "127.0.0.1") {
                "$lastEndpointHost:$lastEndpointPort"
            } else {
                ""
            }
            if (addr.isNotBlank()) {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                    java.awt.datatransfer.StringSelection(addr),
                    null,
                )
                setStatus("Copied this PC's address: $addr")
            }
        }
        myIpCard.add(ipCol, BorderLayout.CENTER)
        myIpCard.add(copyIpBtn, BorderLayout.EAST)

        // Card 2: Crystal-clear 2 Connection Methods (width 390px -> zero clipping!)
        val card = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(18, 18, 18, 18),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 290)
        }
        val desc = JLabel(
            "<html><body style='width:390px;color:#CCCCCC;font-family:sans-serif;font-size:12px'>" +
                "<b style='color:#FFFFFF'>HOW TO CONNECT TWO PCs (SAME WI-FI / HOTSPOT / ETHERNET):</b><br><br>" +
                "<b>Method 1 · Auto-Discovery:</b> Open DROP on both PCs, then click the button below — nearby PCs appear automatically.<br><br>" +
                "<b>Method 2 · Manual IP:</b> Click the button below and enter the IP shown in <b>THIS PC'S ADDRESS</b> on the other laptop.<br><br>" +
                "<b>Security:</b> Verify the 6-digit SAS code once to unlock encrypted 2-way transfers." +
                "</body></html>",
        ).apply { alignmentX = LEFT_ALIGNMENT }

        connectPcBtn = primaryButton("CONNECT TO ANOTHER PC") { promptAndPairAnotherPc() }.apply {
            maximumSize = Dimension(500, 44)
            alignmentX = LEFT_ALIGNMENT
        }

        card.add(desc)
        card.add(Box.createVerticalStrut(16))
        card.add(connectPcBtn)

        panel.add(heading)
        panel.add(Box.createVerticalStrut(6))
        panel.add(sub)
        panel.add(Box.createVerticalStrut(16))
        panel.add(myIpCard)
        panel.add(Box.createVerticalStrut(14))
        panel.add(card)
        return panel
    }

    /** Dedicated WebDrop screen (iPhone / iPad / Any Browser — completely separate from PC & Cable). */
    private fun buildWebDropPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
        }

        val heading = JLabel("WEB DROP · BROWSER MODE").apply {
            foreground = FG_WHITE
            font = Font(Font.SANS_SERIF, Font.BOLD, 20)
            alignmentX = LEFT_ALIGNMENT
        }
        val sub = JLabel("Send & receive files with any iPhone, iPad, or laptop browser — zero app install needed.").apply {
            foreground = FG_MUTED
            font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
            alignmentX = LEFT_ALIGNMENT
        }

        val webCard = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(20, 20, 20, 20),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 560)
        }
        val webStateLabel = JLabel("STOPPED · CLICK START BELOW").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.BOLD, 11)
            alignmentX = CENTER_ALIGNMENT
        }
        val webQr = QrSwingPanel().apply {
            preferredSize = Dimension(190, 190)
            maximumSize = Dimension(190, 190)
            alignmentX = CENTER_ALIGNMENT
            isVisible = false
        }
        val webUrlLabel = JLabel("Open this link on your other device, or scan the QR using its camera.").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.PLAIN, 11)
            alignmentX = CENTER_ALIGNMENT
        }
        lateinit var startStopWebBtn: JButton
        val addWebFilesBtn = outlineButton("ADD FILES TO SHARE IN BROWSER") {
            val srv = activeWebDrop ?: return@outlineButton
            val fd = FileDialog(this, "Select Files to Share in Browser", FileDialog.LOAD).apply {
                directory = File(System.getProperty("user.home"), "Downloads").takeIf { it.isDirectory }?.absolutePath
                isMultipleMode = true
                isVisible = true
            }
                val chosen = fd.files?.toList().orEmpty()
                if (chosen.isNotEmpty()) {
                    val specs = dev.drop.app.transfer.SafeFileNaming.expandFilesAndFolders(chosen)
                    srv.setSharedFiles(specs)
                    val host = dev.drop.discovery.LocalNetworkUtil.findLocalIpv4Address() ?: lastEndpointHost.ifBlank { "127.0.0.1" }
                    webUrlLabel.text = "Laptop: ${srv.buildShortAddress(host)}   ·   PIN: ${srv.formattedPin}"
                    setStatus("WebDrop sharing ${specs.size} file(s) to browser")
                }
        }.apply {
            maximumSize = Dimension(420, 40)
            alignmentX = CENTER_ALIGNMENT
            isVisible = false
        }
        val copyWebLinkBtn = outlineButton("COPY LINK") {
            val srv = activeWebDrop ?: return@outlineButton
            val host = dev.drop.discovery.LocalNetworkUtil.findLocalIpv4Address() ?: lastEndpointHost
            val url = srv.buildUrl(host)
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                java.awt.datatransfer.StringSelection(url),
                null,
            )
            setStatus("Copied WebDrop link to clipboard")
        }.apply {
            maximumSize = Dimension(420, 36)
            alignmentX = CENTER_ALIGNMENT
            isVisible = false
        }
        var webDropAdvertisedHost = ""
        refreshWebDropEndpoint = { host, isOffline ->
            val srv = activeWebDrop
            if (srv != null) {
                if (isOffline || host.isBlank() || host == "127.0.0.1") {
                    webUrlLabel.foreground = Color(0xFF, 0xB7, 0x4D)
                    webUrlLabel.text = "Network offline — reconnect Wi-Fi or Hotspot to resume WebDrop."
                    webQr.isVisible = false
                } else if (host != webDropAdvertisedHost) {
                    webDropAdvertisedHost = host
                    val updatedUrl = srv.buildUrl(host)
                    webQr.setPayload(updatedUrl)
                    webQr.isVisible = true
                    webUrlLabel.foreground = FG_WHITE
                    webUrlLabel.text = "Laptop: ${srv.buildShortAddress(host)}   ·   PIN: ${srv.formattedPin}"
                    setStatus("Network changed · WebDrop updated to ${srv.buildShortAddress(host)}")
                }
            }
        }
        startStopWebBtn = primaryButton("START WEBDROP SERVER") {
            if (activeWebDrop == null) {
                val host = dev.drop.discovery.LocalNetworkUtil.findLocalIpv4Address()
                    ?: lastEndpointHost.takeIf { it.isNotBlank() && it != "127.0.0.1" }
                if (host.isNullOrBlank()) {
                    showActionableError("Connect this PC to Wi-Fi, Ethernet, or your phone's Hotspot before starting WebDrop.", isUsbC = false)
                    return@primaryButton
                }
                val srv = dev.drop.app.transfer.WebDropServer(
                    deviceName = controller.deviceName,
                    receiveDir = controller.receiveDir,
                    onEvent = { msg -> setStatus(msg) },
                    onFileUploaded = { f ->
                        val line = "↓ ${f.name}  (${DesktopTransferController.formatBytes(f.length())})"
                        addSessionLog(line)
                        SwingUtilities.invokeLater {
                            webDropLogModel.add(0, line)
                            if (webDropLogModel.size > 30) webDropLogModel.removeElementAt(webDropLogModel.size - 1)
                        }
                    },
                    onStateChanged = { snap ->
                        SwingUtilities.invokeLater {
                            val tp = snap.activeTransfer
                            webStateLabel.text = when (snap.phase) {
                                dev.drop.app.transfer.WebDropServer.WebDropPhase.UPLOADING ->
                                    "RECEIVING: ${tp?.fileName.orEmpty()} (${tp?.percent ?: 0}%)"
                                dev.drop.app.transfer.WebDropServer.WebDropPhase.DOWNLOADING ->
                                    "SENDING: ${tp?.fileName.orEmpty()} (${tp?.percent ?: 0}%)"
                                dev.drop.app.transfer.WebDropServer.WebDropPhase.BROWSER_CONNECTED,
                                dev.drop.app.transfer.WebDropServer.WebDropPhase.COMPLETED ->
                                    if (snap.activeBrowsers > 0) "${snap.activeBrowsers} BROWSER(S) CONNECTED · ${snap.sharedFileCount} SHARED"
                                    else "SERVER ACTIVE · WAITING FOR BROWSER"
                                dev.drop.app.transfer.WebDropServer.WebDropPhase.ERROR ->
                                    "TRANSFER FAILED · SERVER READY"
                                else -> "SERVER ACTIVE · WAITING FOR BROWSER"
                            }
                            webStateLabel.foreground = if (snap.activeBrowsers > 0) FG_WHITE else FG_MUTED
                        }
                    },
                )
                srv.startPreferred()
                activeWebDrop = srv
                webDropAdvertisedHost = host
                val url = srv.buildUrl(host)
                val shortAddr = srv.buildShortAddress(host)
                webQr.setPayload(url)
                webQr.isVisible = true
                addWebFilesBtn.isVisible = true
                copyWebLinkBtn.isVisible = true
                webStateLabel.text = "SERVER ACTIVE · WAITING FOR BROWSER"
                webUrlLabel.foreground = FG_WHITE
                webUrlLabel.text = "Laptop: $shortAddr   ·   PIN: ${srv.formattedPin}"
                startStopWebBtn.text = "STOP WEBDROP"
                styleAsOutline(startStopWebBtn)
                panel.revalidate()
                panel.repaint()
                cardHost.revalidate()
                setStatus("WebDrop active · Scan QR or open $shortAddr (PIN ${srv.formattedPin})")
            } else {
                activeWebDrop?.stop()
                activeWebDrop = null
                webDropAdvertisedHost = ""
                webQr.isVisible = false
                addWebFilesBtn.isVisible = false
                copyWebLinkBtn.isVisible = false
                webStateLabel.text = "STOPPED · CLICK START BELOW"
                webStateLabel.foreground = FG_MUTED
                webUrlLabel.foreground = FG_MUTED
                webUrlLabel.text = "Open this link on your other device, or scan the QR using its camera."
                startStopWebBtn.text = "START WEBDROP SERVER"
                styleAsPrimary(startStopWebBtn)
                panel.revalidate()
                panel.repaint()
                cardHost.revalidate()
                setStatus("WebDrop stopped")
            }
        }.apply {
            maximumSize = Dimension(420, 44)
            alignmentX = CENTER_ALIGNMENT
        }

        webCard.add(webStateLabel)
        webCard.add(Box.createVerticalStrut(12))
        webCard.add(webQr)
        webCard.add(Box.createVerticalStrut(10))
        webCard.add(webUrlLabel)
        webCard.add(Box.createVerticalStrut(14))
        webCard.add(copyWebLinkBtn)
        webCard.add(Box.createVerticalStrut(8))
        webCard.add(addWebFilesBtn)
        webCard.add(Box.createVerticalStrut(8))
        webCard.add(startStopWebBtn)

        val folderCard = JPanel(BorderLayout(10, 0)).apply {
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(12, 16, 12, 16),
            )
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(560, 62)
        }
        val folderMeta = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            add(JLabel("RECEIVED FILES SAVE TO").apply {
                foreground = FG_MUTED
                font = Font(Font.MONOSPACED, Font.BOLD, 10)
            })
            add(JLabel(controller.receiveDir.absolutePath).apply {
                foreground = FG_WHITE
                font = Font(Font.MONOSPACED, Font.PLAIN, 11)
            })
        }
        folderCard.add(folderMeta, BorderLayout.CENTER)
        folderCard.add(outlineButton("OPEN FOLDER") { controller.openReceiveFolder() }, BorderLayout.EAST)

        val logList = JList(webDropLogModel).apply {
            background = SURFACE
            foreground = FG_WHITE
            font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        }
        val logScroll = JScrollPane(logList).apply {
            border = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                "RECENT BROWSER TRANSFERS",
                0,
                0,
                Font(Font.MONOSPACED, Font.PLAIN, 10),
                FG_MUTED,
            )
            alignmentX = LEFT_ALIGNMENT
            preferredSize = Dimension(560, 110)
            maximumSize = Dimension(560, 120)
            background = SURFACE
        }

        panel.add(heading)
        panel.add(Box.createVerticalStrut(6))
        panel.add(sub)
        panel.add(Box.createVerticalStrut(16))
        panel.add(webCard)
        panel.add(Box.createVerticalStrut(12))
        panel.add(folderCard)
        panel.add(Box.createVerticalStrut(10))
        panel.add(logScroll)
        return panel
    }

    private fun buildPairQrPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(14, 24, 18, 24)
        }

        val hint = JLabel("TAP 'PC' ON ANDROID & SCAN TO START 2-WAY SESSION").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.BOLD, 11)
            alignmentX = CENTER_ALIGNMENT
        }

        wifiOfflineGatePanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(FG_WHITE, 1),
                BorderFactory.createEmptyBorder(20, 18, 20, 18),
            )
            maximumSize = Dimension(380, 220)
            alignmentX = CENTER_ALIGNMENT
            isVisible = false
            add(JLabel("WI-FI / HOTSPOT REQUIRED").apply {
                foreground = FG_WHITE
                font = Font(Font.MONOSPACED, Font.BOLD, 14)
                alignmentX = CENTER_ALIGNMENT
            })
            add(Box.createVerticalStrut(10))
            add(JLabel(
                "<html><center><body style='width:300px;color:#CCCCCC;font-family:monospace;font-size:11px'>" +
                    "Wi-Fi is currently OFF or disconnected.<br><br>" +
                    "1. Turn on Mobile Hotspot on your phone.<br>" +
                    "2. Connect this PC to that Hotspot (or switch to USB-C Cable tab)." +
                    "</body></center></html>",
            ).apply { alignmentX = CENTER_ALIGNMENT })
            add(Box.createVerticalStrut(14))
            add(primaryButton("OPEN WI-FI SETTINGS") {
                controller.openOsWifiSettings()
                setStatus("Connect to your phone's Mobile Hotspot — QR unlocks automatically")
            }.apply { alignmentX = CENTER_ALIGNMENT })
        }

        qrPanel.apply {
            preferredSize = Dimension(250, 250)
            maximumSize = Dimension(250, 250)
            alignmentX = CENTER_ALIGNMENT
        }
        recvEndpointLabel.alignmentX = CENTER_ALIGNMENT

        autoAcceptCheck.addActionListener {
            controller.autoAcceptIncoming = autoAcceptCheck.isSelected
            setStatus(
                if (autoAcceptCheck.isSelected) "Auto-Accept ON · Incoming transfers start immediately"
                else "Auto-Accept OFF · New devices require confirmation",
            )
        }

        val openFolderBtn = outlineButton("Open Downloads/DROP") { controller.openReceiveFolder() }.apply {
            maximumSize = Dimension(320, 38)
            alignmentX = CENTER_ALIGNMENT
        }

        panel.add(Box.createVerticalStrut(6))
        panel.add(hint)
        panel.add(Box.createVerticalStrut(14))
        panel.add(wifiOfflineGatePanel)
        panel.add(qrPanel)
        panel.add(Box.createVerticalStrut(12))
        panel.add(recvEndpointLabel)
        panel.add(Box.createVerticalStrut(14))
        panel.add(openFolderBtn)
        panel.add(Box.createVerticalGlue())
        return panel
    }

    private fun promptAndPairAnotherPc() {
        val discovered = lanRadar.currentPeers()
        var chosenHost: String? = null
        var chosenPort: Int = UsbCBridge.USB_PORT
        var chosenFpPrefix = ""

        if (discovered.isNotEmpty()) {
            val options = discovered.map { "${it.deviceName} (${it.host}:${it.port})" } + "Enter IP manually…"
            val picked = JOptionPane.showInputDialog(
                this,
                "Nearby DROP PCs detected on your network (select 1-click or enter IP):",
                "Connect to Another PC (LAN Radar)",
                JOptionPane.PLAIN_MESSAGE,
                null,
                options.toTypedArray(),
                options.first(),
            ) as? String ?: return
            val idx = options.indexOf(picked)
            if (idx in discovered.indices) {
                val p = discovered[idx]
                chosenHost = p.host
                chosenPort = p.port
                chosenFpPrefix = p.fingerprintPrefix
            }
        }

        if (chosenHost == null) {
            val raw = JOptionPane.showInputDialog(
                this,
                "Enter the other PC's IP address (shown under its QR code)\nExample: 192.168.1.12 or 192.168.1.12:44589",
                "Connect to Another PC (2-Way)",
                JOptionPane.PLAIN_MESSAGE,
            )?.trim() ?: return
            if (raw.isEmpty()) return
            val normalized = if (':' in raw || raw.startsWith("drop://", ignoreCase = true)) raw else "$raw:${UsbCBridge.USB_PORT}"
            val parsed = DesktopTransferController.parseEndpointAllowingLocal(normalized)
            if (parsed == null) {
                showActionableError("Invalid PC address: $raw. Enter IP like 192.168.1.12", isUsbC = false)
                return
            }
            chosenHost = parsed.first
            chosenPort = parsed.second
        }
        val host = chosenHost
        val port = chosenPort
        clearErrorCard()
        setStatus("Pairing with PC $host:$port…")
        Thread(
            {
                try {
                    val res = dev.drop.app.transfer.MultiLaneTransferCoordinator.pairWithPeer(
                        host = host,
                        port = port,
                        localDeviceName = controller.deviceName,
                        expectedFingerprintPrefix = chosenFpPrefix,
                    )
                    // Phase 2 Security: Enforce explicit 6-digit SAS confirmation on manual IP pairing
                    var sasApproved = false
                    SwingUtilities.invokeAndWait {
                        val choice = JOptionPane.showConfirmDialog(
                            this,
                            "Verify PC-to-PC Connection\n\n" +
                                "Peer: ${res.remoteDeviceName} ($host:$port)\n" +
                                "Protocol: ${res.tlsProtocol}\n" +
                                "SAS Verification Code: ${res.sasNumeric}\n" +
                                "Words: ${res.sasWords}\n" +
                                "Fingerprint: ${res.remoteFingerprintHex.take(16)}…\n\n" +
                                "Trust this PC for this 2-way session?",
                            "Confirm SAS Pairing",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.QUESTION_MESSAGE,
                        )
                        sasApproved = (choice == JOptionPane.YES_OPTION)
                    }
                    if (!sasApproved) {
                        setStatus("PC-to-PC pairing cancelled (SAS not confirmed)")
                        return@Thread
                    }
                    val session = DesktopTransferController.ConnectedPhoneSession(
                        deviceName = res.remoteDeviceName,
                        host = host,
                        port = port,
                        viaUsbC = false,
                        tlsProtocol = res.tlsProtocol,
                    )
                    controller.setPairedPeer(session, res.remoteFingerprintHex)
                    enterConnectedSession(session)
                    setStatus("Connected to PC ${res.remoteDeviceName} ($host:$port) · 2-Way ready!")
                    addSessionLog("PC-to-PC 2-Way paired with ${res.remoteDeviceName}")
                } catch (t: Throwable) {
                    showActionableError(t.message ?: "Could not connect to PC $host:$port", isUsbC = false)
                }
            },
            "drop-pc-to-pc-pair",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /** Clean, intuitive 2-Way Connected Session: drop or click to send to Phone, receive live automatically. */
    private fun buildConnectedSessionPanel(): JPanel {
        val panel = JPanel(BorderLayout(0, 14)).apply {
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(12, 20, 18, 20)
        }

        val peerCard = JPanel(BorderLayout(10, 0)).apply {
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(FG_WHITE, 1),
                BorderFactory.createEmptyBorder(12, 14, 12, 14),
            )
        }
        val peerCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
        }
        peerCol.add(sessionPeerTitle)
        peerCol.add(Box.createVerticalStrut(4))
        peerCol.add(sessionPeerMeta)

        val pairNewBtn = outlineButton("QR") {
            cardLayout.show(cardHost, "PAIR")
        }.apply { toolTipText = "Show pairing QR code" }
        val disconnectBtn = outlineButton("DISCONNECT") {
            val active = controller.connectedPhone
            if (active?.viaUsbC == true) {
                UsbCBridge.clearTunnels()
            }
            controller.clearConnectedPhone()
            addSessionLog("Disconnected from ${active?.deviceName ?: "peer"}")
            setStatus("Disconnected · Ready to pair")
            showWirelessView()
        }.apply { toolTipText = "Disconnect current 2-way session" }
        val peerActions = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            background = SURFACE
            add(pairNewBtn)
            add(disconnectBtn)
        }
        peerCard.add(peerCol, BorderLayout.CENTER)
        peerCard.add(peerActions, BorderLayout.EAST)

        // Interactive Drop + Click Zone for effortless PC -> Phone sending
        val normalDropBorder = BorderFactory.createCompoundBorder(
            BorderFactory.createDashedBorder(FG_MUTED, 6f, 4f),
            BorderFactory.createEmptyBorder(30, 18, 30, 18),
        )
        val hoverDropBorder = BorderFactory.createCompoundBorder(
            BorderFactory.createDashedBorder(FG_WHITE, 6f, 4f),
            BorderFactory.createEmptyBorder(30, 18, 30, 18),
        )
        val dropZone = JPanel(BorderLayout()).apply {
            background = SURFACE_HI
            border = normalDropBorder
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        val dropLabel = JLabel(
            "<html><center>" +
                "<b style='color:#FFFFFF;font-size:14px'>DROP FILES HERE OR CLICK TO SEND</b><br><br>" +
                "<span style='color:#9E9E9E;font-size:11px'>Files sent from your phone arrive automatically too</span>" +
                "</center></html>",
        ).apply {
            horizontalAlignment = SwingConstants.CENTER
            font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        }
        dropZone.add(dropLabel, BorderLayout.CENTER)

        dropZone.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                dropZone.border = hoverDropBorder
            }
            override fun mouseExited(e: MouseEvent) {
                dropZone.border = normalDropBorder
            }
            override fun mouseClicked(e: MouseEvent) {
                pickAndSendToConnectedPhone()
            }
        })

        DropTarget(
            dropZone,
            object : DropTargetAdapter() {
                override fun drop(dtde: DropTargetDropEvent) {
                    runCatching {
                        dtde.acceptDrop(DnDConstants.ACTION_COPY)
                        @Suppress("UNCHECKED_CAST")
                        val dropped = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                        if (!dropped.isNullOrEmpty()) {
                            sendDirectlyToConnectedPhone(dropped.filter { it.isFile || it.isDirectory })
                        }
                    }
                }
            },
        )

        val logList = JList(sessionLogModel).apply {
            background = SURFACE
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        }
        val logScroll = JScrollPane(logList).apply {
            border = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                "RECENT TRANSFERS",
                0,
                0,
                Font(Font.MONOSPACED, Font.PLAIN, 10),
                FG_MUTED,
            )
            preferredSize = Dimension(440, 125)
            background = SURFACE
        }

        val centerStack = JPanel(BorderLayout(0, 12)).apply { background = BG_BLACK }
        centerStack.add(dropZone, BorderLayout.CENTER)
        centerStack.add(logScroll, BorderLayout.SOUTH)

        val bottomBtns = JPanel(GridLayout(1, 2, 10, 0)).apply { background = BG_BLACK }
        bottomBtns.add(primaryButton("SEND FILES") { pickAndSendToConnectedPhone() })
        bottomBtns.add(outlineButton("Open Downloads/DROP") { controller.openReceiveFolder() })

        panel.add(peerCard, BorderLayout.NORTH)
        panel.add(centerStack, BorderLayout.CENTER)
        panel.add(bottomBtns, BorderLayout.SOUTH)
        return panel
    }

    private fun buildUsbPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(22, 24, 20, 24)
        }

        val title = JLabel("USB-C CABLE TURBO").apply {
            foreground = FG_WHITE
            font = Font(Font.MONOSPACED, Font.BOLD, 16)
            alignmentX = LEFT_ALIGNMENT
        }
        val desc = JLabel(
            "<html><body style='color:#9E9E9E;font-family:monospace;font-size:11px'>" +
                "1. Plug your Android phone in via USB-C (USB Debugging enabled).<br>" +
                "2. Click Connect below — works 2-way with zero Wi-Fi needed." +
                "</body></html>",
        ).apply { alignmentX = LEFT_ALIGNMENT }

        usbStatusLabel.alignmentX = LEFT_ALIGNMENT

        usbConnectBtn = primaryButton("CONNECT 2-WAY USB-C") {
            clearErrorCard()
            val devices = UsbCBridge.detectConnectedDevices()
            if (devices.isEmpty()) {
                refreshUsbDevicesAsync()
                showActionableError("No authorized USB-C Android phone detected. Plug in cable and allow USB Debugging.", isUsbC = true)
                return@primaryButton
            }
            // FOR-15: Support multiple connected ADB devices via explicit device selector dialog.
            val selectedDevice = if (devices.size == 1) {
                devices[0]
            } else {
                val choices = devices.map { "${it.model} (${it.serial})" }.toTypedArray()
                val picked = JOptionPane.showInputDialog(
                    this,
                    "Multiple Android devices detected. Select the device for USB-C Turbo:",
                    "Select USB-C Device",
                    JOptionPane.PLAIN_MESSAGE,
                    null,
                    choices,
                    choices.first(),
                ) as? String ?: return@primaryButton
                devices.getOrNull(choices.indexOf(picked)) ?: return@primaryButton
            }
            val (ok1, m1) = UsbCBridge.enableForwardPcToPhone(serial = selectedDevice.serial)
            val (ok2, m2) = UsbCBridge.enableReversePhoneToPc(serial = selectedDevice.serial)
            usbStatusLabel.text = "<html><body style='width:380px;color:#FFFFFF;font-family:monospace;font-size:11px'>" +
                "$m1<br>$m2</body></html>"
            setStatus(if (ok1 && ok2) "USB-C 2-Way Turbo active" else "$m1 | $m2")
            if (ok1 && ok2) {
                val phoneName = selectedDevice.model.ifBlank { "USB-C Phone" }
                setStatus("Verifying DROP app on $phoneName over USB-C…")
                usbConnectBtn.isEnabled = false
                Thread(
                    {
                        val reachable = dev.drop.app.transfer.MultiLaneTransferCoordinator.pingPeer(
                            host = "127.0.0.1",
                            port = UsbCBridge.USB_PC_TO_PHONE_PORT,
                            connectTimeoutMs = 2_000,
                        )
                        SwingUtilities.invokeLater {
                            usbConnectBtn.isEnabled = true
                            if (!reachable) {
                                showActionableError(
                                    "USB-C cable is bridged, but DROP is not open on $phoneName yet. Open DROP on your phone and click Connect again.",
                                    isUsbC = true,
                                )
                                return@invokeLater
                            }
                            onUsbTab = false
                            val session = DesktopTransferController.ConnectedPhoneSession(
                                deviceName = phoneName,
                                host = "127.0.0.1",
                                port = UsbCBridge.USB_PC_TO_PHONE_PORT,
                                viaUsbC = true,
                                tlsProtocol = "TLSv1.3",
                            )
                            controller.setPairedPeer(session)
                            enterConnectedSession(session)
                            addSessionLog("USB-C 2-Way live with $phoneName (send or receive immediately)")
                        }
                    },
                    "drop-usb-verify-ping",
                ).apply {
                    isDaemon = true
                    start()
                }
            } else {
                showActionableError(if (!ok1) m1 else m2, isUsbC = true)
            }
        }.apply {
            maximumSize = Dimension(440, 48)
            alignmentX = LEFT_ALIGNMENT
            isEnabled = false
        }

        val detectBtn = outlineButton("Re-scan USB-C") { refreshUsbDevicesAsync() }.apply {
            maximumSize = Dimension(440, 42)
            alignmentX = LEFT_ALIGNMENT
        }

        panel.add(title)
        panel.add(Box.createVerticalStrut(10))
        panel.add(desc)
        panel.add(Box.createVerticalStrut(20))
        panel.add(usbStatusLabel)
        panel.add(Box.createVerticalStrut(20))
        panel.add(usbConnectBtn)
        panel.add(Box.createVerticalStrut(10))
        panel.add(detectBtn)
        panel.add(Box.createVerticalGlue())
        return panel
    }

    private fun buildProgressPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(26, 28, 24, 28)
        }
        val transferHeader = JLabel("ACTIVE TRANSFER · TLS ENCRYPTED").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.BOLD, 11)
            alignmentX = LEFT_ALIGNMENT
        }
        speedHeroLabel.alignmentX = LEFT_ALIGNMENT
        progressBar.alignmentX = LEFT_ALIGNMENT
        progressFileLabel.alignmentX = LEFT_ALIGNMENT
        progressBytesLabel.alignmentX = LEFT_ALIGNMENT
        progressLinkBadge.alignmentX = LEFT_ALIGNMENT

        val cancelBtn = outlineButton("CANCEL TRANSFER") {
            controller.cancelActiveTransfer()
            showWirelessView()
        }.apply {
            maximumSize = Dimension(440, 44)
            alignmentX = LEFT_ALIGNMENT
            toolTipText = "Cancel the active transfer and return to session view"
        }

        panel.add(transferHeader)
        panel.add(Box.createVerticalStrut(8))
        panel.add(speedHeroLabel)
        panel.add(Box.createVerticalStrut(16))
        panel.add(progressBar)
        panel.add(Box.createVerticalStrut(14))
        panel.add(progressFileLabel)
        panel.add(Box.createVerticalStrut(6))
        panel.add(progressBytesLabel)
        panel.add(Box.createVerticalStrut(14))
        panel.add(progressLinkBadge)
        panel.add(Box.createVerticalGlue())
        panel.add(cancelBtn)
        return panel
    }

    private fun buildStatusBar(): JPanel = JPanel(BorderLayout()).apply {
        background = SURFACE
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(1, 0, 0, 0, BORDER_COL),
            BorderFactory.createEmptyBorder(9, 16, 9, 16),
        )
        add(statusLabel, BorderLayout.CENTER)
    }

    private fun enterConnectedSession(session: DesktopTransferController.ConnectedPhoneSession) {
        SwingUtilities.invokeLater {
            sessionPeerTitle.text = "CONNECTED · ${session.deviceName}"
            val linkText = if (session.viaUsbC) "USB-C Cable" else session.host
            sessionPeerMeta.text = "$linkText · 2-Way Ready · 4L ${session.tlsProtocol}"
            setActiveTab(wireless = !session.viaUsbC)
            cardLayout.show(cardHost, "SESSION")
        }
    }

    private fun addSessionLog(msg: String) {
        SwingUtilities.invokeLater {
            sessionLogModel.add(0, msg)
            if (sessionLogModel.size > 15) sessionLogModel.removeElementAt(sessionLogModel.size - 1)
        }
    }

    private fun pickAndSendToConnectedPhone() {
        val fd = FileDialog(this, "Select Files to Send to Phone", FileDialog.LOAD).apply {
            // Default to real Downloads directory so Linux GTK never opens broken virtual "Recently Used"
            directory = File(System.getProperty("user.home"), "Downloads").takeIf { it.isDirectory }?.absolutePath
            isMultipleMode = true
            isVisible = true
        }
        val chosen = fd.files?.filter { it.exists() }.orEmpty().ifEmpty {
            val dir = fd.directory
            val file = fd.file
            if (!dir.isNullOrBlank() && !file.isNullOrBlank()) {
                listOf(File(dir, file)).filter { it.exists() }
            } else {
                emptyList()
            }
        }
        if (chosen.isNotEmpty()) {
            sendDirectlyToConnectedPhone(chosen)
        } else if (!fd.file.isNullOrBlank()) {
            showActionableError(
                "Could not read selected file from virtual folder (e.g. 'Recently Used'). Pick the file from Downloads/Documents or drag & drop it into DROP.",
                isUsbC = false,
            )
        }
    }

    private fun sendDirectlyToConnectedPhone(files: List<File>) {
        val peer = controller.connectedPhone
        if (peer == null) {
            setStatus("Scan QR on your phone (or connect USB-C) first.")
            return
        }
        cardLayout.show(cardHost, "PROGRESS")
        speedHeroLabel.text = "Waiting…"
        progressBar.value = 0
        progressFileLabel.text = "Sending ${files.size} file(s) to ${peer.deviceName}…"
        progressBytesLabel.text = "Tap ACCEPT on ${peer.deviceName} (or turn on Auto-Accept on phone)"
        progressLinkBadge.text = if (peer.viaUsbC) "USB-C Cable · 4L TLS 1.3" else "${peer.host} · 4L TLS 1.3"

        controller.sendFiles(
            rawEndpoint = "${peer.host}:${peer.port}",
            files = files,
            viaUsbC = peer.viaUsbC,
            onStatus = { setStatus(it) },
            onProgress = { prog ->
                SwingUtilities.invokeLater {
                    val pct = (prog.fraction * 100f).toInt()
                    speedHeroLabel.text = DesktopTransferController.formatSpeed(prog.speedBytesPerSec)
                    progressBar.value = pct
                    progressFileLabel.text = truncateName(prog.currentFileName, 44)
                    progressBytesLabel.text =
                        "${DesktopTransferController.formatBytes(prog.bytesTransferred)} / " +
                            "${DesktopTransferController.formatBytes(prog.totalBytes)}  ·  $pct%"
                    if (prog.isDualBonded) {
                        progressLinkBadge.text =
                            "EXTREME TURBO · USB ${DesktopTransferController.formatSpeed(prog.wiredBytesPerSec)} + Wi-Fi ${DesktopTransferController.formatSpeed(prog.wirelessBytesPerSec)}"
                    } else if (controller.extremeTurboEnabled) {
                        progressLinkBadge.text = if (prog.wiredBytesPerSec > 0L) {
                            "USB-C CONNECTED · Wi-Fi / Hotspot NOT bonded"
                        } else {
                            "WI-FI / HOTSPOT CONNECTED · USB-C NOT connected"
                        }
                    }
                }
            },
            onFinished = { res ->
                SwingUtilities.invokeLater {
                    when (res) {
                        is TransferResult.Completed -> {
                            clearErrorCard()
                            val summary = "Sent ${res.totalFiles} file(s) · ${DesktopTransferController.formatSpeed(res.averageBytesPerSec)}"
                            setStatus(summary)
                            addSessionLog("↑ $summary")
                        }
                        is TransferResult.Rejected -> {
                            showActionableError("Declined on ${peer.deviceName}: ${res.reason}", isUsbC = peer.viaUsbC)
                            addSessionLog("× Declined: ${res.reason}")
                        }
                        is TransferResult.Cancelled -> {
                            setStatus("Cancelled: ${res.reason}")
                            addSessionLog("× ${res.reason}")
                        }
                        is TransferResult.Failed -> {
                            showActionableError(res.message, isUsbC = peer.viaUsbC)
                            addSessionLog("× Send failed: ${res.message}")
                        }
                    }
                    cardLayout.show(cardHost, "SESSION")
                }
            },
        )
    }

    private fun startReceiverMode() {
        controller.startReceiving(
            onEndpointReady = { ep ->
                lastEndpointHost = ep.host
                lastEndpointPort = ep.port
                lastFingerprintPrefix = ep.fingerprintHex.take(16)
                SwingUtilities.invokeLater {
                    wifiOfflineGatePanel.isVisible = ep.isOffline
                    qrPanel.isVisible = !ep.isOffline
                    recvEndpointLabel.isVisible = !ep.isOffline
                    if (!ep.isOffline) {
                        qrPanel.setPayload(ep.bootstrapUri)
                        recvEndpointLabel.text = "${ep.host}:${ep.port}  ·  ${controller.deviceName}"
                        pcLocalIpLabel.text = "${ep.host}:${ep.port}  (${controller.deviceName})"
                    } else {
                        pcLocalIpLabel.text = "Offline — connect Wi-Fi, Ethernet, or Hotspot"
                    }
                    ep.network?.let { snap ->
                        netHeadlineLabel.text = snap.headline()
                        netAdviceLabel.text =
                            "<html><body style='width:310px;color:#9E9E9E;font-family:monospace;font-size:10px'>${snap.advice()}</body></html>"
                    }
                    refreshWebDropEndpoint?.invoke(ep.host, ep.isOffline)
                }
            },
            onStatus = { setStatus(it) },
            onLinkInfo = { info ->
                SwingUtilities.invokeLater { progressLinkBadge.text = info }
            },
            onPeerConnected = { session ->
                enterConnectedSession(session)
            },
            onPeerDisconnected = { reason ->
                SwingUtilities.invokeLater {
                    setStatus(reason)
                    addSessionLog("× $reason")
                    showWirelessView()
                }
            },
            onApprovalPrompt = { peerName, sasCode, manifest ->
                var decision = false
                SwingUtilities.invokeAndWait {
                    val choice = JOptionPane.showConfirmDialog(
                        this,
                        "Incoming transfer from $peerName\n\n" +
                            "Files: ${manifest.files.size} (${DesktopTransferController.formatBytes(manifest.totalBytes)})\n" +
                            "SAS Pairing Code: ${sasCode.numeric}\n" +
                            "Words: ${sasCode.formattedWords}\n\n" +
                            "Accept this device for this session?",
                        "Confirm DROP Connection",
                        JOptionPane.YES_NO_OPTION,
                        JOptionPane.QUESTION_MESSAGE,
                    )
                    decision = (choice == JOptionPane.YES_OPTION)
                }
                decision
            },
            onProgress = { prog ->
                SwingUtilities.invokeLater {
                    cardLayout.show(cardHost, "PROGRESS")
                    val pct = (prog.fraction * 100f).toInt()
                    speedHeroLabel.text = DesktopTransferController.formatSpeed(prog.speedBytesPerSec)
                    progressBar.value = pct
                    progressFileLabel.text = truncateName(prog.currentFileName, 44)
                    progressBytesLabel.text =
                        "${DesktopTransferController.formatBytes(prog.bytesTransferred)} / " +
                            "${DesktopTransferController.formatBytes(prog.totalBytes)}  ·  $pct%  ·  " +
                            "SHA-256 ${prog.verifiedChunks}/${prog.totalChunks}"
                    if (prog.isDualBonded) {
                        progressLinkBadge.text =
                            "EXTREME TURBO · USB ${DesktopTransferController.formatSpeed(prog.wiredBytesPerSec)} + Wi-Fi ${DesktopTransferController.formatSpeed(prog.wirelessBytesPerSec)}"
                    } else if (controller.extremeTurboEnabled) {
                        progressLinkBadge.text = if (prog.wiredBytesPerSec > 0L) {
                            "USB-C CONNECTED · Wi-Fi / Hotspot NOT bonded"
                        } else {
                            "WI-FI / HOTSPOT CONNECTED · USB-C NOT connected"
                        }
                    }
                }
            },
            onCompleted = { res ->
                SwingUtilities.invokeLater {
                    val dest = if (controller.connectedPhone != null) "SESSION" else "PAIR"
                    when (res) {
                        is TransferResult.Completed -> {
                            clearErrorCard()
                            val summary = "Received ${res.totalFiles} file(s) · ${DesktopTransferController.formatSpeed(res.averageBytesPerSec)}"
                            setStatus(summary)
                            addSessionLog("↓ $summary")
                        }
                        is TransferResult.Cancelled -> {
                            setStatus("Transfer cancelled: ${res.reason}")
                            addSessionLog("× ${res.reason}")
                        }
                        is TransferResult.Failed -> {
                            showActionableError(res.message, isUsbC = controller.connectedPhone?.viaUsbC == true)
                            addSessionLog("× Interrupted: ${res.message}")
                        }
                        else -> Unit
                    }
                    cardLayout.show(cardHost, dest)
                }
            },
        )
    }

    private fun showActionableError(rawMessage: String?, isUsbC: Boolean) {
        val friendly = DropErrorTranslator.explain(rawMessage, isUsbC)
        SwingUtilities.invokeLater {
            errorCardTitle.text = friendly.title.uppercase()
            errorCardBody.text =
                "<html><body style='width:340px;color:#CCCCCC;font-family:monospace;font-size:10px'>" +
                    "${friendly.reason}<br><b style='color:#FFFFFF'>Do this:</b> ${friendly.actionHint}</body></html>"
            errorCardPanel.isVisible = true
            statusLabel.text = friendly.formatCompact()
        }
    }

    private fun clearErrorCard() {
        SwingUtilities.invokeLater { errorCardPanel.isVisible = false }
    }

    private fun refreshUsbDevicesAsync() {
        Thread(
            {
                val adb = UsbCBridge.findAdbExecutable()
                val devices = UsbCBridge.detectConnectedDevices(adb)
                val ready = adb != null && devices.isNotEmpty()
                val adbStatus = if (adb != null) "[OK] ADB tool ready" else "[REQUIRED] Install Android Platform-Tools (adb)"
                val phoneStatus = if (devices.isNotEmpty()) {
                    "[OK] USB-C Phone: " + devices.joinToString { "${it.model} (${it.serial})" }
                } else {
                    "[REQUIRED] Plug USB-C cable into PC & allow USB Debugging on phone"
                }
                SwingUtilities.invokeLater {
                    usbStatusLabel.text =
                        "<html><body style='width:380px;color:#FFFFFF;font-family:monospace;font-size:11px'>" +
                            "$adbStatus<br><br>$phoneStatus</body></html>"
                    usbConnectBtn.isEnabled = ready
                    usbConnectBtn.text = if (ready) "CONNECT 2-WAY USB-C" else "PLUG IN USB-C CABLE TO CONNECT"
                }
            },
            "drop-usb-preflight-scan",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun truncateName(name: String, maxLen: Int): String =
        if (name.length <= maxLen) name else name.take(maxLen - 1) + "…"

    private fun setStatus(msg: String) {
        SwingUtilities.invokeLater { statusLabel.text = msg }
    }

    private fun styleAsPrimary(btn: JButton) {
        btn.background = FG_WHITE
        btn.foreground = BG_BLACK
        btn.border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
    }

    private fun styleAsOutline(btn: JButton) {
        btn.background = SURFACE
        btn.foreground = FG_WHITE
        btn.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER_COL, 1),
            BorderFactory.createEmptyBorder(9, 12, 9, 12),
        )
    }

    private fun primaryButton(text: String, onClick: () -> Unit): JButton = JButton(text).apply {
        isFocusPainted = false
        font = Font(Font.SANS_SERIF, Font.BOLD, 12)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        styleAsPrimary(this)
        addActionListener { onClick() }
    }

    private fun outlineButton(text: String, onClick: () -> Unit): JButton = JButton(text).apply {
        isFocusPainted = false
        font = Font(Font.SANS_SERIF, Font.BOLD, 12)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        styleAsOutline(this)
        addActionListener { onClick() }
    }
}

private class TurboRingSwingPanel : JPanel() {
    @Volatile
    var active: Boolean = true
    private var phase: Float = 0.2f

    init {
        background = SURFACE
        javax.swing.Timer(45) {
            if (isShowing && active) {
                phase += 0.03f
                if (phase >= 1f) phase = 0.15f
                repaint()
            }
        }.start()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val cx = width / 2
        val cy = height / 2
        val maxR = (minOf(width, height) / 2) - 4
        g2.color = Color(255, 255, 255, 65)
        g2.drawOval(cx - maxR, cy - maxR, maxR * 2, maxR * 2)
        if (active) {
            val r1 = (maxR * phase).toInt()
            val a1 = ((1f - phase) * 230).toInt().coerceIn(0, 255)
            g2.color = Color(255, 255, 255, a1)
            g2.drawOval(cx - r1, cy - r1, r1 * 2, r1 * 2)

            val p2 = (phase + 0.5f) % 1f
            val r2 = (maxR * p2).toInt()
            val a2 = ((1f - p2) * 180).toInt().coerceIn(0, 255)
            g2.color = Color(255, 255, 255, a2)
            g2.drawOval(cx - r2, cy - r2, r2 * 2, r2 * 2)
        }
        val core = (maxR * 0.24f).toInt()
        g2.color = FG_WHITE
        g2.fillOval(cx - core, cy - core, core * 2, core * 2)
    }
}

private class QrSwingPanel : JPanel() {
    private var matrix: QrMatrixEncoder.QrMatrix? = null

    init {
        background = Color.WHITE
        border = BorderFactory.createLineBorder(Color.WHITE, 12)
    }

    fun setPayload(uri: String) {
        matrix = runCatching { QrMatrixEncoder.encode(uri) }.getOrNull()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val m = matrix ?: return
        val g2 = g as Graphics2D
        val pad = 14
        val avail = (minOf(width, height) - pad * 2).coerceAtLeast(1)
        val cell = avail.toFloat() / m.size.toFloat()
        val ox = (width - cell * m.size) / 2f
        val oy = (height - cell * m.size) / 2f
        g2.color = Color.BLACK
        for (y in 0 until m.size) {
            for (x in 0 until m.size) {
                if (m.get(x, y)) {
                    g2.fillRect(
                        (ox + x * cell).toInt(),
                        (oy + y * cell).toInt(),
                        (cell + 0.9f).toInt(),
                        (cell + 0.9f).toInt(),
                    )
                }
            }
        }
    }
}

/** Renders the official DROP sweeping-D + gradient dual-arrow logo into any Graphics2D. */
private fun paintDropLogo(g2: Graphics2D, width: Int, height: Int, withRoundedBg: Boolean = false) {
    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    val s = minOf(width, height) / 108.0
    g2.scale(s, s)

    if (withRoundedBg) {
        g2.color = BG_BLACK
        g2.fillRoundRect(0, 0, 108, 108, 24, 24)
    }

    g2.color = FG_WHITE
    val d = Path2D.Double().apply {
        moveTo(29.0, 18.0)
        curveTo(27.0, 18.0, 26.0, 20.2, 27.2, 22.0)
        lineTo(32.5, 30.0)
        curveTo(33.4, 31.3, 34.8, 32.0, 36.4, 32.0)
        lineTo(54.0, 32.0)
        curveTo(66.5, 32.0, 73.0, 41.2, 73.0, 54.0)
        curveTo(73.0, 66.8, 66.5, 76.0, 54.0, 76.0)
        lineTo(34.5, 76.0)
        curveTo(32.8, 76.0, 31.3, 76.8, 30.4, 78.2)
        lineTo(25.2, 86.0)
        curveTo(24.0, 87.8, 25.2, 90.0, 27.4, 90.0)
        lineTo(55.0, 90.0)
        curveTo(76.5, 90.0, 88.0, 75.5, 88.0, 54.0)
        curveTo(88.0, 32.5, 76.5, 18.0, 55.0, 18.0)
        closePath()
    }
    g2.fill(d)

    g2.paint = GradientPaint(20f, 44f, Color(0x666666), 64f, 44f, FG_WHITE)
    val topArrow = Path2D.Double().apply {
        moveTo(20.0, 51.5)
        curveTo(21.8, 43.5, 26.2, 39.0, 33.0, 39.0)
        lineTo(49.5, 39.0)
        lineTo(49.5, 34.2)
        curveTo(49.5, 33.0, 50.9, 32.3, 51.8, 33.1)
        lineTo(63.2, 43.0)
        curveTo(64.0, 43.7, 64.0, 44.9, 63.2, 45.6)
        lineTo(51.8, 55.1)
        curveTo(50.9, 55.9, 49.5, 55.2, 49.5, 54.0)
        lineTo(49.5, 49.0)
        lineTo(30.5, 49.0)
        curveTo(26.0, 49.0, 22.8, 50.0, 20.0, 51.5)
        closePath()
    }
    g2.fill(topArrow)

    g2.paint = GradientPaint(67f, 64f, Color(0x666666), 22f, 64f, FG_WHITE)
    val botArrow = Path2D.Double().apply {
        moveTo(66.5, 57.0)
        curveTo(64.7, 64.8, 60.2, 69.0, 53.5, 69.0)
        lineTo(37.0, 69.0)
        lineTo(37.0, 73.8)
        curveTo(37.0, 75.0, 35.6, 75.7, 34.7, 74.9)
        lineTo(23.3, 65.0)
        curveTo(22.5, 64.3, 22.5, 63.1, 23.3, 62.4)
        lineTo(34.7, 52.9)
        curveTo(35.6, 52.1, 37.0, 52.8, 37.0, 54.0)
        lineTo(37.0, 59.0)
        lineTo(56.0, 59.0)
        curveTo(60.5, 59.0, 63.7, 58.2, 66.5, 57.0)
        closePath()
    }
    g2.fill(botArrow)
}

private fun renderDropLogoImage(sizePx: Int): BufferedImage {
    val img = BufferedImage(sizePx, sizePx, BufferedImage.TYPE_INT_ARGB)
    val g2 = img.createGraphics()
    paintDropLogo(g2, sizePx, sizePx, withRoundedBg = true)
    g2.dispose()
    return img
}

/** Official DROP sweeping-D vector mark rendered natively in Java2D. */
private class DropLogoPanel : JPanel() {
    init {
        background = BG_BLACK
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        paintDropLogo(g as Graphics2D, width, height, withRoundedBg = false)
    }
}
