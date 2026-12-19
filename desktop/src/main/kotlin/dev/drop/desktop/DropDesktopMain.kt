package dev.drop.desktop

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
import java.io.File
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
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

    private val statusLabel = JLabel("Ready · Offline · 6L TLS 1.3 · Zero Tracking").apply {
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

    // Nav mode buttons (only 2 clean modes: Wi-Fi/Hotspot & USB-C)
    private lateinit var wirelessTabBtn: JButton
    private lateinit var usbTabBtn: JButton

    // QR Pair panel
    private val qrPanel = QrSwingPanel()
    private val recvEndpointLabel = JLabel("Starting TLS 1.3…").apply {
        foreground = FG_MUTED
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        horizontalAlignment = SwingConstants.CENTER
    }

    // Unified 2-Way Connected Session panel
    private val sessionPeerTitle = JLabel("CONNECTED").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.BOLD, 15)
    }
    private val sessionPeerMeta = JLabel("2-Way Live · 6L TLS 1.3").apply {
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
    private val progressLinkBadge = JLabel("6L TLS 1.3").apply {
        foreground = FG_WHITE
        background = SURFACE
        isOpaque = true
        font = Font(Font.MONOSPACED, Font.PLAIN, 11)
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(BORDER_COL, 1),
            BorderFactory.createEmptyBorder(6, 10, 6, 10),
        )
    }

    // USB-C panel
    private val usbStatusLabel = JLabel("Plug in your Android phone via USB-C and click Connect.").apply {
        foreground = FG_WHITE
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
    }

    init {
        defaultCloseOperation = WindowConstants.EXIT_ON_CLOSE
        minimumSize = Dimension(480, 680)
        size = Dimension(500, 710)
        setLocationRelativeTo(null)
        contentPane.background = BG_BLACK
        layout = BorderLayout()

        add(buildHeader(), BorderLayout.NORTH)

        cardHost.add(buildPairQrPanel(), "PAIR")
        cardHost.add(buildConnectedSessionPanel(), "SESSION")
        cardHost.add(buildUsbPanel(), "USB")
        cardHost.add(buildProgressPanel(), "PROGRESS")
        add(cardHost, BorderLayout.CENTER)
        add(buildStatusBar(), BorderLayout.SOUTH)

        startReceiverMode()
        showWirelessView()

        Runtime.getRuntime().addShutdownHook(Thread {
            controller.stopReceiving()
            UsbCBridge.clearTunnels()
        })
    }

    private fun buildHeader(): JPanel {
        val outer = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(16, 20, 10, 20)
        }

        val brandRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply { background = BG_BLACK }
        brandRow.add(DropLogoPanel().apply { preferredSize = Dimension(32, 32) })
        val titleCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
        }
        titleCol.add(JLabel("DROP").apply {
            foreground = FG_WHITE
            font = Font(Font.SANS_SERIF, Font.BOLD, 22)
        })
        titleCol.add(JLabel("OFFLINE · DIRECT · 2-WAY").apply {
            foreground = FG_MUTED
            font = Font(Font.MONOSPACED, Font.PLAIN, 10)
        })
        brandRow.add(titleCol)

        val infoBtn = outlineButton("i") {
            JOptionPane.showMessageDialog(
                this,
                "DROP Desktop (Windows · Linux · macOS)\n\n" +
                    "• 100% Offline, zero analytics, zero ads, open source.\n" +
                    "• For max wireless speed (20–40+ MB/s): turn on Mobile Hotspot\n" +
                    "  on your phone and connect this PC to it.\n" +
                    "• Scan once -> send & receive both ways seamlessly.\n" +
                    "• Files save to: ${controller.receiveDir.absolutePath}",
                "About DROP",
                JOptionPane.INFORMATION_MESSAGE,
            )
        }.apply { preferredSize = Dimension(36, 32) }

        val topRow = JPanel(BorderLayout()).apply {
            background = BG_BLACK
            maximumSize = Dimension(Integer.MAX_VALUE, 40)
        }
        topRow.add(brandRow, BorderLayout.WEST)
        topRow.add(infoBtn, BorderLayout.EAST)

        // Clean Live Network / Hotspot Banner
        val netBanner = JPanel(BorderLayout(10, 0)).apply {
            background = SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER_COL, 1),
                BorderFactory.createEmptyBorder(9, 12, 9, 10),
            )
            maximumSize = Dimension(Integer.MAX_VALUE, 74)
        }
        val netTextCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = SURFACE
        }
        netTextCol.add(netHeadlineLabel)
        netTextCol.add(Box.createVerticalStrut(3))
        netTextCol.add(netAdviceLabel)

        val switchNetBtn = outlineButton("Wi-Fi") {
            val opened = controller.openOsWifiSettings()
            setStatus(
                if (opened) "Connect to your phone's Mobile Hotspot — QR updates automatically" else "Open your OS Wi-Fi menu and connect to your phone's Hotspot",
            )
        }
        netBanner.add(netTextCol, BorderLayout.CENTER)
        netBanner.add(switchNetBtn, BorderLayout.EAST)

        // Only 2 clean mode tabs
        wirelessTabBtn = primaryButton("WI-FI / HOTSPOT") { showWirelessView() }
        usbTabBtn = outlineButton("USB-C CABLE") {
            refreshUsbDevices()
            setActiveTab(wireless = false)
            cardLayout.show(cardHost, "USB")
        }
        val navRow = JPanel(GridLayout(1, 2, 10, 0)).apply {
            background = BG_BLACK
            maximumSize = Dimension(Integer.MAX_VALUE, 38)
        }
        navRow.add(wirelessTabBtn)
        navRow.add(usbTabBtn)

        outer.add(topRow)
        outer.add(Box.createVerticalStrut(12))
        outer.add(netBanner)
        outer.add(Box.createVerticalStrut(10))
        outer.add(navRow)
        return outer
    }

    private fun setActiveTab(wireless: Boolean) {
        if (wireless) {
            styleAsPrimary(wirelessTabBtn)
            styleAsOutline(usbTabBtn)
        } else {
            styleAsOutline(wirelessTabBtn)
            styleAsPrimary(usbTabBtn)
        }
    }

    private fun showWirelessView() {
        setActiveTab(wireless = true)
        if (controller.connectedPhone != null) {
            cardLayout.show(cardHost, "SESSION")
        } else {
            cardLayout.show(cardHost, "PAIR")
        }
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

        qrPanel.apply {
            preferredSize = Dimension(250, 250)
            maximumSize = Dimension(250, 250)
            alignmentX = CENTER_ALIGNMENT
        }
        recvEndpointLabel.alignmentX = CENTER_ALIGNMENT

        val openFolderBtn = outlineButton("Open Downloads/DROP") {
            controller.openReceiveFolder()
        }.apply {
            maximumSize = Dimension(250, 40)
            alignmentX = CENTER_ALIGNMENT
        }

        panel.add(Box.createVerticalStrut(6))
        panel.add(hint)
        panel.add(Box.createVerticalStrut(16))
        panel.add(qrPanel)
        panel.add(Box.createVerticalStrut(14))
        panel.add(recvEndpointLabel)
        panel.add(Box.createVerticalStrut(20))
        panel.add(openFolderBtn)
        panel.add(Box.createVerticalGlue())
        return panel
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
        }
        peerCard.add(peerCol, BorderLayout.CENTER)
        peerCard.add(pairNewBtn, BorderLayout.EAST)

        // Interactive Drop + Click Zone for effortless PC -> Phone sending
        val dropZone = JPanel(BorderLayout()).apply {
            background = SURFACE_HI
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createDashedBorder(FG_MUTED, 6f, 4f),
                BorderFactory.createEmptyBorder(30, 18, 30, 18),
            )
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
                            sendDirectlyToConnectedPhone(dropped.filter { it.isFile })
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

        val connectBtn = primaryButton("CONNECT 2-WAY USB-C") {
            val devices = UsbCBridge.detectConnectedDevices()
            val (ok1, m1) = UsbCBridge.enableForwardPcToPhone()
            val (ok2, m2) = UsbCBridge.enableReversePhoneToPc()
            usbStatusLabel.text = "<html><body style='color:#FFFFFF;font-family:monospace'>" +
                "$m1<br>$m2</body></html>"
            setStatus(if (ok1 && ok2) "USB-C 2-Way Turbo active" else "$m1 | $m2")
            if (ok1 && ok2) {
                val phoneName = devices.firstOrNull()?.model ?: "USB-C Phone"
                val session = DesktopTransferController.ConnectedPhoneSession(
                    deviceName = phoneName,
                    host = "127.0.0.1",
                    port = UsbCBridge.USB_PORT,
                    viaUsbC = true,
                    tlsProtocol = "TLSv1.3",
                )
                enterConnectedSession(session)
                addSessionLog("USB-C 2-Way ready with $phoneName")
            }
        }.apply {
            maximumSize = Dimension(440, 48)
            alignmentX = LEFT_ALIGNMENT
        }

        val detectBtn = outlineButton("Re-scan USB-C") { refreshUsbDevices() }.apply {
            maximumSize = Dimension(440, 42)
            alignmentX = LEFT_ALIGNMENT
        }

        panel.add(title)
        panel.add(Box.createVerticalStrut(10))
        panel.add(desc)
        panel.add(Box.createVerticalStrut(20))
        panel.add(usbStatusLabel)
        panel.add(Box.createVerticalStrut(20))
        panel.add(connectBtn)
        panel.add(Box.createVerticalStrut(10))
        panel.add(detectBtn)
        panel.add(Box.createVerticalGlue())
        return panel
    }

    private fun buildProgressPanel(): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_BLACK
            border = BorderFactory.createEmptyBorder(30, 28, 24, 28)
        }
        speedHeroLabel.alignmentX = LEFT_ALIGNMENT
        progressBar.alignmentX = LEFT_ALIGNMENT
        progressFileLabel.alignmentX = LEFT_ALIGNMENT
        progressBytesLabel.alignmentX = LEFT_ALIGNMENT
        progressLinkBadge.alignmentX = LEFT_ALIGNMENT

        val cancelBtn = outlineButton("CANCEL") {
            controller.cancelActiveTransfer()
            showWirelessView()
        }.apply {
            maximumSize = Dimension(440, 44)
            alignmentX = LEFT_ALIGNMENT
        }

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
            sessionPeerMeta.text = "$linkText · 2-Way Ready · 6L ${session.tlsProtocol}"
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
            isMultipleMode = true
            isVisible = true
        }
        val chosen = fd.files?.toList().orEmpty()
        if (chosen.isNotEmpty()) {
            sendDirectlyToConnectedPhone(chosen)
        }
    }

    private fun sendDirectlyToConnectedPhone(files: List<File>) {
        val peer = controller.connectedPhone
        if (peer == null) {
            setStatus("Scan QR on your phone (or connect USB-C) first.")
            return
        }
        cardLayout.show(cardHost, "PROGRESS")
        speedHeroLabel.text = "Connecting…"
        progressBar.value = 0
        progressFileLabel.text = "Sending ${files.size} file(s) to ${peer.deviceName}…"
        progressBytesLabel.text = ""
        progressLinkBadge.text = if (peer.viaUsbC) "USB-C Cable · 6L TLS 1.3" else "${peer.host} · 6L TLS 1.3"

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
                }
            },
            onFinished = { res ->
                SwingUtilities.invokeLater {
                    when (res) {
                        is TransferResult.Completed -> {
                            val summary = "Sent ${res.totalFiles} file(s) · ${DesktopTransferController.formatSpeed(res.averageBytesPerSec)}"
                            setStatus(summary)
                            addSessionLog("↑ $summary")
                        }
                        is TransferResult.Cancelled -> {
                            setStatus("Cancelled: ${res.reason}")
                            addSessionLog("× ${res.reason}")
                        }
                        is TransferResult.Failed -> {
                            setStatus("Send failed: ${res.message}")
                            addSessionLog("× Send failed: ${res.message}")
                        }
                        else -> Unit
                    }
                    cardLayout.show(cardHost, "SESSION")
                }
            },
        )
    }

    private fun startReceiverMode() {
        controller.startReceiving(
            onEndpointReady = { ep ->
                SwingUtilities.invokeLater {
                    qrPanel.setPayload(ep.bootstrapUri)
                    recvEndpointLabel.text = "${ep.host}:${ep.port}  ·  ${controller.deviceName}"
                    ep.network?.let { snap ->
                        netHeadlineLabel.text = snap.headline()
                        netAdviceLabel.text =
                            "<html><body style='width:310px;color:#9E9E9E;font-family:monospace;font-size:10px'>${snap.advice()}</body></html>"
                    }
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
                }
            },
            onCompleted = { res ->
                SwingUtilities.invokeLater {
                    val dest = if (controller.connectedPhone != null) "SESSION" else "PAIR"
                    when (res) {
                        is TransferResult.Completed -> {
                            val summary = "Received ${res.totalFiles} file(s) · ${DesktopTransferController.formatSpeed(res.averageBytesPerSec)}"
                            setStatus(summary)
                            addSessionLog("↓ $summary")
                        }
                        is TransferResult.Cancelled -> {
                            setStatus("Transfer cancelled: ${res.reason}")
                            addSessionLog("× ${res.reason}")
                        }
                        is TransferResult.Failed -> {
                            setStatus("Interrupted: ${res.message}")
                            addSessionLog("× Interrupted: ${res.message}")
                        }
                        else -> Unit
                    }
                    cardLayout.show(cardHost, dest)
                }
            },
        )
    }

    private fun refreshUsbDevices() {
        val devices = UsbCBridge.detectConnectedDevices()
        if (devices.isEmpty()) {
            usbStatusLabel.text = "No USB-C phone detected (enable USB Debugging on phone)."
        } else {
            usbStatusLabel.text = "Ready: " + devices.joinToString { "${it.model} (${it.serial})" }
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

/** Official DROP sweeping-D vector mark rendered natively in Java2D. */
private class DropLogoPanel : JPanel() {
    init {
        background = BG_BLACK
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val s = minOf(width, height) / 108.0
        g2.scale(s, s)
        g2.color = FG_WHITE

        val d = Path2D.Double().apply {
            moveTo(28.0, 23.0)
            curveTo(26.0, 23.0, 25.0, 25.0, 26.0, 27.0)
            lineTo(30.0, 33.0)
            curveTo(31.0, 34.0, 32.0, 35.0, 34.0, 35.0)
            lineTo(55.0, 35.0)
            curveTo(66.0, 35.0, 72.0, 43.0, 72.0, 54.0)
            curveTo(72.0, 65.0, 66.0, 73.0, 55.0, 73.0)
            lineTo(32.0, 73.0)
            curveTo(30.0, 73.0, 29.0, 74.0, 28.0, 76.0)
            lineTo(24.0, 82.0)
            curveTo(23.0, 84.0, 24.0, 86.0, 26.0, 86.0)
            lineTo(56.0, 86.0)
            curveTo(75.0, 86.0, 85.0, 73.0, 85.0, 54.0)
            curveTo(85.0, 35.0, 75.0, 23.0, 56.0, 23.0)
            closePath()
        }
        g2.fill(d)

        val topArrow = Path2D.Double().apply {
            moveTo(21.0, 51.0)
            curveTo(23.0, 44.0, 27.0, 40.0, 33.0, 40.0)
            lineTo(51.0, 40.0)
            lineTo(51.0, 35.5)
            curveTo(51.0, 34.4, 52.3, 33.8, 53.1, 34.5)
            lineTo(63.5, 43.5)
            curveTo(64.2, 44.1, 64.2, 45.2, 63.5, 45.8)
            lineTo(53.1, 54.5)
            curveTo(52.3, 55.2, 51.0, 54.6, 51.0, 53.5)
            lineTo(51.0, 49.0)
            lineTo(30.0, 49.0)
            curveTo(26.0, 49.0, 23.5, 50.0, 21.0, 51.0)
            closePath()
        }
        g2.fill(topArrow)

        val botArrow = Path2D.Double().apply {
            moveTo(65.0, 58.0)
            curveTo(63.0, 64.0, 59.0, 67.0, 53.0, 67.0)
            lineTo(35.0, 67.0)
            lineTo(35.0, 71.5)
            curveTo(35.0, 72.6, 33.7, 73.2, 32.9, 72.5)
            lineTo(22.5, 63.5)
            curveTo(21.8, 62.9, 21.8, 61.8, 22.5, 61.2)
            lineTo(32.9, 52.5)
            curveTo(33.7, 51.8, 35.0, 52.4, 35.0, 53.5)
            lineTo(35.0, 58.0)
            lineTo(56.0, 58.0)
            curveTo(60.0, 58.0, 62.5, 57.5, 65.0, 58.0)
            closePath()
        }
        g2.fill(botArrow)
    }
}
