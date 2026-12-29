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
        if (uploadTargetFactory == null) {
            receiveDir.mkdirs()
        }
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
        val rawName = query.split('&')
            .firstOrNull { it.startsWith("name=") }
            ?.removePrefix("name=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.ifBlank { "browser_upload_${System.currentTimeMillis()}" }
            ?: "browser_upload_${System.currentTimeMillis()}"

        val uploadId = uploadSeq.incrementAndGet()
        val buf = ByteArray(64 * 1024)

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
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) throw IllegalStateException("Client disconnected during upload")
                    opened.writeAt(offset, buf, n)
                    offset += n
                    remaining -= n
                }
                opened.sync()
                val finalPath = synchronized(publishLock) {
                    opened.commitFinal() ?: displayPath
                }
                runCatching { opened.close() }
                val leafName = SafeFileNaming.sanitizeFileName(rawName)
                val finalFile = File(finalPath)
                onEvent("Browser uploaded ${if (finalFile.name.isNotBlank()) finalFile.name else leafName}")
                onFileUploadedPath(finalPath)
                if (finalFile.exists()) {
                    onFileUploaded(finalFile)
                }
                writeSimpleResponse(out, 200, "OK", "text/plain; charset=utf-8", "Uploaded $leafName")
            } catch (t: Throwable) {
                runCatching { handle?.discardUncommitted() }
                runCatching { handle?.close() }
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
            onFileUploadedPath(finalTarget.absolutePath)
            onFileUploaded(finalTarget)
            writeSimpleResponse(out, 200, "OK", "text/plain; charset=utf-8", "Uploaded ${finalTarget.name}")
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            writeSimpleResponse(out, 500, "Internal Server Error", "text/plain", t.message ?: "Upload failed")
        }
    }

    class InsufficientStorageException(message: String) : IllegalStateException(message)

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
                <div class="sec-title">DOWNLOAD FROM ${escapeHtml(deviceName).uppercase()} (${sharedFiles.size})</div>
                <button class="btn-out" onclick="location.reload()">REFRESH</button>
              </div>
              $fileRows
            </div>

            <script>
            const dz=document.getElementById('dz');
            dz.addEventListener('dragover',e=>{e.preventDefault();dz.classList.add('over');});
            dz.addEventListener('dragleave',()=>dz.classList.remove('over'));
            dz.addEventListener('drop',e=>{e.preventDefault();dz.classList.remove('over');if(e.dataTransfer.files.length)up(e.dataTransfer.files);});

            function sendOne(file,idx,total){
              return new Promise((resolve,reject)=>{
                const xhr=new XMLHttpRequest();
                const t0=Date.now();
                xhr.open('POST','/$sessionToken/upload?name='+encodeURIComponent(file.name),true);
                xhr.upload.onprogress=e=>{
                  if(!e.lengthComputable)return;
                  const pct=Math.round((e.loaded/e.total)*100);
                  const sec=Math.max(0.05,(Date.now()-t0)/1000);
                  const mbps=(e.loaded/(1024*1024)/sec).toFixed(1);
                  document.getElementById('bf').style.width=pct+'%';
                  document.getElementById('st').textContent='Uploading ('+(idx+1)+'/'+total+'): '+file.name+' · '+pct+'% · '+mbps+' MB/s';
                };
                xhr.onload=()=>xhr.status===200?resolve():reject(xhr.responseText||('HTTP '+xhr.status));
                xhr.onerror=()=>reject('Connection dropped');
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
