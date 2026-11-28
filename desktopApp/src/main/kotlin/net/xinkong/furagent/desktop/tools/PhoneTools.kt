package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.intIn
import net.xinkong.furagent.shared.util.lower

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.*
import net.xinkong.furagent.desktop.bridge.BridgeServer
import net.xinkong.furagent.desktop.core.DownloadManager
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.shared.BridgeMessage
import net.xinkong.furagent.shared.BridgeToolList
import net.xinkong.furagent.shared.EndpointId
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.util.FileNaming
import net.xinkong.furagent.shared.util.FileTransferSupport
import net.xinkong.furagent.shared.util.formatFileSize
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

object PhoneTools {

    private const val MAX_FILE_BYTES = 10L * 1024 * 1024

    data class ClientHttpInfo(val port: Int, val token: String, val deviceName: String)
    private val clientHttpMap = ConcurrentHashMap<String, ClientHttpInfo>()

    /**
     * 共享 OkHttpClient，避免每次传文件都新建连接池和线程池。
     *
     * - upload：读写都无超时，大文件传输不打断
     * - short：读 60 秒，用于 delete 等短请求
     */
    private val sharedUploadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private val sharedShortClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    fun registerClientHttp(clientId: String, port: Int, token: String, deviceName: String) {
        clientHttpMap[clientId] = ClientHttpInfo(port, token, deviceName)
    }

    fun getClientHttp(clientId: String): ClientHttpInfo? = clientHttpMap[clientId]

    fun removeClientHttp(clientId: String) {
        clientHttpMap.remove(clientId)
    }

    fun hasPhoneHttp(): Boolean = clientHttpMap.values.any { it.port > 0 && it.token.isNotBlank() }

    /**
     * 取（或补取）某台手机的 HTTP 端口信息。
     *
     * 手机只在 hello 握手时上报一次端口。若握手那一刻手机 HTTP 服务还没起来
     * （端口=0），桌面端会一直记着「未就绪」，实际只是信息过期。
     * 这里主动发 request_device_info 让手机重报一次，最多等 3 秒。
     */
    private suspend fun ensureClientHttp(
        clientId: String,
        timeoutMs: Long = 3000L
    ): ClientHttpInfo? {
        clientHttpMap[clientId]?.let { if (it.port > 0 && it.token.isNotBlank()) return it }
        val id = UUID.randomUUID().toString()
        if (!BridgeServer.sendTo(clientId, BridgeMessage.requestDeviceInfo(id, EndpointId.PC))) {
            return clientHttpMap[clientId]?.takeIf { it.port > 0 && it.token.isNotBlank() }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            clientHttpMap[clientId]?.let { if (it.port > 0 && it.token.isNotBlank()) return it }
            delay(100.milliseconds)
        }
        return clientHttpMap[clientId]?.takeIf { it.port > 0 && it.token.isNotBlank() }
    }

    /** 第一台在线手机的 client_id，作为需要指定设备时的默认值。 */
    fun firstPhoneClientId(): String? = findPhoneClient()

    data class PhoneTool(
        val name: String, val displayName: String,
        val description: String, val paramsSchema: String
    )

    val TOOLS: List<PhoneTool> = listOf(
        PhoneTool(
            name = "phone_list_tools",
            displayName = "列出手机工具",
            description = "List the tools provided by the phone-side FurAgent. Call this before phone_call." +
                    "可选 client_id 指定设备；不填时默认用第一台在线设备。" +
                    "多设备场景先用 phone_status 查所有在线设备的 client_id。" +
                    "手机端离线时 phone_* 工具会失败。",
            paramsSchema = """{"type":"object","properties":{"client_id":{"type":"string"}}}"""
        ),
        PhoneTool(
            name = "phone_call",
            displayName = "调用手机工具",
            description = "Have the phone-side FurAgent execute a tool and return the result. The tool name must really exist on the phone side." +
                    "可选 client_id 指定设备；不填时默认用第一台在线设备。",
            paramsSchema = """{"type":"object","properties":{"tool":{"type":"string"},"args":{"type":"object"},"timeout":{"type":"integer"},"client_id":{"type":"string"}},"required":["tool"]}"""
        ),
        PhoneTool(
            name = "phone_status",
            displayName = "手机连接状态",
            description = "Check phone-side connection status and list online clients (including MAC addresses)." +
                    "返回的 client_id 可用于其它 phone_* 工具指定设备。",
            paramsSchema = """{"type":"object","properties":{}}"""
        ),
        PhoneTool(
            name = "phone_send_file",
            displayName = "发送文件到手机",
            description = "Send a file from the PC to the phone. Large files automatically use the HTTP channel." +
                    "可选 client_id 指定设备；不填时默认用第一台在线设备。",
            paramsSchema = """{"type":"object","properties":{"local_path":{"type":"string"},"remote_path":{"type":"string"},"client_id":{"type":"string"}},"required":["local_path"]}"""
        ),
        PhoneTool(
            name = "phone_receive_file",
            displayName = "从手机接收文件",
            description = "Pull a file from the phone to the PC. Large files automatically use the HTTP channel (async download, non-blocking)." +
                    "可选 client_id 指定设备；不填时默认用第一台在线设备。",
            paramsSchema = """{"type":"object","properties":{"remote_path":{"type":"string"},"local_path":{"type":"string"},"client_id":{"type":"string"}},"required":["remote_path"]}"""
        ),
    )

    private val pending = ConcurrentHashMap<String, CompletableDeferred<BridgeMessage>>()
    fun onToolResult(msg: BridgeMessage) { pending.remove(msg.id)?.complete(msg) }

    private fun allPhoneClients(): List<BridgeServer.ClientInfo> =
        BridgeServer.clients.value.filter { it.endpoint == EndpointId.PHONE }

    private fun findPhoneClient(): String? = allPhoneClients().firstOrNull()?.id

    private fun resolveClientId(args: JSONObject): String? {
        val requested = args.str("client_id")
        if (requested.isBlank()) return findPhoneClient()
        val phones = allPhoneClients()
        phones.firstOrNull { it.id == requested }?.let { return it.id }
        phones.firstOrNull { it.id.startsWith(requested) }?.let { return it.id }
        return null
    }

    private fun findHostByClientId(clientId: String): String? {
        val remote = BridgeServer.clients.value.firstOrNull { it.id == clientId }?.remote ?: return null
        return remote.trimStart('/').substringBeforeLast(':').ifBlank { null }
    }

    // ---- 供桌面 sync 工具复用（解析 client_id / 取 HTTP 通道信息）----

    /** 把用户给的 client_id（可前缀）解析成完整在线手机 id。 */
    fun findPhoneClientId(clientId: String): String? {
        val requested = clientId.trim()
        if (requested.isBlank()) return findPhoneClient()
        val phones = allPhoneClients()
        phones.firstOrNull { it.id == requested }?.let { return it.id }
        phones.firstOrNull { it.id.startsWith(requested) }?.let { return it.id }
        return null
    }

    /** 手机 IP（从 WS 远端地址解析）。 */
    fun clientHost(clientId: String): String? = findHostByClientId(clientId)

    /** 手机 HTTP 端口+token；信息过期时主动请求重报。返回 (port, token)。 */
    suspend fun clientHttpInfo(clientId: String): Pair<Int, String>? {
        val info = ensureClientHttp(clientId) ?: return null
        return if (info.port > 0 && info.token.isNotBlank()) info.port to info.token else null
    }

    private fun clientDisplayName(clientId: String): String {
        val c = BridgeServer.clients.value.firstOrNull { it.id == clientId }
        return c?.deviceName?.ifBlank { null } ?: c?.remote ?: clientId.take(8)
    }

    suspend fun execute(name: String, argsJson: String): ToolResult {
        return try {
            val args = if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
            when (name) {
                "phone_status" -> phoneStatus()
                "phone_list_tools" -> phoneListTools(args)
                "phone_call" -> phoneCall(args)
                "phone_send_file" -> phoneSendFile(args)
                "phone_receive_file" -> phoneReceiveFile(args)
                else -> ToolResult.fail("未知手机工具：$name")
            }
        } catch (e: Exception) { ToolResult.fail("执行异常：${e.message}") }
    }

    suspend fun uploadFileToClient(
        clientId: String,
        localFile: File,
        remoteDir: String
    ): Pair<Boolean, String> {
        if (!localFile.exists() || !localFile.isFile) return false to "文件不存在：${localFile.absolutePath}"
        val info = ensureClientHttp(clientId)
            ?: return false to "目标设备未上报文件端口（手机端 HTTP 服务可能未启动），请重连后重试"
        val host = findHostByClientId(clientId) ?: return false to "目标设备 IP 未知"
        if (info.port <= 0 || info.token.isBlank()) return false to "HTTP 信息不完整"

        return try {
            val url = "http://$host:${info.port}/upload" +
                    "?token=${
                        withContext(Dispatchers.IO) {
                            URLEncoder.encode(info.token, "UTF-8")
                        }
                    }" +
                    "&path=${
                        withContext(Dispatchers.IO) {
                            URLEncoder.encode(localFile.name, "UTF-8")
                        }
                    }" +
                    "&dir=${
                        withContext(Dispatchers.IO) {
                            URLEncoder.encode(remoteDir, "UTF-8")
                        }
                    }"
            val client = sharedUploadClient
            val body = localFile.asRequestBody("application/octet-stream".toMediaType())
            withContext(Dispatchers.IO) {
                client.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
                    val text = resp.body.string()
                    if (resp.isSuccessful) {
                        true to "已上传：${localFile.name}（${formatFileSize(localFile.length())}）"
                    } else {
                        false to "HTTP ${resp.code}：$text"
                    }
                }
            }
        } catch (e: Exception) {
            false to "上传失败：${e.message}"
        }
    }

    suspend fun downloadFileFromClient(
        clientId: String,
        remotePath: String,
        localFile: File
    ): Pair<Boolean, String> {
        val info = ensureClientHttp(clientId)
            ?: return false to "目标设备未上报文件端口（手机端 HTTP 服务可能未启动），请重连后重试"
        val host = findHostByClientId(clientId) ?: return false to "目标设备 IP 未知"
        if (info.port <= 0 || info.token.isBlank()) return false to "HTTP 信息不完整"

        val url = "http://$host:${info.port}/download" +
                "?token=${
                    withContext(Dispatchers.IO) {
                        URLEncoder.encode(info.token, "UTF-8")
                    }
                }" +
                "&path=${
                    withContext(Dispatchers.IO) {
                        URLEncoder.encode(remotePath, "UTF-8")
                    }
                }"

        val taskId = DownloadManager.download(url, localFile.absolutePath)
        val result = waitForDownload(taskId, timeoutMs = 60 * 60 * 1000L)
        return result.success to result.output
    }

    suspend fun deleteFileOnClient(
        clientId: String,
        remotePath: String
    ): Pair<Boolean, String> {
        val info = ensureClientHttp(clientId)
            ?: return false to "目标设备未上报文件端口，请重连后重试"
        val host = findHostByClientId(clientId) ?: return false to "IP 未知"
        if (info.port <= 0 || info.token.isBlank()) return false to "HTTP 信息不完整"

        return try {
            val url = "http://$host:${info.port}/delete" +
                    "?token=${
                        withContext(Dispatchers.IO) {
                            URLEncoder.encode(info.token, "UTF-8")
                        }
                    }" +
                    "&path=${
                        withContext(Dispatchers.IO) {
                            URLEncoder.encode(remotePath, "UTF-8")
                        }
                    }"
            val client = sharedShortClient
            withContext(Dispatchers.IO) {
                val body = "".toRequestBody("text/plain".toMediaType())
                client.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
                    val text = resp.body.string()
                    if (resp.isSuccessful) true to "已移入手机回收站"
                    else false to "HTTP ${resp.code}：$text"
                }
            }
        } catch (e: Exception) {
            false to "删除失败：${e.message}"
        }
    }

    suspend fun callRemoteTool(clientId: String, tool: String, args: JSONObject, timeoutSec: Int = 180): ToolResult {
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeMessage>()
        pending[id] = deferred
        return try {
            if (!BridgeServer.sendTo(clientId,
                    BridgeMessage.toolCall(id, EndpointId.PC, tool, args.toString()))) {
                pending.remove(id)
                return ToolResult.fail("发送请求失败")
            }
            val reply = withTimeoutOrNull((timeoutSec * 1000L).milliseconds) { deferred.await() }
            pending.remove(id)
            if (reply == null) return ToolResult.fail("等待响应超时（${timeoutSec}秒）")
            val success = reply.payload["success"] == "true"
            val result = reply.payload["result"] ?: ""
            if (success) ToolResult.ok(result) else ToolResult.fail(result)
        } catch (e: Exception) {
            pending.remove(id)
            ToolResult.fail("失败：${e.message}")
        }
    }

    private fun phoneStatus(): ToolResult {
        val phoneClients = allPhoneClients()
        val sb = StringBuilder()
        sb.append("手机端在线客户端数：${phoneClients.size}\n")
        sb.append("HTTP 通道：${if (hasPhoneHttp()) "至少一台已就绪" else "均未就绪"}\n\n")
        if (phoneClients.isEmpty()) {
            sb.append("(手机端未连接)")
        } else {
            sb.append("在线设备列表：\n\n")
            phoneClients.forEachIndexed { i, c ->
                val http = clientHttpMap[c.id]
                val httpText = if (http != null && http.port > 0 && http.token.isNotBlank())
                    "HTTP 就绪（端口 ${http.port}）"
                else "HTTP 未就绪"
                sb.append("${i + 1}. 名称：${c.deviceName.ifBlank { "未知" }}\n")
                sb.append("   client_id：${c.id}\n")
                sb.append("   地址：${c.remote.trimStart('/')}\n")
                if (c.mac.isNotBlank()) sb.append("   MAC：${c.mac}\n")
                sb.append("   连接时间：")
                    .append(
                        DateFormats.timeFormatter()
                        .format(Date(c.connectedAt)))
                    .append("\n")
                sb.append("   HTTP 通道：$httpText\n\n")
            }
            sb.append("调用其它 phone_* 工具时，用参数 client_id=<上面的 id> 指定设备；不填则默认用第一台。")
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun phoneListTools(args: JSONObject): ToolResult {
        val clientId = resolveClientId(args)
            ?: return ToolResult.fail(
                "未找到目标手机（可能未连接，或 client_id 无效）。先用 phone_status 查看在线设备。"
            )

        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeMessage>()
        pending[id] = deferred
        return try {
            if (!BridgeServer.sendTo(clientId, BridgeMessage.listTools(id, EndpointId.PC))) {
                pending.remove(id); return ToolResult.fail("发送请求失败")
            }
            val reply = withTimeoutOrNull(10_000L.milliseconds) { deferred.await() }
            pending.remove(id)
            if (reply == null) return ToolResult.fail("手机端未响应（10秒超时）")
            val toolsJson = reply.payload["tools"] ?: ""
            if (toolsJson.isBlank()) return ToolResult.ok("手机端没有可用工具")
            val list = BridgeToolList.decodeFromString(toolsJson)
            if (list == null || list.tools.isEmpty()) return ToolResult.ok("手机端没有可用工具")
            val sb = StringBuilder("来自「${clientDisplayName(clientId)}」的 ${list.tools.size} 个工具：\n\n")
            list.tools.forEach { t ->
                sb.append("- ${t.name}")
                if (t.displayName.isNotBlank() && t.displayName != t.name) sb.append("（${t.displayName}）")
                sb.append("\n")
                if (t.description.isNotBlank()) sb.append("  说明：${t.description}\n")
            }
            sb.append("\n用 phone_call 调用：tool=工具名，args={参数}，client_id=${clientId.take(8)}")
            ToolResult.ok(sb.toString())
        } catch (e: Exception) {
            pending.remove(id); ToolResult.fail("失败：${e.message}")
        }
    }

    private suspend fun phoneCall(args: JSONObject): ToolResult {
        val tool = args.str("tool")
        if (tool.isBlank()) return ToolResult.fail("未提供 tool 参数")
        val toolArgs = args.optJSONObject("args") ?: JSONObject()
        val timeoutSec = args.intIn("timeout", 120, 5, 600)
        val clientId = resolveClientId(args)
            ?: return ToolResult.fail(
                "未找到目标手机（可能未连接，或 client_id 无效）。先用 phone_status 查看在线设备。"
            )
        return callRemoteTool(clientId, tool, toolArgs, timeoutSec)
    }

    private suspend fun phoneSendFile(args: JSONObject): ToolResult {
        val localPath = args.str("local_path")
        if (localPath.isBlank()) return ToolResult.fail("未提供 local_path")
        val fileNameHint = FileNaming.extractFileName(args.str("remote_path"))
        val root = File(localPath)
        if (!root.exists()) return ToolResult.fail("本地文件不存在：$localPath")

        // 目录支持：HTTP /upload 的 dir 参数在手机端还原相对目录树。
        val isDir = root.isDirectory
        val files: List<File>
        if (isDir) {
            val collected = FileTransferSupport.collectTransferFiles(root)
                ?: return ToolResult.fail("目录文件数超过 ${FileTransferSupport.MAX_DIR_FILES} 个上限，请分批发送")
            if (collected.isEmpty()) return ToolResult.fail("目录为空：$localPath")
            files = collected
        } else {
            files = listOf(root)
        }

        val clientId = resolveClientId(args)
            ?: return ToolResult.fail(
                "未找到目标手机（可能未连接，或 client_id 无效）。先用 phone_status 查看在线设备。"
            )

        val httpInfo = ensureClientHttp(clientId)
        if (httpInfo != null && httpInfo.port > 0 && httpInfo.token.isNotBlank()) {
            var ok = 0
            var totalBytes = 0L
            val failures = mutableListOf<String>()
            for (f in files) {
                val dir = FileTransferSupport.relativeDir(root, f, isDir)
                val hint = if (isDir) f.name else fileNameHint
                val r = uploadViaPhoneHttp(clientId, f, hint, dir)
                if (!r.success) failures.add("${f.name}: ${r.output}")
                else { ok++; totalBytes += f.length() }
            }
            if (ok == files.size) {
                return if (isDir) ToolResult.ok("已发送目录 $localPath 到「${clientDisplayName(clientId)}」：$ok 个文件（${formatFileSize(totalBytes)}）")
                       else ToolResult.ok("已发送到「${clientDisplayName(clientId)}」：$localPath（${formatFileSize(totalBytes)}）")
            }
            return ToolResult.fail("部分发送：$ok/${files.size} 个成功（${formatFileSize(totalBytes)}）。" +
                    "失败 ${failures.size} 个：${failures.take(5).joinToString("；")}")
        }

        // base64 回退只能写单文件，无 dir 概念
        if (isDir) return ToolResult.fail("发送目录需要 HTTP 直传通道，但手机未上报文件端口。请重新连接手机后再发送目录。")

        val localFile = root
        if (localFile.length() > MAX_FILE_BYTES) {
            return ToolResult.fail(
                "文件过大（${formatFileSize(localFile.length())}），且手机未上报文件端口。" +
                        "大文件必须走 HTTP 直传，请在手机上确认连接状态后重试。"
            )
        }
        val base64 = try {
            Base64.getEncoder().encodeToString(localFile.readBytes())
        } catch (e: Exception) { return ToolResult.fail("读取本地文件失败：${e.message}") }

        val result = callRemoteTool(clientId, "write_file", JSONObject().apply {
            put("path", fileNameHint)
            put("mode", "base64")
            put("data", base64)
        }, 60)

        return if (result.success)
            ToolResult.ok("已发送到「${clientDisplayName(clientId)}」：$localPath（${formatFileSize(localFile.length())}）")
        else ToolResult.fail("发送失败：${result.output}")
    }

    private suspend fun uploadViaPhoneHttp(
        clientId: String,
        localFile: File,
        fileNameHint: String,
        dir: String = ""
    ): ToolResult = withContext(Dispatchers.IO) {
        val info = clientHttpMap[clientId]
            ?: return@withContext ToolResult.fail("手机未上报文件端口，请重连后重试")
        val host = findHostByClientId(clientId)
            ?: return@withContext ToolResult.fail("手机 IP 未知，请重连后重试")
        if (info.port <= 0 || info.token.isBlank()) {
            return@withContext ToolResult.fail("手机上报的文件端口无效（port=${info.port}），请重连后重试")
        }
        try {
            val dirParam = if (dir.isBlank()) "" else "&dir=${URLEncoder.encode(dir, "UTF-8")}"
            val url = "http://$host:${info.port}/upload" +
                    "?token=${URLEncoder.encode(info.token, "UTF-8")}" +
                    "&path=${URLEncoder.encode(fileNameHint, "UTF-8")}" + dirParam
            val client = sharedUploadClient
            val body = localFile.asRequestBody("application/octet-stream".toMediaType())
            client.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
                val text = resp.body.string()
                if (resp.isSuccessful) {
                    ToolResult.ok("已发送到「${clientDisplayName(clientId)}」：${localFile.name}（${formatFileSize(localFile.length())}）")
                } else ToolResult.fail("HTTP ${resp.code}：$text")
            }
        } catch (e: Exception) {
            // 端口可能已过期（手机端服务重启换了端口）：清掉缓存，下次调用会自动重新协商
            if (e is java.net.ConnectException || e is java.net.SocketTimeoutException) {
                clientHttpMap.remove(clientId)
            }
            net.xinkong.furagent.desktop.system.DesktopLogger.warn(
                "PhoneTools",
                "HTTP 上传失败：${e.describe}"
            )
            ToolResult.fail("HTTP 直传失败：${e.describe}")
        }
    }

    private suspend fun phoneReceiveFile(args: JSONObject): ToolResult {
        val remotePath = args.str("remote_path")
        if (remotePath.isBlank()) return ToolResult.fail("未提供 remote_path")

        val clientId = resolveClientId(args)
            ?: return ToolResult.fail(
                "未找到目标手机（可能未连接，或 client_id 无效）。先用 phone_status 查看在线设备。"
            )

        val httpInfo = ensureClientHttp(clientId)
        if (httpInfo != null && httpInfo.port > 0 && httpInfo.token.isNotBlank()) {
            val host = findHostByClientId(clientId)
            if (host != null) {
                val url = "http://$host:${httpInfo.port}/download" +
                        "?token=${
                            withContext(Dispatchers.IO) {
                                URLEncoder.encode(httpInfo.token, "UTF-8")
                            }
                        }" +
                        "&path=${
                            withContext(Dispatchers.IO) {
                                URLEncoder.encode(remotePath, "UTF-8")
                            }
                        }"
                val fileName = FileNaming.extractFileName(remotePath)
                val target = FileNaming.resolveReceiveFile(DesktopSettingsHolder.current.receiveDir, fileName)
                val taskId = DownloadManager.download(url, target.absolutePath)
                return waitForDownload(taskId, timeoutMs = 30 * 60 * 1000L)
            }
        }

        val readResult = callRemoteTool(clientId, "read_file", JSONObject().apply {
            put("path", remotePath)
            put("mode", "base64")
        }, 60)
        if (!readResult.success) return ToolResult.fail("读取手机文件失败：${readResult.output}")
        val base64 = readResult.output.trim()
        if (base64.isBlank()) return ToolResult.fail("手机返回空数据")
        return try {
            // 先按 base64 文本长度估算（4/3 膨胀），避免直接 decode 几 GB 数据先 OOM
            if (base64.length / 4 * 3 > MAX_FILE_BYTES) {
                return ToolResult.fail(
                    "文件过大（约 ${formatFileSize(base64.length / 4 * 3L)}），且手机未上报文件端口，" +
                            "无法走 HTTP 直传。请在手机上确认连接状态后重试。"
                )
            }
            val bytes = Base64.getDecoder().decode(base64)
            if (bytes.size > MAX_FILE_BYTES) return ToolResult.fail("文件过大（${formatFileSize(bytes.size.toLong())}）")
            val fileName = FileNaming.extractFileName(remotePath)
            val target = FileNaming.resolveReceiveFile(DesktopSettingsHolder.current.receiveDir, fileName)
            target.writeBytes(bytes)
            ToolResult.ok("已接收到：${target.absolutePath}（${formatFileSize(bytes.size.toLong())}）")
        } catch (e: Exception) { ToolResult.fail("写入本地文件失败：${e.message}") }
    }

    private suspend fun waitForDownload(taskId: String, timeoutMs: Long): ToolResult {
        val start = System.currentTimeMillis()
        while (true) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                // 不取消后台任务：几 GB 文件在普通 Wi-Fi 下常超过 10 分钟，
                // 旧实现主动 cancel 会把正常传输腰斩并误报失败。
                // 改为返回"仍在进行"，让用户去下载面板看进度。
                return ToolResult.ok(
                    "下载仍在进行中（大文件需要更久），任务 id=$taskId；" +
                            "可在下载面板查看进度，完成后文件会保存到接收目录。"
                )
            }
            val task = DownloadManager.tasks.value.firstOrNull { it.id == taskId }
                ?: return ToolResult.fail("下载任务丢失")
            when (task.status) {
                DownloadManager.Status.COMPLETED ->
                    return ToolResult.ok("已接收到：${task.savePath}（${formatFileSize(task.totalBytes)}）")
                DownloadManager.Status.FAILED ->
                    return ToolResult.fail("下载失败：${task.error ?: "未知错误"}")
                DownloadManager.Status.CANCELLED ->
                    return ToolResult.fail("下载已取消")
                else -> delay(400.milliseconds)
            }
        }
    }
}