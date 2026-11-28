package net.xinkong.furagent.bridge

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.util.HttpTokenAuth
import net.xinkong.furagent.shared.util.PairGuard

import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.FileNaming
import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.tools.PathResolver
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

object AndroidHttpFileServer {
    private const val MAX_HEADER = 8192
    private const val TOKEN_FILE_NAME = "http_token.txt"

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = 0
    @Volatile private var preferredPort: Int = 0
    @Volatile private var receiveDir: String = "/sdcard/FurAgent/downloads"

    @Volatile private var appContext: Context? = null

    @Volatile private var fileReceivedCallback: ((String) -> Unit)? = null

    /**
     * 启动服务。
     *
     * 签名从 `start(preferredPort)` 改为 `start(context, preferredPort)`，
     * 以便持久化 token（写到 filesDir/http_token.txt）。
     * 调用方 MainActivity.onCreate 一处需要同步更新。
     */
    fun start(context: Context, preferredPort: Int): Pair<Int, String> {
        if (serverSocket != null) return port to token
        this.preferredPort = preferredPort
        appContext = context.applicationContext
        // token 从持久化文件读，首次生成后不再变
        token = loadOrCreateToken()

        val candidates = listOf(preferredPort, 0)
        for (p in candidates) {
            try {
                val s = ServerSocket(p)
                s.reuseAddress = true
                serverSocket = s
                port = s.localPort

                val ex = Executors.newFixedThreadPool(16) { r ->
                    Thread(r, "FurAgentHttp-worker").apply { isDaemon = true }
                }
                pool = ex

                acceptThread = Thread {
                    while (!s.isClosed) {
                        try {
                            val client = s.accept()
                            ex.execute { handle(client) }
                        } catch (e: Exception) {
                            AgentLogger.log(
                                "BRIDGE",
                                "HTTP accept 循环退出：${e.describe}"
                            )
                            break
                        }
                    }
                }.apply { isDaemon = true; start() }
                return port to token
            } catch (e: Exception) {
                AgentLogger.log(
                    "BRIDGE",
                    "HTTP 端口 $p 启动失败，尝试下一个：${e.describe}"
                )
            }
        }
        AgentLogger.log("ERR", "HTTP 文件服务启动失败：所有候选端口均被占用")
        port = 0
        token = ""
        return -1 to ""
    }

    fun stop() {
        try { serverSocket?.close() } catch (e: Exception) {
            AgentLogger.log("BRIDGE", "关闭 HTTP serverSocket 异常：${e.message}")
        }
        try { pool?.shutdownNow() } catch (e: Exception) {
            AgentLogger.log("BRIDGE", "关闭 HTTP 线程池异常：${e.message}")
        }
        serverSocket = null
        acceptThread = null
        pool = null
        port = 0
        token = ""
        appContext = null
    }

    fun getPort() = port
    fun getToken() = token
    fun isRunning() = serverSocket != null

    /**
     * 按需启动 / 重启。
     *
     * 启动时若端口全被占用，port 会留在 0，之后 hello 一直上报 0，
     * 对端就会永远认为「HTTP 通道未就绪」。握手时调用本方法可以就地重试，
     * 端口恢复正常后无需用户手动重连。
     */
    fun ensureStarted(): Int {
        if (serverSocket != null && port > 0) return port
        val ctx = appContext ?: return port
        return start(ctx, preferredPort).first
    }

    /**
     * 从 token 派生的短码（6 位大写 HEX）。
     *
     * 用于用户在另一台设备上手工输入配对。
     * 算法：SHA-256(token) 前 3 字节转 16 进制。
     * 即使短码泄露也无法反推 token（hash 单向），但知道 token 一定能算出短码。
     */
    fun getShortCode(): String = deriveShortCode(token)

    /**
     * 主动刷新 token。
     *
     * 用户可以在 UI 上点"刷新 token"，让已配对过的其他设备失效。
     * 服务本身不重启，只换 token，后续请求要用新 token。
     */
    fun refreshToken(): String {
        val ctx = appContext
        val newToken = UUID.randomUUID().toString().replace("-", "")
        try {
            if (ctx != null) {
                File(ctx.filesDir, TOKEN_FILE_NAME).writeText(newToken, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "BRIDGE",
                "刷新 token 写盘失败：${e.describe}"
            )
        }
        token = newToken
        AgentLogger.log("BRIDGE", "HTTP token 已刷新（短码=${getShortCode()}）")
        return newToken
    }

    private fun loadOrCreateToken(): String {
        val ctx = appContext
            ?: return UUID.randomUUID().toString().replace("-", "")
        return try {
            val f = File(ctx.filesDir, TOKEN_FILE_NAME)
            if (f.exists()) {
                val t = f.readText(Charsets.UTF_8).trim()
                if (t.length >= 16) {
                    AgentLogger.log("BRIDGE", "HTTP token 已从磁盘加载（短码=${deriveShortCode(t)}）")
                    return t
                }
            }
            val newToken = UUID.randomUUID().toString().replace("-", "")
            f.writeText(newToken, Charsets.UTF_8)
            AgentLogger.log("BRIDGE", "HTTP token 已生成（短码=${deriveShortCode(newToken)}）")
            newToken
        } catch (e: Exception) {
            AgentLogger.log(
                "BRIDGE",
                "读写 token 文件失败，使用临时 token：${e.describe}"
            )
            UUID.randomUUID().toString().replace("-", "")
        }
    }

    private fun deriveShortCode(t: String): String =
        net.xinkong.furagent.shared.util.HttpTokenCodec.deriveShortCode(t)

    fun setReceiveDir(dir: String) { if (dir.isNotBlank()) receiveDir = dir }

    fun setFileReceivedCallback(cb: (String) -> Unit) {
        fileReceivedCallback = cb
    }

    private fun handle(socket: Socket) {
        var method = "?"
        var url = "?"
        try {
            // 大文件上传时客户端两次写之间可能间隔较久，放宽到 5 分钟读超时。
            socket.soTimeout = 300_000
            // 关键：关闭 Nagle 算法。文件分片传输每片是一个小包，Nagle 会攒包导致额外延迟，
            // 实时画面必须开 TCP_NODELAY 才能低延迟。
            try { socket.tcpNoDelay = true } catch (_: Exception) { }
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream().buffered()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            method = parts[0]
            url = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }

            val qIdx = url.indexOf('?')
            val path = if (qIdx >= 0) url.substring(0, qIdx) else url
            val query = if (qIdx >= 0) url.substring(qIdx + 1) else ""
            val params = parseQuery(query)

            // /pair 端点必须在 token 校验之前处理：
            // 用短码作为凭证换真 token。
            if (method == "GET" && path == "/pair") {
                val source = socket.remoteSocketAddress?.toString() ?: "unknown"
                if (!PairGuard.allowed(source)) {
                    respondText(output, 429, "too many attempts")
                    return
                }
                val code = (params["code"] ?: "").trim().uppercase()
                if (code.isBlank()) {
                    respondText(output, 400, "missing code")
                    return
                }
                val expected = getShortCode()
                val pairCode = net.xinkong.furagent.shared.util.HttpTokenCodec.derivePairCode(token)
                if (expected.isBlank() || (code != expected && code != pairCode)) {
                    PairGuard.noteFailure(source)
                    AgentLogger.log("BRIDGE", "pair 配对码错误（来自 $source）")
                    respondText(output, 403, "invalid code")
                    return
                }
                respondJson(output, 200, """{"token":"$token"}""")
                return
            }
            // 与桌面端对齐：方法不允许统一 405，而不是落进 else 变 404
            if (path == "/pair" && method != "GET") {
                respondText(output, 405, "method not allowed")
                return
            }

            // 其余端点：token 校验
            // token 为空时拒绝一切请求，避免 ?token= 空串绕过校验
            val fromHeader = headers[HttpTokenAuth.HEADER.lowercase()]
            if (token.isBlank() || (fromHeader != token && params["token"] != token)) {
                respondText(output, 403, "forbidden")
                return
            }

            when (method) {
                "GET" if path == "/ping" -> respondText(output, 200, "ok")

                // 同步：对端拉取本机数据快照
                "GET" if path == "/sync_pull" -> {
                    val ctx = appContext
                    if (ctx == null) { respondText(output, 500, "no context"); return }
                    val sectionsArg = params["sections"]
                    val sections = if (sectionsArg.isNullOrBlank()) emptySet()
                                   else sectionsArg.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    val device = params["device"]?.takeIf { it.isNotBlank() } ?: "pc"
                    AgentLogger.debug(
                        "SYNC",
                        "sync_pull 请求 | 来源=${socket.remoteSocketAddress} | 目标角色=$device | " +
                                "sections=${if (sections.isEmpty()) "all" else sections.joinToString(",")}"
                    )
                    val text = AndroidSyncBridge.export(ctx, device, sections)
                    respondText(output, 200, text)
                }

                // 同步：返回本机指纹
                "GET" if path == "/sync_fingerprint" -> {
                    val ctx = appContext
                    if (ctx == null) { respondText(output, 500, "no context"); return }
                    respondText(output, 200, AndroidSyncBridge.fingerprint(ctx))
                }

                // 同步：接收对端同步包并按 LWW 合并。confirm=true 才落盘，默认预演。
                "POST" if path == "/sync_push" -> {
                    val ctx = appContext
                    if (ctx == null) { respondText(output, 500, "no context"); return }
                    val dryRun = params["confirm"]?.equals("true", ignoreCase = true) != true
                    val text = readBodyText(input, headers)
                    if (text.isBlank()) { respondText(output, 400, "empty body"); return }
                    AgentLogger.debug(
                        "SYNC",
                        "sync_push 请求 | 来源=${socket.remoteSocketAddress} | ${text.length} 字符 | confirm=${!dryRun}"
                    )
                    val report = AndroidSyncBridge.apply(
                        ctx, text, dryRun,
                        origin = "HTTP ${socket.remoteSocketAddress}"
                    )
                    respondText(output, 200, report.render())
                }

                "GET" if path == "/download" -> respondDownload(output, params, headOnly = false)
                "HEAD" if path == "/download" -> respondDownload(output, params, headOnly = true)

                "POST" if path == "/upload" -> {
                    val remote = params["path"] ?: ""
                    val dirParam = params["dir"] ?: ""

                    // 与桌面端统一走共享清洗：控制字符/非法文件名/路径片段一律拦在最底层
                    val name = FileNaming.extractFileName(remote)
                        .ifBlank { "unnamed_${System.currentTimeMillis()}" }

                    val targetDir: File = run {
                        if (dirParam.isBlank()) {
                            File(receiveDir)
                        } else if (dirParam.startsWith("/") || dirParam.contains(":\\")) {
                            // 网络侧传入的绝对 dir 一律降级为 receiveDir 下的相对子目录，
                            // 过滤 . / .. 与盘符，与桌面端 handleUpload 口径一致。
                            // 收回上一轮移除路径策略时误放开的越权写入能力。
                            val safeDir = dirParam.split("/")
                                .filter { it.isNotBlank() && it != "." && it != ".." && !it.contains(":") }
                                .joinToString(File.separator)
                            val candidate = File(receiveDir, safeDir)
                            File(PathResolver.check(candidate.absolutePath).resolved ?: candidate.absolutePath)
                        } else {
                            // 相对路径同样要过滤 . / .. / 盘符：PathResolver 只做
                            // canonicalPath 规范化、不拒绝 ..，直接拼会越权写到 receiveDir 之外。
                            val safeDir = dirParam.replace("\\", "/").split("/")
                                .filter { it.isNotBlank() && it != "." && it != ".." && !it.contains(":") }
                                .joinToString(File.separator)
                            val candidate = File(receiveDir, safeDir)
                            File(PathResolver.check(candidate.absolutePath).resolved ?: candidate.absolutePath)
                        }
                    }
                    // 与桌面端 HttpFileServer 对齐：canonicalPath 兜底，
                    // 防止 receiveDir 内的符号链接等把文件写到目录之外。
                    try {
                        val recvCanonical = File(receiveDir).canonicalPath
                        val dirCanonical = targetDir.canonicalPath
                        if (dirCanonical != recvCanonical &&
                            !dirCanonical.startsWith(recvCanonical + File.separator)) {
                            respondText(output, 400, "invalid dir")
                            return
                        }
                    } catch (e: Exception) {
                        respondText(output, 400, "invalid dir")
                        return
                    }
                    if (!targetDir.exists()) targetDir.mkdirs()

                    var target = File(targetDir, name)
                    if (target.exists()) {
                        val ts = DateFormats.formatFileTs()
                        val base = name.substringBeforeLast('.')
                        val ext = name.substringAfterLast('.', "")
                        target = File(
                            targetDir,
                            if (ext.isBlank()) "${base}_$ts" else "${base}_$ts.$ext"
                        )
                    }

                    val len = headers["content-length"]?.toLongOrNull() ?: -1L
                    val te = headers["transfer-encoding"]?.lowercase() ?: ""
                    // OkHttp 对小文件可能用 chunked 编码（不带 Content-Length），
                    // 旧实现直接 400 导致小文件传输失败。现在两种都支持。
                    if (len <= 0 && !te.contains("chunked")) {
                        AgentLogger.log(
                            "BRIDGE",
                            "upload 缺少长度信息：content-length=$len transfer-encoding=$te"
                        )
                        respondText(output, 400, "no content-length")
                        return
                    }
                    AgentLogger.log(
                        "BRIDGE",
                        "upload 开始：$name len=$len chunked=${te.contains("chunked")} → ${target.absolutePath}"
                    )
                    // writeBody 在字节数不符时会抛异常，这里捕获并 500，
                    // 不能让它漏到最外层 catch（那样只有日志，客户端看不到响应，只能超时）。
                    try {
                        if (te.contains("chunked")) {
                            writeBodyChunked(input, target)
                        } else {
                            writeBody(input, target, len)
                        }
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "BRIDGE",
                            "upload 失败：path=$remote 声明=$len ${e.describe}"
                        )
                        respondText(output, 500, "upload failed: ${e.message}")
                        return
                    }
                    val written = target.length()
                    AgentLogger.log("BRIDGE", "upload 完成：${target.absolutePath}（$written 字节）")
                    respondText(output, 200, "ok: ${target.absolutePath}")
                    try {
                        fileReceivedCallback?.invoke(target.absolutePath)
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "BRIDGE",
                            "文件接收回调异常（${target.absolutePath}）：${e.describe}"
                        )
                    }
                }

                "POST" if path == "/delete" -> {
                    val remoteRaw = params["path"] ?: ""
                    val remote = resolveRemotePath(remoteRaw)
                    val resolved = PathResolver.check(remote).resolved
                    if (resolved == null) { respondText(output, 400, "path is empty"); return }

                    val f = File(resolved)
                    if (!f.exists()) { respondText(output, 404, "not found"); return }
                    // 不真删，移入回收站，由用户决定何时清空。
                    val trashDir = appContext?.let { File(it.filesDir, "temp/trash") }
                        ?: net.xinkong.furagent.shared.tools.TrashHelper.defaultTrashDir()
                    val r = net.xinkong.furagent.shared.tools.TrashHelper.moveToTrash(f, trashDir)
                    AgentLogger.log(
                        "BRIDGE",
                        "HTTP delete ${if (r.ok) "已移入回收站" else "失败"}：$resolved -> ${r.trashPath}"
                    )
                    respondText(output, if (r.ok) 200 else 500, if (r.ok) "ok" else "delete failed: ${r.message}")
                }

                // 接收对端即时删除广播：只删本地、写墓碑，不回广播（避免 ping-pong）。
                "POST" if path == net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast.PATH -> {
                    val ctx = appContext
                    if (ctx == null) { respondText(output, 500, "no context"); return }
                    val text = readBodyText(input, headers)
                    val ids = net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast.parse(text)
                    ids.forEach { net.xinkong.furagent.data.MemoryStore.remove(ctx, it) }
                    AgentLogger.log(
                        "SYNC",
                        "收到对端即时删除广播：${ids.size} 条 | 来源=${socket.remoteSocketAddress}"
                    )
                    respondText(output, 200, "deleted ${ids.size}")
                }

                else -> respondText(output, 404, "not found")
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "BRIDGE",
                "HTTP 请求处理异常：$method $url - ${e.describe}"
            )
        } finally {
            try { socket.close() } catch (_: Exception) { }
        }
    }

    /** 相对路径（不以 / 开头且不含盘符）拼到 receiveDir */
    private fun resolveRemotePath(rawPath: String): String {
        if (rawPath.isBlank()) return rawPath
        if (rawPath.startsWith("/")) return rawPath
        if (rawPath.contains(":\\")) return rawPath
        return File(receiveDir, rawPath).absolutePath
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < MAX_HEADER) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
        return null
    }

    private fun parseQuery(q: String): Map<String, String> =
        net.xinkong.furagent.shared.util.HttpQuery.parse(q)

    /** 读请求体为 UTF-8 文本。同步包用 Content-Length 或 chunked 传输。 */
    private fun readBodyText(input: InputStream, headers: Map<String, String>): String {
        val len = headers["content-length"]?.toLongOrNull() ?: -1L
        val te = headers["transfer-encoding"]?.lowercase() ?: ""
        return try {
            if (te.contains("chunked")) {
                val buf = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                var total = 0L
                while (true) {
                    val sizeLine = readLine(input) ?: break
                    val size = sizeLine.substringBefore(';').trim().toInt(16)
                    if (size == 0) { readLine(input); break }
                    var read = 0
                    while (read < size) {
                        val n = input.read(buf, 0, minOf(size - read, buf.size))
                        if (n < 0) break
                        out.write(buf, 0, n); read += n; total += n
                    }
                    readLine(input) // CRLF
                    if (total > 32L * 1024 * 1024) break // 上限保护
                }
                out.toString(Charsets.UTF_8.name())
            } else if (len > 0) {
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var remain = len
                while (remain > 0) {
                    val n = input.read(buf, 0, minOf(remain.toInt(), buf.size))
                    if (n < 0) break
                    out.write(buf, 0, n)
                    remain -= n
                }
                String(out.toByteArray(), Charsets.UTF_8)
            } else {
                ""
            }
        } catch (e: Exception) {
            AgentLogger.log("BRIDGE", "readBodyText 失败：${e.message}")
            ""
        }
    }

    private fun respondText(out: OutputStream, code: Int, body: String, contentType: String = "text/plain; charset=utf-8") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        out.write("HTTP/1.1 $code $statusText\r\n".toByteArray())
        out.write("Content-Type: $contentType\r\n".toByteArray())
        out.write("Content-Length: ${bytes.size}\r\n".toByteArray())
        out.write("Connection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }

    private fun respondJson(out: OutputStream, code: Int, body: String) =
        respondText(out, code, body, "application/json; charset=utf-8")

    private fun respondDownload(out: OutputStream, params: Map<String, String>, headOnly: Boolean) {
        val remoteRaw = params["path"] ?: ""
        val remote = resolveRemotePath(remoteRaw)
        val resolved = PathResolver.check(remote).resolved
        if (resolved == null) { respondText(out, 400, "path is empty"); return }
        val f = File(resolved)
        if (!f.exists() || !f.isFile) { respondText(out, 404, "not found"); return }
        respondFile(out, f, headOnly = headOnly)
    }

    private fun respondFile(out: OutputStream, f: File, headOnly: Boolean = false) {
        out.write("HTTP/1.1 200 OK\r\n".toByteArray())
        out.write("Content-Type: application/octet-stream\r\n".toByteArray())
        out.write(
            "Content-Disposition: attachment; filename=\"${f.name.replace("\"", "_")}\"\r\n"
                .toByteArray()
        )
        out.write("Content-Length: ${f.length()}\r\n".toByteArray())
        out.write("Connection: close\r\n\r\n".toByteArray())
        if (!headOnly) f.inputStream().use { it.copyTo(out, 128 * 1024) }
        out.flush()
    }

    private fun writeBody(input: InputStream, target: File, len: Long) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".part")
        var written = 0L
        tmp.outputStream().use { out ->
            var remaining = len
            val buf = ByteArray(128 * 1024)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
                written += n
            }
        }
        // 声明长度与实际写入不一致时拒绝 rename，避免半截文件被当成功接收。
        // 抛异常给上层 upload 分支（会捕获并 500），不再假装 200 ok。
        if (written != len) {
            try { tmp.delete() } catch (_: Exception) { }
            throw RuntimeException("上传不完整：声明 $len 字节，实际写入 $written 字节")
        }
        if (!tmp.renameTo(target)) {
            // rename 跨挂载点失败时流式拷贝，避免 readBytes() 把几 GB 文件整块读进内存导致 OOM
            tmp.inputStream().use { src ->
                target.outputStream().use { out -> src.copyTo(out, 128 * 1024) }
            }
            tmp.delete()
        }
    }

    /**
     * 处理 HTTP/1.1 chunked 传输编码的请求体。
     *
     * OkHttp 的 asRequestBody 在部分情况下（尤其小文件）会使用 chunked 编码，
     * 不带 Content-Length。旧实现只认 Content-Length，导致小文件上传直接 400。
     *
     * chunked 格式：
     *   <hex 长度>\r\n<数据>\r\n ... 0\r\n\r\n
     */
    private fun writeBodyChunked(input: InputStream, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".part")
        tmp.outputStream().use { out ->
            while (true) {
                val sizeLine = readLine(input) ?: break
                // chunk 扩展（;xxx）忽略
                val hex = sizeLine.substringBefore(';').trim()
                if (hex.isEmpty()) break
                val size = hex.toLongOrNull(16) ?: break
                if (size == 0L) {
                    // 末尾可能有 trailer，读到空行为止
                    while (true) {
                        val trailer = readLine(input) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                var remaining = size
                val buf = ByteArray(128 * 1024)
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
                // 每个 chunk 后面跟一个 CRLF
                readLine(input)
            }
        }
        if (!tmp.renameTo(target)) {
            tmp.inputStream().use { src ->
                target.outputStream().use { out -> src.copyTo(out, 128 * 1024) }
            }
            tmp.delete()
        }
    }
}