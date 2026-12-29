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
) {
    private val sharedFiles = CopyOnWriteArrayList<OutgoingFileSpec>()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val uploadSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val publishLock = Any()
    private val workerPool = Executors.newFixedThreadPool(16) { r ->
        Thread(r, "drop-webdrop-worker").apply { isDaemon = true }
    }

    val sessionToken: String = generateToken()
    val port: Int get() = serverSocket?.localPort ?: 0

    fun setSharedFiles(files: List<OutgoingFileSpec>) {
        sharedFiles.clear()
        sharedFiles.addAll(files)
    }

    fun start(bindPort: Int = 0): Int {
        if (running.getAndSet(true)) return port
        receiveDir.mkdirs()
        val ss = ServerSocket().apply {
            reuseAddress = true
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
                    workerPool.execute { handleClient(client) }
                }
            },
            "drop-webdrop-accept",
        ).apply {
            isDaemon = true
            start()
        }
        onEvent("WebDrop active on port ${ss.localPort}")
        return ss.localPort
    }

    fun buildUrl(localHost: String): String = "http://$localHost:$port/$sessionToken"

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30_000
            val inp = BufferedInputStream(s.getInputStream(), 64 * 1024)
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)

            val requestLine = readAsciiLine(inp) ?: return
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

            val pathOnly = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val prefix = "/$sessionToken"

            if (pathOnly != prefix && !pathOnly.startsWith("$prefix/")) {
                writeSimpleResponse(out, 403, "Forbidden", "text/plain", "Invalid or expired WebDrop session token.")
                return
            }

            val subPath = pathOnly.removePrefix(prefix).ifEmpty { "/" }
            when {
                method == "GET" && subPath == "/" -> {
                    writeSimpleResponse(out, 200, "OK", "text/html; charset=utf-8", renderHtml())
                }
                method == "GET" && subPath.startsWith("/download/") -> {
                    val idx = subPath.removePrefix("/download/").toIntOrNull()
                    val spec = idx?.let { sharedFiles.getOrNull(it) }
                    if (spec == null) {
                        writeSimpleResponse(out, 404, "Not Found", "text/plain", "File not found.")
                    } else {
                        streamDownload(out, spec)
                    }
                }
                method == "POST" && subPath == "/upload" -> {
                    handleUpload(inp, out, headers, query)
                }
                else -> {
                    writeSimpleResponse(out, 404, "Not Found", "text/plain", "Not Found")
                }
            }
        }
    }

    private fun streamDownload(out: OutputStream, spec: OutgoingFileSpec) {
        val safeName = SafeFileNaming.sanitizeFileName(spec.displayName)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"\r\n")
            append("Content-Length: ${spec.sizeBytes}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        val buf = ByteArray(64 * 1024)
        spec.openHandle().use { handle ->
            var offset = 0L
            while (offset < spec.sizeBytes) {
                val toRead = minOf(buf.size.toLong(), spec.sizeBytes - offset).toInt()
                val n = handle.readAt(offset, buf, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                offset += n
            }
        }
        out.flush()
        onEvent("Browser downloaded ${spec.displayName}")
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
        receiveDir.mkdirs()
        val usable = receiveDir.usableSpace
        if (usable > 0L && contentLength > usable - 32L * 1024L * 1024L) {
            writeSimpleResponse(out, 413, "Payload Too Large", "text/plain", "File exceeds available storage")
            return
        }
        val rawName = query.split('&')
            .firstOrNull { it.startsWith("name=") }
            ?.removePrefix("name=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.ifBlank { "browser_upload_${System.currentTimeMillis()}" }
            ?: "browser_upload_${System.currentTimeMillis()}"

        val uploadId = uploadSeq.incrementAndGet()
        val partFile = SafeFileNaming.resolvePartFile(receiveDir, sessionToken, uploadId, rawName)
        var remaining = contentLength
        val buf = ByteArray(64 * 1024)
        try {
            FileOutputStream(partFile).use { fos ->
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) throw IllegalStateException("Client disconnected during upload")
                    fos.write(buf, 0, n)
                    remaining -= n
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
            onEvent("Browser uploaded ${finalTarget.name}")
            onFileUploaded(finalTarget)
            writeSimpleResponse(out, 200, "OK", "text/plain; charset=utf-8", "Uploaded ${finalTarget.name}")
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            writeSimpleResponse(out, 500, "Internal Server Error", "text/plain", t.message ?: "Upload failed")
        }
    }

    private fun renderHtml(): String {
        val fileRows = if (sharedFiles.isEmpty()) {
            "<p class='muted'>No files shared from ${escapeHtml(deviceName)} yet. You can still upload files below.</p>"
        } else {
            sharedFiles.mapIndexed { idx, spec ->
                "<div class='row'><div><b>${escapeHtml(spec.displayName)}</b><div class='muted'>${formatSize(spec.sizeBytes)}</div></div>" +
                    "<a class='btn' href='/$sessionToken/download/$idx'>DOWNLOAD</a></div>"
            }.joinToString("")
        }
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>DROP · WebDrop (${escapeHtml(deviceName)})</title>
            <style>
            body{background:#000;color:#fff;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;margin:0;padding:20px;max-width:640px;margin-inline:auto}
            h1{margin:0 0 4px;font-size:24px;letter-spacing:2px}
            .muted{color:#9e9e9e;font-size:12px}
            .card{border:1px solid #2e2e2e;background:#0e0e0e;padding:16px;border-radius:12px;margin-top:16px}
            .row{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:10px 0;border-bottom:1px solid #1e1e1e}
            .row:last-child{border-bottom:none}
            .btn{background:#fff;color:#000;text-decoration:none;font-weight:700;padding:8px 14px;border-radius:8px;border:none;cursor:pointer;font-family:inherit;font-size:12px}
            input[type=file]{width:100%;margin:10px 0;color:#fff}
            #st{margin-top:10px;font-size:12px;color:#ccc}
            </style>
            </head>
            <body>
            <h1>DROP · WEBDROP</h1>
            <div class="muted">OFFLINE BROWSER MODE · CONNECTED TO ${escapeHtml(deviceName)}</div>
            <div class="card">
              <div class="muted" style="margin-bottom:8px">FILES FROM ${escapeHtml(deviceName).uppercase()}</div>
              $fileRows
            </div>
            <div class="card">
              <div class="muted" style="margin-bottom:8px">SEND FILES TO ${escapeHtml(deviceName).uppercase()}</div>
              <input id="f" type="file" multiple>
              <button class="btn" onclick="up()">UPLOAD TO DROP</button>
              <div id="st"></div>
            </div>
            <script>
            async function up(){
              const files=document.getElementById('f').files;
              const st=document.getElementById('st');
              if(!files.length){st.textContent='Pick at least one file first.';return;}
              for(let i=0;i<files.length;i++){
                const f=files[i];
                st.textContent='Uploading ('+(i+1)+'/'+files.length+'): '+f.name+'...';
                const r=await fetch('/$sessionToken/upload?name='+encodeURIComponent(f.name),{method:'POST',body:f});
                if(!r.ok){st.textContent='Failed: '+(await r.text());return;}
              }
              st.textContent='Done! Uploaded '+files.length+' file(s).';
            }
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, reason: String, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $code $reason\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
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

        private fun generateToken(): String = buildString(16) {
            repeat(16) { append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]) }
        }
    }
}
