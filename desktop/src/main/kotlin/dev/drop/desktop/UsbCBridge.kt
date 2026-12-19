package dev.drop.desktop

import java.io.File
import java.util.concurrent.TimeUnit

data class UsbDeviceInfo(
    val serial: String,
    val model: String,
)

/**
 * 1-click USB-C Cable Turbo bridge using standard Android `adb forward` / `adb reverse`.
 * Routes DROP's exact 6-lane TLS 1.3 sockets straight over the USB-C cable (100-400+ MB/s,
 * works with Wi-Fi completely turned off).
 */
object UsbCBridge {

    const val USB_PORT = 44589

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
        // Fallback to PATH lookup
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

    /**
     * Enables PC -> Phone USB-C tunnel (`adb forward tcp:port tcp:port`).
     * PC then connects to `127.0.0.1:port`.
     */
    fun enableForwardPcToPhone(port: Int = USB_PORT, adbPath: String? = findAdbExecutable()): Pair<Boolean, String> {
        val adb = adbPath ?: return false to "ADB not found. Install Android Platform-Tools to use USB-C mode."
        val (code, out) = runCommand(listOf(adb, "forward", "tcp:$port", "tcp:$port"))
        return if (code == 0) true to "USB-C PC->Phone tunnel active (port $port)" else false to out.ifBlank { "adb forward failed" }
    }

    /**
     * Enables Phone -> PC USB-C tunnel (`adb reverse tcp:port tcp:port`).
     * Phone then connects to `127.0.0.1:port` (via PC USB mode) to send straight to PC.
     */
    fun enableReversePhoneToPc(port: Int = USB_PORT, adbPath: String? = findAdbExecutable()): Pair<Boolean, String> {
        val adb = adbPath ?: return false to "ADB not found. Install Android Platform-Tools to use USB-C mode."
        val (code, out) = runCommand(listOf(adb, "reverse", "tcp:$port", "tcp:$port"))
        return if (code == 0) true to "USB-C Phone->PC tunnel active (port $port)" else false to out.ifBlank { "adb reverse failed" }
    }

    fun clearTunnels(adbPath: String? = findAdbExecutable()) {
        val adb = adbPath ?: return
        runCommand(listOf(adb, "forward", "--remove-all"))
        runCommand(listOf(adb, "reverse", "--remove-all"))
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
