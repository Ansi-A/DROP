package dev.drop.app.transfer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-dependency, 100% offline embedded local HTTP server ("WebDrop") for sharing files
 * with any iPhone, iPad, or laptop browser without installing DROP.
 *
 * Security & Memory:
 * - Protected by a 16-character cryptographic session token in the URL path (`/<token>`).
 * - Streams downloads and uploads in 64 KiB chunks (zero OOM on multi-GB files).
 * - Uses [SafeFileNaming.resolveTargetFile] so uploaded filenames cannot escape [receiveDir].
 * - Zero external CDN links; the entire monochrome HTML/JS UI is embedded inline.
 */
class WebDropServer(
    private val deviceName: String,
    private val receiveDir: File,
    private val onEvent: (String) -> Unit = {},
    private val onFileUploaded: (File) -> Unit = {},
    private val uploadTargetFactory: ((rawName: String, contentLength: Long, uploadId: Int) -> Pair<String, WritableFileHandle>)? = null,
    private val onFileUploadedPath: (String) -> Unit = {},
    private val onStateChanged: (WebDropStateSnapshot) -> Unit = {},
) {
    enum class WebDropPhase {
        STOPPED,
        WAITING_FOR_BROWSER,
        BROWSER_CONNECTED,
        UPLOADING,
        DOWNLOADING,
        COMPLETED,
        ERROR,
    }

    data class WebDropTransferProgress(
        val direction: String,
        val fileName: String,
        val bytesTransferred: Long,
        val totalBytes: Long,
    ) {
        val percent: Int
            get() = if (totalBytes <= 0L) 100 else ((bytesTransferred * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    data class WebDropStateSnapshot(
        val phase: WebDropPhase = WebDropPhase.STOPPED,
        val activeBrowsers: Int = 0,
        val sharedFileCount: Int = 0,
        val activeTransfer: WebDropTransferProgress? = null,
        val recentEvents: List<String> = emptyList(),
    )

    private val sharedFiles = CopyOnWriteArrayList<OutgoingFileSpec>()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val uploadSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val publishLock = Any()
    private val activeClients = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val recentEvents = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private val pinFailures = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private val workerPool = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "drop-webdrop-worker").apply { isDaemon = true }
    }

    val sessionToken: String = generateToken()
    val sessionPin: String = generatePin()
    val formattedPin: String get() = "${sessionPin.substring(0, 3)} ${sessionPin.substring(3, 6)}"
    val port: Int get() = serverSocket?.localPort ?: 0

    fun setSharedFiles(files: List<OutgoingFileSpec>) {
        sharedFiles.clear()
        sharedFiles.addAll(files)
        if (running.get()) {
            emitState()
        }
    }

    fun currentSnapshot(): WebDropStateSnapshot {
        pruneStaleClients()
        val browsers = activeClients.size
        val phase = when {
            !running.get() -> WebDropPhase.STOPPED
            browsers > 0 -> WebDropPhase.BROWSER_CONNECTED
            else -> WebDropPhase.WAITING_FOR_BROWSER
        }
        return WebDropStateSnapshot(
            phase = phase,
            activeBrowsers = browsers,
            sharedFileCount = sharedFiles.size,
            activeTransfer = null,
            recentEvents = recentEvents.toList(),
        )
    }

    private fun recordEvent(msg: String) {
        recentEvents.addFirst(msg)
        while (recentEvents.size > 12) recentEvents.pollLast()
        onEvent(msg)
    }

    private fun pruneStaleClients() {
        val cutoff = System.currentTimeMillis() - 15_000L
        activeClients.entries.removeIf { it.value < cutoff }
    }

    private fun touchClient(socket: Socket, query: String) {
        val cid = query.split('&')
            .firstOrNull { it.startsWith("cid=") }
            ?.removePrefix("cid=")
            ?.take(32)
            ?.ifBlank { null }
        val key = cid ?: (socket.inetAddress?.hostAddress ?: "browser")
        activeClients[key] = System.currentTimeMillis()
        pruneStaleClients()
    }

    private fun emitState(
        phaseOverride: WebDropPhase? = null,
        transfer: WebDropTransferProgress? = null,
    ) {
        pruneStaleClients()
        val browsers = activeClients.size
        val phase = phaseOverride ?: when {
            !running.get() -> WebDropPhase.STOPPED
            browsers > 0 -> WebDropPhase.BROWSER_CONNECTED
            else -> WebDropPhase.WAITING_FOR_BROWSER
        }
        onStateChanged(
            WebDropStateSnapshot(
                phase = phase,
                activeBrowsers = browsers,
                sharedFileCount = sharedFiles.size,
                activeTransfer = transfer,
                recentEvents = recentEvents.toList(),
            ),
        )
    }

    /**
     * Binds preferred human-friendly port `8080` (falling back to `8081`, `8888`, or ephemeral `0`
     * if occupied) so laptop users can type `<ip>:8080` easily and avoid strict ephemeral-port firewalls.
     */
    fun startPreferred(): Int {
        for (candidate in PREFERRED_PORTS) {
            val bound = runCatching { start(candidate) }.getOrNull()
            if (bound != null && bound > 0) return bound
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
        return start(0)
    }

    fun start(bindPort: Int = 0): Int {
        if (running.getAndSet(true)) return port
        if (uploadTargetFactory == null) {
            receiveDir.mkdirs()
        }
        val ss = ServerSocket().apply {
            reuseAddress = true
            runCatching { receiveBufferSize = 1024 * 1024 }
            bind(InetSocketAddress(bindPort))
        }
        serverSocket = ss
        Thread(
            {
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    workerPool.execute {
                        try {
                            handleClient(client)
                        } catch (_: java.net.SocketTimeoutException) {
                            // Normal idle browser preconnect socket timeout — ignore quietly.
                        } catch (_: java.io.IOException) {
                            // Client closed connection abruptly — already handled safely.
                        } catch (t: Throwable) {
                            // Never allow an uncaught worker exception to crash AndroidRuntime.
                            recordEvent("× WebDrop worker error: ${t.message ?: t.javaClass.simpleName}")
                            emitState()
                        }
                    }
                }
            },
            "drop-webdrop-accept",
        ).apply {
            isDaemon = true
            start()
        }
        recordEvent("WebDrop listening on port ${ss.localPort} (waiting for browser)")
        emitState(WebDropPhase.WAITING_FOR_BROWSER)
        return ss.localPort
    }

    fun buildUrl(localHost: String): String = "http://$localHost:$port/$sessionToken"

    /** Short laptop-friendly address (no 16-char token needed; opens the 6-digit PIN screen). */
    fun buildShortAddress(localHost: String): String = "$localHost:$port"

    fun stop() {
        running.set(false)
        activeClients.clear()
        pinFailures.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool.shutdownNow()
        emitState(WebDropPhase.STOPPED)
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30_000
            runCatching {
                s.tcpNoDelay = true
                s.receiveBufferSize = 1024 * 1024
                s.sendBufferSize = 1024 * 1024
            }
            val inp = BufferedInputStream(s.getInputStream(), 256 * 1024)
            val out = BufferedOutputStream(s.getOutputStream(), 256 * 1024)

            val requestLine = try {
                readAsciiLine(inp)
            } catch (_: java.net.SocketTimeoutException) {
                return
            } catch (_: java.io.IOException) {
                return
            } ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(inp) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            // FOR-12: DNS rebinding protection — reject requests carrying external domain Host headers.
            val hostHeader = headers["host"]
            if (!isAllowedHostHeader(hostHeader)) {
                writeSimpleResponse(out, 403, "Forbidden", "text/plain", "Forbidden Host header.")
                return
            }

            val pathOnly = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val prefix = "/$sessionToken"

            // Laptop-friendly short entry: GET / opens the 6-digit PIN screen (or redirects if cookie is valid).
            if (method == "GET" && (pathOnly == "/" || pathOnly.isEmpty())) {
                if (hasValidSessionCookie(headers["cookie"])) {
                    writeRedirect(out, prefix)
                } else {
                    writeSimpleResponse(out, 200, "OK", "text/html; charset=utf-8", renderPinHtml())
                }
                return
            }

            // 6-digit PIN verification endpoint (rate-limited: max 5 wrong tries -> 30s lockout).
            if (method == "POST" && pathOnly == "/auth") {
                handlePinAuth(s, inp, out, headers)
                return
            }

            if (pathOnly != prefix && !pathOnly.startsWith("$prefix/")) {
                writeSimpleResponse(out, 403, "Forbidden", "text/plain", "Invalid or expired WebDrop session token.")
                return
            }

            val subPath = pathOnly.removePrefix(prefix).ifEmpty { "/" }
            when {
                method == "GET" && subPath == "/" -> {
                    val wasEmpty = activeClients.isEmpty()
                    touchClient(s, query)
                    if (wasEmpty) {
                        recordEvent("Browser connected (${s.inetAddress?.hostAddress ?: "local"})")
                    }
                    emitState()
                    writeSimpleResponse(
                        out = out,
                        code = 200,
                        reason = "OK",
                        contentType = "text/html; charset=utf-8",
                        body = renderHtml(),
                        extraHeaders = "Set-Cookie: drop_session=$sessionToken; Path=/; HttpOnly; SameSite=Strict\r\n",
                    )
                }
                method == "GET" && subPath == "/heartbeat" -> {
                    touchClient(s, query)
                    emitState()
                    val json = """{"ok":true,"sharedCount":${sharedFiles.size},"browsers":${activeClients.size}}"""
                    writeSimpleResponse(out, 200, "OK", "application/json; charset=utf-8", json)
                }
                method == "GET" && subPath == "/files.json" -> {
                    touchClient(s, query)
                    writeSimpleResponse(out, 200, "OK", "application/json; charset=utf-8", renderFilesJson())
                }
                (method == "GET" || method == "HEAD") && subPath.startsWith("/download/") -> {
                    touchClient(s, query)
                    val idx = subPath.removePrefix("/download/").toIntOrNull()
                    val spec = idx?.let { sharedFiles.getOrNull(it) }
                    if (spec == null) {
                        writeSimpleResponse(out, 404, "Not Found", "text/plain", "File not found.")
                    } else {
                        streamDownload(out, spec, headers, headOnly = (method == "HEAD"))
                    }
                }
                method == "POST" && subPath == "/upload" -> {
                    touchClient(s, query)
                    handleUpload(inp, out, headers, query)
                }
                else -> {
                    writeSimpleResponse(out, 404, "Not Found", "text/plain", "Not Found")
                }
            }
        }
    }

    private fun streamDownload(
        out: OutputStream,
        rawSpec: OutgoingFileSpec,
        headers: Map<String, String> = emptyMap(),
        headOnly: Boolean = false,
    ) {
        // FOR-05: Materialize lazy specs (e.g. split-APK .apks bundles) so Content-Length is exact.
        val spec = rawSpec.prepareBeforeSend?.invoke() ?: rawSpec
        val safeName = SafeFileNaming.sanitizeFileName(spec.displayName)
        val totalSize = spec.sizeBytes.coerceAtLeast(0L)
        val etag = "\"${safeName.hashCode().toUInt().toString(16)}-$totalSize\""

        var rangeStart = 0L
        var rangeEnd = (totalSize - 1L).coerceAtLeast(0L)
        var isPartial = false

        val rangeHeader = headers["range"]?.trim()
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true) && totalSize > 0L) {
            val rangeSpec = rangeHeader.substring(6).substringBefore(',').trim()
            val dash = rangeSpec.indexOf('-')
            if (dash >= 0) {
                val startStr = rangeSpec.substring(0, dash).trim()
                val endStr = rangeSpec.substring(dash + 1).trim()
                val parsedStart = if (startStr.isEmpty()) {
                    // Suffix range: bytes=-N (last N bytes)
                    val suffix = endStr.toLongOrNull() ?: -1L
                    if (suffix <= 0L) -1L else (totalSize - suffix).coerceAtLeast(0L)
                } else {
                    startStr.toLongOrNull() ?: -1L
                }
                val parsedEnd = if (startStr.isEmpty()) {
                    totalSize - 1L
                } else if (endStr.isEmpty()) {
                    totalSize - 1L
                } else {
                    (endStr.toLongOrNull() ?: -1L).coerceAtMost(totalSize - 1L)
                }
                if (parsedStart < 0L || parsedStart >= totalSize || parsedEnd < parsedStart) {
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$totalSize\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr416.toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                    return
                }
                rangeStart = parsedStart
                rangeEnd = parsedEnd
                isPartial = true
            }
        }

        val contentLen = if (totalSize == 0L) 0L else (rangeEnd - rangeStart + 1L)
        val header = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $rangeStart-$rangeEnd/$totalSize\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("ETag: $etag\r\n")
            append("Content-Length: $contentLen\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            if (headOnly || contentLen == 0L) {
                out.flush()
                return
            }
            val buf = ByteArray(256 * 1024)
            var lastEmitMs = 0L
            emitState(
                WebDropPhase.DOWNLOADING,
                WebDropTransferProgress("DOWNLOAD", safeName, rangeStart, totalSize),
            )
            spec.openHandle().use { handle ->
                var offset = rangeStart
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = handle.readAt(offset, buf, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    offset += n
                    remaining -= n
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 150L || remaining == 0L) {
                        lastEmitMs = now
                        emitState(
                            WebDropPhase.DOWNLOADING,
                            WebDropTransferProgress("DOWNLOAD", safeName, offset, totalSize),
                        )
                    }
                }
            }
            out.flush()
            recordEvent("↑ Sent to browser: $safeName (${formatSize(contentLen)})")
            emitState(WebDropPhase.COMPLETED)
        } catch (_: java.io.IOException) {
            // Browser paused or cancelled download (Broken pipe / Connection reset) — handle gracefully without crashing!
            recordEvent("× Browser paused/cancelled download: $safeName")
            emitState()
        }
    }

    private fun handleUpload(
        inp: InputStream,
        out: OutputStream,
        headers: Map<String, String>,
        query: String,
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength < 0L) {
            writeSimpleResponse(out, 411, "Length Required", "text/plain", "Missing Content-Length")
            return
        }
        val rawName = query.split('&')
            .firstOrNull { it.startsWith("name=") }
            ?.removePrefix("name=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.ifBlank { "browser_upload_${System.currentTimeMillis()}" }
            ?: "browser_upload_${System.currentTimeMillis()}"

        val uploadId = uploadSeq.incrementAndGet()
        val buf = ByteArray(256 * 1024)

        // FOR-02: When an uploadTargetFactory is supplied (Android 10-15 Scoped Storage via MediaStore
        // or staged handle), stream directly into the WritableFileHandle and commit atomically instead
        // of opening a raw FileOutputStream in public Downloads.
        val factory = uploadTargetFactory
        if (factory != null) {
            var handle: WritableFileHandle? = null
            try {
                val (displayPath, opened) = synchronized(publishLock) {
                    factory(rawName, contentLength, uploadId)
                }
                handle = opened
                var remaining = contentLength
                var offset = 0L
                var lastEmitMs = 0L
                val safeLabel = SafeFileNaming.sanitizeFileName(rawName)
                emitState(
                    WebDropPhase.UPLOADING,
                    WebDropTransferProgress("UPLOAD", safeLabel, 0L, contentLength),
                )
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) throw IllegalStateException("Client disconnected during upload")
                    opened.writeAt(offset, buf, n)
                    offset += n
                    remaining -= n
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 150L || remaining == 0L) {
                        lastEmitMs = now
                        emitState(
                            WebDropPhase.UPLOADING,
                            WebDropTransferProgress("UPLOAD", safeLabel, offset, contentLength),
                        )
                    }
                }
                opened.sync()
                val finalPath = synchronized(publishLock) {
                    opened.commitFinal() ?: displayPath
                }
                runCatching { opened.close() }
                val leafName = SafeFileNaming.sanitizeFileName(rawName)
                val finalFile = File(finalPath)
                recordEvent("↓ Received from browser: ${if (finalFile.name.isNotBlank()) finalFile.name else leafName} (${formatSize(contentLength)})")
                onFileUploadedPath(finalPath)
                if (finalFile.exists()) {
                    onFileUploaded(finalFile)
                }
                emitState(WebDropPhase.COMPLETED)
                writeSimpleResponse(out, 200, "OK", "text/plain; charset=utf-8", "Uploaded $leafName")
            } catch (t: Throwable) {
                runCatching { handle?.discardUncommitted() }
                runCatching { handle?.close() }
                recordEvent("× Browser upload failed: ${t.message ?: "error"}")
                emitState(WebDropPhase.ERROR)
                val status = if (t is InsufficientStorageException) 413 to "Payload Too Large" else 500 to "Internal Server Error"
                writeSimpleResponse(out, status.first, status.second, "text/plain", t.message ?: "Upload failed")
            }
            return
        }

        receiveDir.mkdirs()
        val usable = receiveDir.usableSpace
        if (usable > 0L && contentLength > usable - 32L * 1024L * 1024L) {
            writeSimpleResponse(out, 413, "Payload Too Large", "text/plain", "File exceeds available storage")
            return
        }

        val partFile = SafeFileNaming.resolvePartFile(receiveDir, sessionToken, uploadId, rawName)
        var remaining = contentLength
        var received = 0L
        var lastEmitMs = 0L
        val safeLabel = SafeFileNaming.sanitizeFileName(rawName)
        try {
            emitState(
                WebDropPhase.UPLOADING,
                WebDropTransferProgress("UPLOAD", safeLabel, 0L, contentLength),
            )
            FileOutputStream(partFile).use { fos ->
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) throw IllegalStateException("Client disconnected during upload")
                    fos.write(buf, 0, n)
                    remaining -= n
                    received += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 150L || remaining == 0L) {
                        lastEmitMs = now
                        emitState(
                            WebDropPhase.UPLOADING,
                            WebDropTransferProgress("UPLOAD", safeLabel, received, contentLength),
                        )
                    }
                }
                fos.fd.sync()
            }
            val finalTarget = synchronized(publishLock) {
                val target = SafeFileNaming.resolveTargetFile(receiveDir, rawName, allowOverwrite = false)
                if (!partFile.renameTo(target)) {
                    partFile.copyTo(target, overwrite = false)
                    partFile.delete()
                }
                target
            }
            recordEvent("↓ Received from browser: ${finalTarget.name} (${formatSize(contentLength)})")
            onFileUploadedPath(finalTarget.absolutePath)
            onFileUploaded(finalTarget)
            emitState(WebDropPhase.COMPLETED)
            writeSimpleResponse(out, 200, "OK", "text/plain; charset=utf-8", "Uploaded ${finalTarget.name}")
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            recordEvent("× Browser upload failed: ${t.message ?: "error"}")
            emitState(WebDropPhase.ERROR)
            writeSimpleResponse(out, 500, "Internal Server Error", "text/plain", t.message ?: "Upload failed")
        }
    }

    class InsufficientStorageException(message: String) : IllegalStateException(message)

    private fun renderFilesJson(): String {
        val sb = StringBuilder("[")
        sharedFiles.forEachIndexed { idx, spec ->
            if (idx > 0) sb.append(',')
            sb.append("{\"idx\":").append(idx)
            sb.append(",\"name\":\"").append(escapeJson(spec.displayName)).append('"')
            sb.append(",\"size\":").append(spec.sizeBytes)
            sb.append(",\"sizeLabel\":\"").append(escapeJson(formatSize(spec.sizeBytes))).append("\"}")
        }
        sb.append(']')
        return sb.toString()
    }

    private fun escapeJson(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    private fun renderHtml(): String {
        val fileRows = if (sharedFiles.isEmpty()) {
            "<div class='empty'>No files shared by ${escapeHtml(deviceName)} yet.<br>Tap <b>Add Files</b> on ${escapeHtml(deviceName)} and press Refresh — or upload files below.</div>"
        } else {
            sharedFiles.mapIndexed { idx, spec ->
                val ext = spec.displayName.substringAfterLast('.', "FILE").uppercase().take(4)
                "<div class='row'>" +
                    "<div class='badge'>${escapeHtml(ext)}</div>" +
                    "<div class='meta'><div class='fname'>${escapeHtml(spec.displayName)}</div><div class='muted'>${formatSize(spec.sizeBytes)}</div></div>" +
                    "<a class='btn' href='/$sessionToken/download/$idx'>DOWNLOAD</a>" +
                    "</div>"
            }.joinToString("")
        }
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>DROP · WEBDROP (${escapeHtml(deviceName)})</title>
            <style>
            *{box-sizing:border-box}
            body{background:#000;color:#fff;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;margin:0;padding:22px 16px 40px;max-width:620px;margin-inline:auto}
            .top{display:flex;justify-content:space-between;align-items:center;margin-bottom:18px}
            .brand{font-size:24px;font-weight:900;letter-spacing:3px}
            .pill{font-family:ui-monospace,monospace;font-size:11px;border:1px solid #2e2e2e;background:#111;padding:6px 10px;border-radius:999px;color:#d4d4d4}
            .dot{display:inline-block;width:7px;height:7px;border-radius:50%;background:#4ade80;margin-right:6px}
            .card{border:1px solid #262626;background:#0c0c0c;padding:18px;border-radius:16px;margin-top:14px}
            .card-head{display:flex;justify-content:space-between;align-items:center;margin-bottom:12px}
            .sec-title{font-family:ui-monospace,monospace;font-size:11px;letter-spacing:1.4px;color:#9e9e9e;font-weight:700}
            .muted{color:#8a8a8a;font-size:12px;font-family:ui-monospace,monospace}
            .empty{color:#8a8a8a;font-size:13px;line-height:1.5;padding:12px 4px;text-align:center}
            .row{display:flex;align-items:center;gap:12px;padding:11px 0;border-bottom:1px solid #1c1c1c}
            .row:last-child{border-bottom:none}
            .badge{width:42px;height:42px;border-radius:10px;background:#1a1a1a;border:1px solid #2e2e2e;display:flex;align-items:center;justify-content:center;font-family:ui-monospace,monospace;font-size:10px;font-weight:800;flex-shrink:0}
            .meta{flex:1;min-width:0}
            .fname{font-weight:600;font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
            .btn{background:#fff;color:#000;text-decoration:none;font-weight:800;padding:10px 14px;border-radius:10px;border:none;cursor:pointer;font-size:12px;letter-spacing:.6px;flex-shrink:0}
            .btn-out{background:#141414;color:#fff;border:1px solid #333;padding:7px 12px;border-radius:8px;cursor:pointer;font-size:11px;font-family:ui-monospace,monospace}
            .dropzone{border:1.5px dashed #3f3f3f;border-radius:14px;padding:24px 16px;text-align:center;cursor:pointer;background:#111;transition:border-color .15s}
            .dropzone.over{border-color:#fff;background:#181818}
            .dz-title{font-weight:800;font-size:15px;margin-bottom:4px}
            .prog-wrap{display:none;margin-top:14px}
            .bar-bg{height:8px;border-radius:999px;background:#1f1f1f;overflow:hidden;margin:8px 0}
            .bar-fill{height:100%;width:0%;background:#fff;transition:width .1s linear}
            #st{font-family:ui-monospace,monospace;font-size:12px;color:#d4d4d4}
            </style>
            </head>
            <body>
            <div class="top">
              <div class="brand">DROP</div>
              <div class="pill"><span class="dot"></span>${escapeHtml(deviceName)}</div>
            </div>

            <div class="card">
              <div class="card-head">
                <div class="sec-title">SEND TO ${escapeHtml(deviceName).uppercase()}</div>
                <div class="muted">OFFLINE · DIRECT</div>
              </div>
              <div class="dropzone" id="dz" onclick="document.getElementById('f').click()">
                <div class="dz-title">Tap to Pick Files or Drop Here</div>
                <div class="muted">Photos, videos, PDFs, APKs — any size</div>
              </div>
              <input id="f" type="file" multiple style="display:none" onchange="up(this.files)">
              <div class="prog-wrap" id="pw">
                <div id="st">Preparing…</div>
                <div class="bar-bg"><div class="bar-fill" id="bf"></div></div>
              </div>
            </div>

            <div class="card">
              <div class="card-head">
                <div class="sec-title" id="dlTitle">DOWNLOAD FROM ${escapeHtml(deviceName).uppercase()} (${sharedFiles.size})</div>
                <button class="btn-out" onclick="refreshFiles()">REFRESH</button>
              </div>
              <div id="dlList">$fileRows</div>
            </div>
            <div class="muted" style="text-align:center;margin-top:16px;font-size:11px">
              Offline Local Network Transfer (HTTP) · Use only on your own Hotspot or trusted Wi-Fi.
            </div>

            <script>
            const cid='b'+Math.random().toString(36).slice(2,10);
            const dz=document.getElementById('dz');
            dz.addEventListener('dragover',e=>{e.preventDefault();dz.classList.add('over');});
            dz.addEventListener('dragleave',()=>dz.classList.remove('over'));
            dz.addEventListener('drop',e=>{e.preventDefault();dz.classList.remove('over');if(e.dataTransfer.files.length)up(e.dataTransfer.files);});

            function esc(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');}

            async function refreshFiles(){
              try{
                const r=await fetch('/$sessionToken/files.json?cid='+cid,{cache:'no-store'});
                if(!r.ok)return;
                const list=await r.json();
                document.getElementById('dlTitle').textContent='DOWNLOAD FROM ${escapeHtml(deviceName).uppercase()} ('+list.length+')';
                const host=document.getElementById('dlList');
                if(!list.length){
                  host.innerHTML="<div class='empty'>No files shared by ${escapeHtml(deviceName)} yet.<br>Tap <b>Add Files</b> on ${escapeHtml(deviceName)} — this list refreshes automatically.</div>";
                  return;
                }
                host.innerHTML=list.map(f=>{
                  const ext=(f.name.includes('.')?f.name.split('.').pop():'FILE').toUpperCase().slice(0,4);
                  return "<div class='row'><div class='badge'>"+esc(ext)+"</div><div class='meta'><div class='fname'>"+esc(f.name)+"</div><div class='muted'>"+esc(f.sizeLabel)+"</div></div><a class='btn' href='/$sessionToken/download/"+f.idx+"?cid="+cid+"'>DOWNLOAD</a></div>";
                }).join('');
              }catch(_){}
            }

            async function pingHost(){
              try{
                const r=await fetch('/$sessionToken/heartbeat?cid='+cid,{cache:'no-store'});
                if(r.ok){
                  const j=await r.json();
                  if(typeof j.sharedCount==='number')refreshFiles();
                }
              }catch(_){}
            }
            setInterval(pingHost,4000);

            function sendOne(file,idx,total){
              return new Promise((resolve,reject)=>{
                const xhr=new XMLHttpRequest();
                const t0=Date.now();
                xhr.open('POST','/$sessionToken/upload?cid='+cid+'&name='+encodeURIComponent(file.name),true);
                xhr.upload.onprogress=e=>{
                  if(!e.lengthComputable)return;
                  const pct=Math.round((e.loaded/e.total)*100);
                  const sec=Math.max(0.05,(Date.now()-t0)/1000);
                  const mbps=(e.loaded/(1024*1024)/sec).toFixed(1);
                  document.getElementById('bf').style.width=pct+'%';
                  document.getElementById('st').textContent='Uploading ('+(idx+1)+'/'+total+'): '+file.name+' · '+pct+'% · '+mbps+' MB/s';
                };
                xhr.onload=()=>xhr.status===200?resolve():reject(xhr.responseText||('HTTP '+xhr.status));
                xhr.onerror=()=>reject('Connection dropped — check Wi-Fi or Hotspot');
                xhr.send(file);
              });
            }

            async function up(fileList){
              const files=Array.from(fileList||[]);
              if(!files.length)return;
              const pw=document.getElementById('pw');
              const st=document.getElementById('st');
              const bf=document.getElementById('bf');
              pw.style.display='block';
              bf.style.width='0%';
              try{
                for(let i=0;i<files.length;i++){
                  await sendOne(files[i],i,files.length);
                }
                bf.style.width='100%';
                st.textContent='Sent '+files.length+' file(s) to ${escapeHtml(deviceName)}!';
              }catch(err){
                st.textContent='Upload failed: '+err;
              }
            }
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun hasValidSessionCookie(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        val expected = sessionToken.toByteArray(StandardCharsets.UTF_8)
        for (part in cookieHeader.split(';')) {
            val trimmed = part.trim()
            if (trimmed.startsWith("drop_session=")) {
                val candidate = trimmed.removePrefix("drop_session=").trim().toByteArray(StandardCharsets.UTF_8)
                if (java.security.MessageDigest.isEqual(candidate, expected)) return true
            }
        }
        return false
    }

    private fun handlePinAuth(socket: Socket, inp: InputStream, out: OutputStream, headers: Map<String, String>) {
        val clientIp = socket.inetAddress?.hostAddress ?: "local"
        val now = System.currentTimeMillis()
        val prev = pinFailures[clientIp]
        if (prev != null && prev.first >= MAX_PIN_ATTEMPTS && now < prev.second) {
            val waitSec = ((prev.second - now) / 1000L).coerceAtLeast(1L)
            writeSimpleResponse(
                out,
                429,
                "Too Many Requests",
                "application/json; charset=utf-8",
                """{"ok":false,"error":"Too many wrong PINs. Wait ${waitSec}s and try again."}""",
            )
            return
        }

        val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 256)
        val bodyBytes = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = inp.read(bodyBytes, read, len - read)
            if (n <= 0) break
            read += n
        }
        val body = String(bodyBytes, 0, read, StandardCharsets.UTF_8)
        val submittedPin = body.filter { it.isDigit() }
        val match = submittedPin.length == 6 && java.security.MessageDigest.isEqual(
            submittedPin.toByteArray(StandardCharsets.UTF_8),
            sessionPin.toByteArray(StandardCharsets.UTF_8),
        )

        if (match) {
            pinFailures.remove(clientIp)
            writeSimpleResponse(
                out = out,
                code = 200,
                reason = "OK",
                contentType = "application/json; charset=utf-8",
                body = """{"ok":true,"redirect":"/$sessionToken"}""",
                extraHeaders = "Set-Cookie: drop_session=$sessionToken; Path=/; HttpOnly; SameSite=Strict\r\n",
            )
        } else {
            val priorCount = if (prev != null && now < prev.second) prev.first else 0
            val nextCount = priorCount + 1
            val lockUntil = if (nextCount >= MAX_PIN_ATTEMPTS) now + PIN_LOCKOUT_MS else now + 60_000L
            pinFailures[clientIp] = nextCount to lockUntil
            val remaining = (MAX_PIN_ATTEMPTS - nextCount).coerceAtLeast(0)
            val errMsg = if (remaining == 0) "Too many wrong PINs. Locked for 30s." else "Wrong PIN ($remaining tries left)."
            writeSimpleResponse(
                out,
                401,
                "Unauthorized",
                "application/json; charset=utf-8",
                """{"ok":false,"error":"$errMsg"}""",
            )
        }
    }

    private fun renderPinHtml(): String = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>DROP · Enter PIN</title>
        <style>
        *{box-sizing:border-box}
        body{background:#000;color:#fff;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px}
        .box{width:100%;max-width:380px;border:1px solid #2a2a2a;background:#0c0c0c;border-radius:18px;padding:28px 22px;text-align:center}
        .brand{font-size:26px;font-weight:900;letter-spacing:4px;margin-bottom:4px}
        .sub{font-family:ui-monospace,monospace;font-size:11px;color:#8a8a8a;margin-bottom:22px}
        .prompt{font-size:14px;color:#d4d4d4;margin-bottom:14px;line-height:1.4}
        input{width:100%;background:#141414;border:1.5px solid #383838;color:#fff;font-family:ui-monospace,monospace;font-size:28px;font-weight:800;letter-spacing:8px;text-align:center;padding:14px 10px;border-radius:12px;outline:none}
        input:focus{border-color:#fff}
        button{width:100%;margin-top:14px;background:#fff;color:#000;border:none;border-radius:12px;padding:14px;font-weight:800;font-size:14px;letter-spacing:1.2px;cursor:pointer}
        #err{margin-top:12px;font-family:ui-monospace,monospace;font-size:12px;color:#fca5a5;min-height:18px}
        </style>
        </head>
        <body>
        <div class="box">
          <div class="brand">DROP</div>
          <div class="sub">OFFLINE · WEBDROP · ${escapeHtml(deviceName).uppercase()}</div>
          <div class="prompt">Enter the <b>6-digit PIN</b> shown on ${escapeHtml(deviceName)}</div>
          <form onsubmit="go(event)">
            <input id="p" type="tel" inputmode="numeric" maxlength="7" autocomplete="one-time-code" placeholder="000 000" autofocus>
            <button type="submit">CONNECT</button>
          </form>
          <div id="err"></div>
        </div>
        <script>
        async function go(e){
          e.preventDefault();
          const pin=document.getElementById('p').value.replace(/\D/g,'');
          const err=document.getElementById('err');
          if(pin.length!==6){err.textContent='Enter all 6 digits.';return;}
          err.textContent='Verifying…';
          try{
            const r=await fetch('/auth',{method:'POST',headers:{'Content-Type':'text/plain'},body:pin});
            const j=await r.json();
            if(r.ok&&j.redirect){location.href=j.redirect;}
            else{err.textContent=j.error||'Wrong PIN';}
          }catch(_){err.textContent='Connection lost — check Wi-Fi/Hotspot';}
        }
        </script>
        </body>
        </html>
    """.trimIndent()

    private fun writeRedirect(out: OutputStream, location: String) {
        val header = "HTTP/1.1 302 Found\r\n" +
            "Location: $location\r\n" +
            "Content-Length: 0\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun writeSimpleResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: String = "",
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            extraHeaders +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    fun isAllowedHostHeader(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return true
        val trimmed = hostHeader.trim().lowercase()
        val hostOnly = if (trimmed.startsWith("[")) {
            trimmed.substringAfter("[").substringBefore("]")
        } else {
            trimmed.substringBeforeLast(':')
        }
        if (hostOnly == "localhost" || hostOnly == "127.0.0.1" || hostOnly == "::1") return true
        // Allow raw IPv4 literals (private/hotspot/LAN IPs); reject arbitrary external DNS domains
        val parts = hostOnly.split('.')
        if (parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) {
            return true
        }
        return false
    }

    private fun readAsciiLine(inp: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var b = inp.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) break
            b = inp.read()
        }
        return baos.toString(StandardCharsets.US_ASCII.name())
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun formatSize(b: Long): String = when {
        b >= 1024L * 1024L * 1024L -> String.format("%.2f GiB", b / (1024.0 * 1024.0 * 1024.0))
        b >= 1024L * 1024L -> String.format("%.2f MiB", b / (1024.0 * 1024.0))
        b >= 1024L -> String.format("%.1f KiB", b / 1024.0)
        else -> "$b B"
    }

    companion object {
        private val RANDOM = SecureRandom()
        private const val ALPHABET = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val PREFERRED_PORTS = intArrayOf(8080, 8081, 8888)
        private const val MAX_PIN_ATTEMPTS = 5
        private const val PIN_LOCKOUT_MS = 30_000L

        private fun generateToken(): String = buildString(16) {
            repeat(16) { append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]) }
        }

        private fun generatePin(): String = String.format("%06d", RANDOM.nextInt(1_000_000))
    }
}
