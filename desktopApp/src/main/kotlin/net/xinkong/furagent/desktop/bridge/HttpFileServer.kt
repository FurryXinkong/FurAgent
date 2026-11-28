package net.xinkong.furagent.desktop.bridge

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopNotifier
import net.xinkong.furagent.shared.util.FileNaming
import net.xinkong.furagent.shared.util.HttpTokenAuth
import net.xinkong.furagent.shared.util.PairGuard
import net.xinkong.furagent.shared.util.describe
import java.io.File
import java.net.InetSocketAddress
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

object HttpFileServer {

    private const val TOKEN_FILE_NAME = "http_token.txt"

    @Volatile private var executor: ExecutorService? = null
    @Volatile private var server: HttpServer? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = 0
    @Volatile private var preferredPort: Int = 0
    @Volatile private var windowActivator: (() -> Unit)? = null

    fun setWindowActivator(action: () -> Unit) {
        windowActivator = action
    }

    fun start(preferredPort: Int): Pair<Int, String> {
        if (server != null) return port to token
        this.preferredPort = preferredPort
        // token 从持久化文件读，首次生成后不再变
        token = loadOrCreateToken()

        val candidates = listOf(preferredPort, 0)
        for (p in candidates) {
            try {
                val s = HttpServer.create(InetSocketAddress(p), 0)
                // 从 4 提升到 16
                val ex = Executors.newFixedThreadPool(16) { r ->
                    Thread(r, "HttpFileServer-worker").apply { isDaemon = true }
                }
                s.executor = ex
                executor = ex

                s.createContext("/ping") { ex -> handlePing(ex) }
                s.createContext("/pair") { ex -> handlePair(ex) }
                s.createContext("/download") { ex -> handleDownload(ex) }
                s.createContext("/upload") { ex -> handleUpload(ex) }
                s.createContext("/delete") { ex -> handleDelete(ex) }
                s.createContext("/sync_pull") { ex -> handleSyncPull(ex) }
                s.createContext("/sync_push") { ex -> handleSyncPush(ex) }
                s.createContext("/sync_fingerprint") { ex -> handleSyncFingerprint(ex) }
                s.createContext("/memory_delete") { ex -> handleMemoryDelete(ex) }
                s.start()
                server = s
                port = s.address.port
                DesktopLogger.info("HttpServer", "已启动 :$port（短码=${getShortCode()}）")
                return port to token
            } catch (e: Exception) {
                DesktopLogger.warn("HttpServer", "端口 $p 启动失败：${e.describe}")
            }
        }
        DesktopLogger.error("HttpServer", "所有端口均启动失败")
        port = 0
        token = ""
        return -1 to ""
    }

    fun stop() {
        try { server?.stop(0) } catch (e: Exception) {
            DesktopLogger.warn("HttpServer", "stop server 异常：${e.message}")
        }
        try { executor?.shutdownNow() } catch (e: Exception) {
            DesktopLogger.warn("HttpServer", "shutdownNow 异常：${e.message}")
        }
        server = null
        executor = null
        port = 0
        token = ""
        DesktopLogger.info("HttpServer", "已停止")
    }

    fun getPort(): Int = port
    fun getToken(): String = token
    fun isRunning(): Boolean = server != null

    /**
     * 按需启动 / 重启。
     *
     * 启动时若端口全被占用，port 会留在 0，之后 welcome 一直下发 0，
     * 手机端就会永远认为「HTTP 通道未就绪」。握手时调用本方法就地重试。
     */
    fun ensureStarted(): Int {
        if (server != null && port > 0) return port
        return start(if (preferredPort > 0) preferredPort else 0).first
    }

    /**
     * 从 token 派生的短码（6 位大写 HEX）。
     * SHA-256(token) 前 3 字节转 16 进制。单向，泄露也无法反推 token。
     */
    fun getShortCode(): String = deriveShortCode(token)

    /** 手机端输入的三组数字配对码。 */
    fun getPairCode(): String =
        net.xinkong.furagent.shared.util.HttpTokenCodec.derivePairCode(token)

    /**
     * 主动刷新 token。
     */
    fun refreshToken(): String {
        val newToken = UUID.randomUUID().toString().replace("-", "")
        try {
            File(DesktopPaths.configDir(), TOKEN_FILE_NAME).writeText(newToken, Charsets.UTF_8)
        } catch (e: Exception) {
            DesktopLogger.warn(
                "HttpServer",
                "刷新 token 写盘失败：${e.describe}"
            )
        }
        token = newToken
        DesktopLogger.info("HttpServer", "HTTP token 已刷新（短码=${getShortCode()}）")
        return newToken
    }

    private fun loadOrCreateToken(): String {
        return try {
            val f = File(DesktopPaths.configDir(), TOKEN_FILE_NAME)
            if (f.exists()) {
                val t = f.readText(Charsets.UTF_8).trim()
                if (t.length >= 16) {
                    DesktopLogger.info(
                        "HttpServer",
                        "HTTP token 已从磁盘加载（短码=${deriveShortCode(t)}）"
                    )
                    return t
                }
            }
            val newToken = UUID.randomUUID().toString().replace("-", "")
            f.writeText(newToken, Charsets.UTF_8)
            DesktopLogger.info("HttpServer", "HTTP token 已生成（短码=${deriveShortCode(newToken)}）")
            newToken
        } catch (e: Exception) {
            DesktopLogger.warn(
                "HttpServer",
                "读写 token 文件失败，使用临时 token：${e.describe}"
            )
            UUID.randomUUID().toString().replace("-", "")
        }
    }

    private fun deriveShortCode(t: String): String =
        net.xinkong.furagent.shared.util.HttpTokenCodec.deriveShortCode(t)

    private fun handlePing(ex: HttpExchange) {
        try {
            // 诊断增强 返回端口、短码、receiveDir，方便用户用浏览器直接测：
            //   http://127.0.0.1:<port>/ping?token=<token>
            // 能看到这段文本就说明 HTTP 服务本身没问题，问题在网络/端口/防火墙。
            val receiveDir = try { DesktopSettingsHolder.current.receiveDir } catch (_: Throwable) { "?" }
            val writable = try { File(receiveDir).let { !it.exists() || it.canWrite() } } catch (_: Throwable) { false }
            val body = buildString {
                append("ok\n")
                append("port=").append(port).append('\n')
                // 安全：/ping 不校验 token，若返回 shortCode 则局域网任何人可
                // 两步（/ping 拿短码 → /pair 换 token）绕过鉴权。短码只在 UI/日志展示。
                append("tokenLength=").append(token.length).append('\n')
                append("receiveDir=").append(receiveDir).append('\n')
                append("receiveDirWritable=").append(writable).append('\n')
            }
            respond(ex, 200, body, "text/plain")
        } catch (e: Exception) {
            DesktopLogger.warn("HttpServer", "handlePing 异常：${e.message}")
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /**
     * pair 端点。
     * 用短码作为凭证换真 token，不需要 token 前置校验。
     */
    private fun handlePair(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "GET") {
                respond(ex, 405, "method not allowed", "text/plain")
                return
            }
            val source = ex.remoteAddress?.toString() ?: "unknown"
            if (!PairGuard.allowed(source)) {
                respond(ex, 429, "too many attempts", "text/plain")
                return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val code = (params["code"] ?: "").trim().uppercase()
            if (code.isBlank()) {
                respond(ex, 400, "missing code", "text/plain")
                return
            }
            val expected = getShortCode()
            val pairCode = net.xinkong.furagent.shared.util.HttpTokenCodec.derivePairCode(token)
            if (expected.isBlank() || (code != expected && code != pairCode)) {
                PairGuard.noteFailure(source)
                DesktopLogger.warn(
                    "HttpServer",
                    "pair 配对码错误（来自 $source）"
                )
                respond(ex, 403, "invalid code", "text/plain")
                return
            }

            respond(ex, 200, """{"token":"$token"}""", "application/json")
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handlePair 异常：${e.describe}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /**
     * 解析 HTTP 请求里的 path 参数。
     *
     * 仅做 canonicalPath 展开（`..` 与软链），得到规范化绝对路径；
     * 不对任何目录做拒绝，桌面端允许用户下载任意文件，
     * 路径能否读取交由操作系统权限决定。
     */
    private fun resolveRemotePath(rawPath: String): String? {
        if (rawPath.isBlank()) return null
        val file = if (rawPath.startsWith("/") || rawPath.contains(":\\")) {
            File(rawPath)
        } else {
            File(DesktopSettingsHolder.current.receiveDir, rawPath)
        }
        return try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
    }

    private fun handleDownload(ex: HttpExchange) {
        try {
            // 支持 HEAD：DownloadEngine.probe() 用 HEAD 探测长度，旧实现只认 GET 会 405。
            if (ex.requestMethod != "GET" && ex.requestMethod != "HEAD") {
                respond(ex, 405, "method not allowed", "text/plain")
                return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn("HttpServer", "download token 校验失败：${ex.remoteAddress}")
                respond(ex, 403, "forbidden", "text/plain")
                return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val rawPath = params["path"] ?: run {
                respond(ex, 400, "missing path", "text/plain")
                return
            }
            // resolveRemotePath 仅在空路径时返回 null
            val actualPath = resolveRemotePath(rawPath) ?: run {
                respond(ex, 400, "path is empty", "text/plain")
                return
            }
            val file = File(actualPath)
            if (!file.exists() || !file.isFile) {
                DesktopLogger.warn("HttpServer", "download 文件不存在：$actualPath")
                respond(ex, 404, "not found", "text/plain")
                return
            }
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.responseHeaders.add(
                "Content-Disposition",
                "attachment; filename=\"${file.name.replace("\"", "_")}\""
            )
            val actualLen = file.length()
            // 用固定长度响应代替 chunked(0)：客户端能拿到 Content-Length，
            // 进度条可用，且手机端 PcBridgeClient 的「声明长度 vs 实收」完整性校验重新生效。
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.set("Content-Length", actualLen.toString())
                ex.sendResponseHeaders(200, -1L)
                return
            }
            ex.sendResponseHeaders(200, actualLen)
            var written = 0L
            file.inputStream().use { input ->
                ex.responseBody.use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        written += n
                    }
                }
            }
            if (written != actualLen) {
                DesktopLogger.warn(
                    "HttpServer",
                    "download 字节数不符：声明 $actualLen 实际 $written"
                )
            }
            // 诊断加强 下载完成打完整日志：路径 + 字节数 + 远端地址。
            // 手机端"下载不了"时对照本端日志，能一眼判断请求到底有没有到达。
            DesktopLogger.info(
                "HttpServer",
                "download 已发送：$actualPath（${formatSize(file.length())}）→ ${ex.remoteAddress}"
            )
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleDownload 异常：${e.describe}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /** 同步：对端拉取本机数据快照（打包成 sync bundle JSON）。 */
    private fun handleSyncPull(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "GET") {
                respond(ex, 405, "method not allowed", "text/plain"); return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn(
                    "HttpServer",
                    "sync_pull token 校验失败：${BridgeServer.deviceLabelForAddress(ex.remoteAddress?.toString())}"
                )
                respond(ex, 403, "forbidden", "text/plain"); return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val sectionsArg = params["sections"]
            val sections = if (sectionsArg.isNullOrBlank()) emptySet()
                           else sectionsArg.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
            val device = params["device"]?.takeIf { it.isNotBlank() } ?: "phone"
            val peer = BridgeServer.deviceLabelForAddress(ex.remoteAddress?.toString())
            DesktopLogger.debug(
                "HttpServer",
                "sync_pull 请求 | 来源设备=$peer | 目标角色=$device | " +
                        "sections=${if (sections.isEmpty()) "all" else sections.joinToString(",")}"
            )
            val text = DesktopSyncBridge.export(device, sections)
            respond(ex, 200, text, "application/json; charset=utf-8")
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleSyncPull 异常：${e.message}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /** 同步：接收对端 sync bundle 并按 LWW 合并。confirm=false 只预演。 */
    private fun handleSyncPush(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "POST") {
                respond(ex, 405, "method not allowed", "text/plain"); return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn(
                    "HttpServer",
                    "sync_push token 校验失败：${BridgeServer.deviceLabelForAddress(ex.remoteAddress?.toString())}"
                )
                respond(ex, 403, "forbidden", "text/plain"); return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val dryRun = params["confirm"]?.equals("true", ignoreCase = true) != true
            val text = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if (text.isBlank()) {
                respond(ex, 400, "empty body", "text/plain"); return
            }
            val peer = BridgeServer.deviceLabelForAddress(ex.remoteAddress?.toString())
            DesktopLogger.debug(
                "HttpServer",
                "sync_push 请求 | 来源设备=$peer | ${text.length} 字符 | confirm=${!dryRun}"
            )
            val report = DesktopSyncBridge.apply(text, dryRun, origin = "HTTP $peer")
            respond(ex, 200, report.render(), "text/plain; charset=utf-8")
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleSyncPush 异常：${e.message}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /** 接收对端即时删除广播：只删本地、写墓碑，不回广播（避免 ping-pong）。 */
    private fun handleMemoryDelete(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "POST") {
                respond(ex, 405, "method not allowed", "text/plain"); return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn("HttpServer", "memory_delete token 校验失败：${ex.remoteAddress}")
                respond(ex, 403, "forbidden", "text/plain"); return
            }
            val text = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val ids = net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast.parse(text)
            ids.forEach { net.xinkong.furagent.desktop.data.MemoryStore.remove(it) }
            DesktopLogger.info(
                "HttpServer",
                "收到对端即时删除广播：${ids.size} 条 | 来源=${ex.remoteAddress}"
            )
            respond(ex, 200, "deleted ${ids.size}", "text/plain; charset=utf-8")
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleMemoryDelete 异常：${e.message}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    /** 同步：返回本机指纹（不传全量数据），供对端判断是否一致。 */
    private fun handleSyncFingerprint(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "GET") {
                respond(ex, 405, "method not allowed", "text/plain"); return
            }
            if (!checkToken(ex)) {
                respond(ex, 403, "forbidden", "text/plain"); return
            }
            val fp = DesktopSyncBridge.fingerprint()
            respond(ex, 200, fp, "text/plain; charset=utf-8")
        } catch (e: Exception) {
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    private fun handleUpload(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "POST") {
                respond(ex, 405, "method not allowed", "text/plain")
                return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn("HttpServer", "upload token 校验失败：${ex.remoteAddress}")
                respond(ex, 403, "forbidden", "text/plain")
                return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val rawPath = params["path"] ?: ""
            val dirParam = params["dir"] ?: ""

            val fileName = FileNaming.extractFileName(rawPath)
            val receiveDir = DesktopSettingsHolder.current.receiveDir

            val targetDir: File = if (dirParam.isNotBlank()) {
                // 与 AndroidHttpFileServer 对齐：过滤盘符/冒号，防止 dir=C:\Windows
                // 经 File(parent, child) 忽略父目录而写到任意绝对路径。
                val safeDir = dirParam.replace("\\", "/").split("/")
                    .filter { it.isNotBlank() && it != "." && it != ".." && !it.contains(":") }
                    .joinToString(File.separator)
                val candidate = File(receiveDir, safeDir)
                // 最终以 canonicalPath 兜底校验，确保仍落在 receiveDir 之内。
                val recvCanonical = File(receiveDir).canonicalPath
                val candidateCanonical = candidate.canonicalPath
                if (candidateCanonical != recvCanonical && !candidateCanonical.startsWith(recvCanonical + File.separator)) {
                    DesktopLogger.warn("HttpServer", "upload dir 越界已拦截：dir=$dirParam → $candidateCanonical")
                    respond(ex, 400, "invalid dir", "text/plain"); return
                }
                candidate
            } else {
                File(receiveDir)
            }
            if (!targetDir.exists()) targetDir.mkdirs()
            // 诊断增强 记录本次上传的落点，失败时能一眼看出是目录不可写还是别的
            DesktopLogger.info(
                "HttpServer",
                "upload 请求：rawPath=$rawPath dir=$dirParam → targetDir=${targetDir.absolutePath}（存在=${targetDir.exists()} 可写=${targetDir.canWrite()}）"
            )

            val target = FileNaming.resolveReceiveFile(targetDir.absolutePath, fileName)
            target.parentFile?.mkdirs()

            // B1/B3 .part 临时文件落点：
            //   - 与 target 同盘时落 ~/.furagent/temp/（不污染用户接收目录），完成后 rename（快）
            //   - 不同盘时直接在 target 目录写 .part（同目录 rename 必成功，避免跨盘全量拷贝）
            // 用唯一名避免并发上传同名文件互相覆盖。
            val sameDrive = sameDrive(DesktopPaths.tempDir(), target.parentFile ?: target)
            val tmp = if (sameDrive) {
                File(DesktopPaths.tempDir(), "upload_${UUID.randomUUID()}.part")
            } else {
                File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.part")
            }
            // F6/诊断加强 原实现 input.copyTo 读到 EOF 就 rename，
            // 客户端提前断流（断网/代理超时/手机切后台）时只会写入一部分，
            // 但仍然 respond 200 ok，用户看到"上传成功"实际文件已损坏。
            // 现在校验 Content-Length 与实写字节数，不一致直接 500，不再假装成功。
            val declaredLen = ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: -1L
            var writtenLen = 0L
            try {
                ex.requestBody.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            writtenLen += n
                        }
                    }
                }
                if (declaredLen > 0 && writtenLen != declaredLen) {
                    throw RuntimeException("上传不完整：声明 $declaredLen 字节，实际写入 $writtenLen 字节")
                }
                // renameTo 失败时用流式 copyTo，避免 readBytes() 大文件 OOM。
                if (!tmp.renameTo(target)) {
                    tmp.inputStream().use { input ->
                        target.outputStream().use { out ->
                            input.copyTo(out, bufferSize = 128 * 1024)
                        }
                    }
                }
            } catch (e: Exception) {
                DesktopLogger.warn(
                    "HttpServer",
                    "upload 失败：声明=$declaredLen 实际=$writtenLen 临时文件=${tmp.absolutePath} " +
                            "${e.describe}"
                )
                try { respond(ex, 500, "upload failed: ${e.message}", "text/plain") } catch (_: Exception) { }
                return
            } finally {
                // 无论成功与否都清理临时文件（rename 成功后 tmp 已不存在，delete 无害）
                if (tmp.exists()) tmp.delete()
            }
            val size = target.length()
            respond(ex, 200, "ok: ${target.absolutePath} (${formatSize(size)})", "text/plain")
            DesktopLogger.info(
                "HttpServer",
                "upload 已接收：${target.absolutePath}（${formatSize(size)}）声明=$declaredLen 实际=$writtenLen"
            )

            try {
                DesktopNotifier.notify("已接收到文件", "${target.name}（${formatSize(size)}）")
            } catch (e: Exception) {
                DesktopLogger.warn("HttpServer", "接收通知失败：${e.message}")
            }
            try {
                windowActivator?.invoke()
            } catch (e: Exception) {
                DesktopLogger.warn("HttpServer", "windowActivator 失败：${e.message}")
            }
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleUpload 异常：${e.describe}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    private fun handleDelete(ex: HttpExchange) {
        try {
            if (ex.requestMethod != "POST") {
                respond(ex, 405, "method not allowed", "text/plain")
                return
            }
            if (!checkToken(ex)) {
                DesktopLogger.warn("HttpServer", "delete token 校验失败：${ex.remoteAddress}")
                respond(ex, 403, "forbidden", "text/plain")
                return
            }
            val params = parseQuery(ex.requestURI.query ?: "")
            val rawPath = params["path"] ?: run {
                respond(ex, 400, "missing path", "text/plain")
                return
            }
            // resolveRemotePath 仅在空路径时返回 null
            val actualPath = resolveRemotePath(rawPath) ?: run {
                respond(ex, 400, "path is empty", "text/plain")
                return
            }
            val file = File(actualPath)
            if (!file.exists()) {
                DesktopLogger.warn("HttpServer", "delete 文件不存在：$actualPath")
                respond(ex, 404, "not found", "text/plain")
                return
            }
            // 不真删，移入回收站（~/.furagent/temp/trash），由用户决定何时清空。
            val r = net.xinkong.furagent.shared.tools.TrashHelper.moveToTrash(file)
            DesktopLogger.info(
                "HttpServer",
                "delete ${if (r.ok) "已移入回收站" else "失败"}：$actualPath -> ${r.trashPath}"
            )
            respond(ex, if (r.ok) 200 else 500, if (r.ok) "ok" else "delete failed: ${r.message}", "text/plain")
        } catch (e: Exception) {
            DesktopLogger.error("HttpServer", "handleDelete 异常：${e.describe}")
            try { respond(ex, 500, "error: ${e.message}", "text/plain") } catch (_: Exception) { }
        } finally {
            try { ex.close() } catch (_: Exception) { }
        }
    }

    private fun checkToken(ex: HttpExchange): Boolean {
        // token 未初始化时拒绝所有请求，
        // 避免 ?token= 空串绕过（与 AndroidHttpFileServer 对齐）。
        if (token.isBlank()) return false
        val fromHeader = ex.requestHeaders.getFirst(HttpTokenAuth.HEADER)
        if (!fromHeader.isNullOrBlank() && fromHeader == token) return true
        val params = parseQuery(ex.requestURI.query ?: "")
        return params["token"] == token
    }

    /** 判断两个路径是否在同一盘符（Windows 比较根，如 C:\ / D:\；非 Windows 比较根路径）。 */
    private fun sameDrive(a: File, b: File): Boolean {
        val ra = a.absoluteFile.toPath().root
        val rb = b.absoluteFile.toPath().root
        return ra != null && ra == rb
    }

    private fun parseQuery(q: String): Map<String, String> =
        net.xinkong.furagent.shared.util.HttpQuery.parse(q)

    private fun respond(ex: HttpExchange, code: Int, body: String, contentType: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", contentType)
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    // 统一到 shared/util/Format.formatFileSize
    private fun formatSize(bytes: Long): String =
        net.xinkong.furagent.shared.util.formatFileSize(bytes)
}