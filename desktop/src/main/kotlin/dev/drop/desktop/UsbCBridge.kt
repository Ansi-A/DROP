package dev.drop.desktop

import java.io.File
import java.util.concurrent.TimeUnit

data class UsbDeviceInfo(
    val serial: String,
    val model: String,
)

/**
 * 1-click USB-C Cable Turbo bridge using standard Android `adb forward` / `adb reverse`.
 *
 * - Uses separate tunnel ports (`44590` Phone->PC, `44591` PC->Phone) to prevent localhost self-loopback.
 * - Scopes tunnel removal strictly to DROP's own ports (NEVER `--remove-all`).
 * - Supports multi-device hosts via `-s <serial>`.
 */
object UsbCBridge {

    const val USB_PORT = 44589

    /** Phone connects to 127.0.0.1:44590 -> adb reverse -> PC's listener on 44589. */
    const val USB_PHONE_TO_PC_PORT = 44590

    /** PC connects to 127.0.0.1:44591 -> adb forward -> Phone's listener on 44589. */
    const val USB_PC_TO_PHONE_PORT = 44591

    @Volatile
    private var activeSerial: String? = null

    fun findAdbExecutable(): String? {
        val home = System.getProperty("user.home").orEmpty()
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val exe = if (isWin) "adb.exe" else "adb"
        val candidates = listOf(
            File(home, "Android/Sdk/platform-tools/$exe"),
            File(home, "Library/Android/sdk/platform-tools/$exe"),
            File(System.getenv("LOCALAPPDATA").orEmpty(), "Android/Sdk/platform-tools/$exe"),
            File("/usr/bin/$exe"),
            File("/usr/local/bin/$exe"),
        )
        candidates.firstOrNull { it.exists() && it.canExecute() }?.let { return it.absolutePath }
        val probe = runCommand(listOf(exe, "version"))
        return if (probe.first == 0) exe else null
    }

    fun detectConnectedDevices(adbPath: String? = findAdbExecutable()): List<UsbDeviceInfo> {
        val adb = adbPath ?: return emptyList()
        val (code, out) = runCommand(listOf(adb, "devices", "-l"))
        if (code != 0) return emptyList()
        return parseAdbDevicesOutput(out)
    }

    fun parseAdbDevicesOutput(output: String): List<UsbDeviceInfo> {
        val devices = mutableListOf<UsbDeviceInfo>()
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("List of devices")) return@forEach
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size >= 2 && parts[1] == "device") {
                val serial = parts[0]
                val modelToken = parts.firstOrNull { it.startsWith("model:") }?.removePrefix("model:")
                val model = modelToken?.replace('_', ' ') ?: serial
                devices += UsbDeviceInfo(serial = serial, model = model)
            }
        }
        return devices
    }

    fun buildForwardCommand(
        adb: String,
        serial: String?,
        localPcPort: Int = USB_PC_TO_PHONE_PORT,
        remotePhonePort: Int = USB_PORT,
    ): List<String> = buildList {
        add(adb)
        if (!serial.isNullOrBlank()) {
            add("-s")
            add(serial)
        }
        add("forward")
        add("tcp:$localPcPort")
        add("tcp:$remotePhonePort")
    }

    fun buildReverseCommand(
        adb: String,
        serial: String?,
        remotePhonePort: Int = USB_PHONE_TO_PC_PORT,
        localPcPort: Int = USB_PORT,
    ): List<String> = buildList {
        add(adb)
        if (!serial.isNullOrBlank()) {
            add("-s")
            add(serial)
        }
        add("reverse")
        add("tcp:$remotePhonePort")
        add("tcp:$localPcPort")
    }

    fun buildRemoveForwardCommand(
        adb: String,
        serial: String?,
        localPcPort: Int = USB_PC_TO_PHONE_PORT,
    ): List<String> = buildList {
        add(adb)
        if (!serial.isNullOrBlank()) {
            add("-s")
            add(serial)
        }
        add("forward")
        add("--remove")
        add("tcp:$localPcPort")
    }

    fun buildRemoveReverseCommand(
        adb: String,
        serial: String?,
        remotePhonePort: Int = USB_PHONE_TO_PC_PORT,
    ): List<String> = buildList {
        add(adb)
        if (!serial.isNullOrBlank()) {
            add("-s")
            add(serial)
        }
        add("reverse")
        add("--remove")
        add("tcp:$remotePhonePort")
    }

    private fun resolveTargetSerial(adb: String, requestedSerial: String?): Pair<String?, String?> {
        if (!requestedSerial.isNullOrBlank()) return requestedSerial to null
        val devices = detectConnectedDevices(adb)
        return when (devices.size) {
            0 -> null to "No USB-C phone detected (enable USB Debugging and unlock your phone)."
            1 -> devices[0].serial to null
            else -> null to "Multiple ADB devices detected (${devices.joinToString { it.serial }}). Disconnect extra devices or select one."
        }
    }

    fun enableForwardPcToPhone(
        localPcPort: Int = USB_PC_TO_PHONE_PORT,
        remotePhonePort: Int = USB_PORT,
        serial: String? = null,
        adbPath: String? = findAdbExecutable(),
    ): Pair<Boolean, String> {
        val adb = adbPath ?: return false to "ADB not found. Install Android Platform-Tools to use USB-C mode."
        val (targetSerial, err) = resolveTargetSerial(adb, serial)
        if (err != null) return false to err
        activeSerial = targetSerial
        val (code, out) = runCommand(buildForwardCommand(adb, targetSerial, localPcPort, remotePhonePort))
        return if (code == 0) {
            true to "PC->Phone USB-C ready ($localPcPort->$remotePhonePort)"
        } else {
            false to out.ifBlank { "adb forward failed" }
        }
    }

    fun enableReversePhoneToPc(
        remotePhonePort: Int = USB_PHONE_TO_PC_PORT,
        localPcPort: Int = USB_PORT,
        serial: String? = null,
        adbPath: String? = findAdbExecutable(),
    ): Pair<Boolean, String> {
        val adb = adbPath ?: return false to "ADB not found. Install Android Platform-Tools to use USB-C mode."
        val (targetSerial, err) = resolveTargetSerial(adb, serial)
        if (err != null) return false to err
        activeSerial = targetSerial
        val (code, out) = runCommand(buildReverseCommand(adb, targetSerial, remotePhonePort, localPcPort))
        return if (code == 0) {
            true to "Phone->PC USB-C ready ($remotePhonePort->$localPcPort)"
        } else {
            false to out.ifBlank { "adb reverse failed" }
        }
    }

    /**
     * AUD-HIGH-02: Removes ONLY DROP's own port mappings (`44591` forward, `44590` reverse).
     * Never invokes `--remove-all`, preserving all unrelated developer/app ADB tunnels.
     */
    fun clearTunnels(serial: String? = activeSerial, adbPath: String? = findAdbExecutable()) {
        val adb = adbPath ?: return
        runCommand(buildRemoveForwardCommand(adb, serial, USB_PC_TO_PHONE_PORT))
        runCommand(buildRemoveReverseCommand(adb, serial, USB_PHONE_TO_PC_PORT))
        activeSerial = null
    }

    private fun runCommand(cmd: List<String>): Pair<Int, String> = try {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val finished = proc.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            -1 to "Command timed out"
        } else {
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.exitValue() to out
        }
    } catch (t: Throwable) {
        -1 to (t.message ?: "Unable to run ${cmd.firstOrNull()}")
    }
}
