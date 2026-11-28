package net.xinkong.furagent.tools

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.*
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.data.KnownPcStore
import net.xinkong.furagent.shared.util.FileNaming
import net.xinkong.furagent.shared.util.FileTransferSupport
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.util.formatFileSize
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 让手机端 AI 能够访问电脑端能力的工具集。
 *
 * 文件传输安全模型：
 *  - 电脑推文件给手机：手机端 PcBridgeClient 拦截 write_file，强制落 pcReceiveDir
 *  - 手机推文件给电脑：电脑端 BridgeServer 拦截 write_file，强制落 receiveDir
 *  - 手机→手机：通过电脑中转（relay）
 */
object RemoteTools {

    private const val MAX_TRANSFER_BYTES = 10L * 1024 * 1024

    /** 最近一次 HTTP 直传失败的真实原因，用于如实回报而不是笼统说「未就绪」。 */
    @Volatile
    private var lastHttpError: String = ""

    // HTTP 流式传输客户端：文件走电脑 /upload /download 端点，
    // 分块过网、不整块进内存，没有 base64 通道的大小限制
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    val TOOLS = setOf("pc")

    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String = when (name) {
        "pc" -> doPc(args, settings, context)
        else -> "未实现的远程工具：$name"
    }

    private suspend fun doPc(
        args: JSONObject, settings: AppSettings, context: Context
    ): String {
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "status" -> doPcStatus(context)
            "list_tools" -> doPcListTools()
            "call" -> doPcCall(args, settings)
            "send_file" -> doPcSendFile(args, settings)
            "receive_file" -> doPcReceiveFile(args, settings)
            "wake" -> doPcWake(args, context)
            "known" -> doPcKnown(context)
            "relay" -> doPcRelay(args, settings)
            "peers" -> doPcPeers()
            "relay_status" -> doPcRelayStatus(args)
            "sync" -> doPcSync(args, context)
            "disconnect" -> doPcDisconnect()
            "connect" -> doPcConnect(context, settings)
            "auto_sync" -> doPcAutoSync(args, context)
            else -> "失败：op 只能是 status / list_tools / call / send_file / receive_file / wake / known / relay / peers / relay_status / sync / disconnect / connect / auto_sync"
        }
    }

    private fun doPcStatus(context: Context): String {
        net.xinkong.furagent.data.SyncSettings.init(context)
        val status = PcBridgeClient.status.value
        val err = PcBridgeClient.lastError.value
        return buildString {
            append("电脑桥接状态：")
            append(
                when (status) {
                    PcBridgeClient.Status.CONNECTED -> "已连接"
                    PcBridgeClient.Status.CONNECTING -> "连接中"
                    PcBridgeClient.Status.DISCONNECTED -> "未连接"
                }
            )
            append("\n")
            val mac = PcBridgeClient.getPcMac()
            if (mac.isNotBlank()) append("电脑 MAC：$mac\n")
            val deviceName = PcBridgeClient.pcDeviceName.value
            if (deviceName.isNotBlank()) append("电脑名称：$deviceName\n")
            val localMac = PcBridgeClient.getLocalMac()
            if (localMac.isNotBlank()) append("本机 MAC：$localMac\n")
            if (err.isNotBlank() && status != PcBridgeClient.Status.CONNECTED) {
                append("最近错误：$err\n")
            }
            append("远端工具数：${PcBridgeClient.remoteTools.value.size}\n")
            append("自动同步：${if (net.xinkong.furagent.data.SyncSettings.autoSyncOnConnect) "开启" else "关闭"}\n")
            append("sections 合法值：sessions,memory,kb,playbook,mcp,diary,scripts（逗号分隔；不传=全部）\n")
            append("连接控制：op=disconnect 断开 / op=connect 重连 / op=auto_sync 开关自动同步")
        }
    }

    private suspend fun doPcListTools(): String {
        if (!PcBridgeClient.isConnected()) {
            return "失败：未连接到电脑。请确认电脑端 FurAgent Desktop 已启动，" +
                    "并且在手机端设置里填写了电脑 IP 和端口。"
        }
        PcBridgeClient.refreshRemoteTools()
        val list = PcBridgeClient.remoteTools.value
        if (list.isEmpty()) {
            return "电脑端暂时没有可用工具。"
        }
        val sb = StringBuilder("电脑端共 ${list.size} 个工具：\n\n")
        list.forEach { t ->
            sb.append("- ${t.name}")
            if (t.displayName.isNotBlank() && t.displayName != t.name) {
                sb.append("（${t.displayName}）")
            }
            sb.append("\n")
            if (t.description.isNotBlank()) {
                sb.append("  说明：${t.description}\n")
            }
            if (t.paramsJson.isNotBlank()) {
                sb.append("  参数：${t.paramsJson.take(200)}\n")
            }
        }
        sb.append("\n用 op=call 调用：tool=工具名，args={参数对象}")
        return sb.toString()
    }

    private suspend fun doPcCall(
        args: JSONObject, settings: AppSettings, skipConfirm: Boolean = false
    ): String {
        val tool = args.optString("tool", "").trim()
        if (tool.isBlank()) return "失败：未提供 tool 参数"

        // 远程调用确认（默认关闭）。桥接本身已有 token 认证，
        // 这里补的是「AI 主动发起」这一侧的显式人工授权。
        if (settings.requireConfirmRemoteCall && !skipConfirm) {
            val preview = args.optJSONObject("args")?.toString()?.take(400) ?: "{}"
            val approved = net.xinkong.furagent.core.ConfirmationBroker.request(
                "远程工具调用确认",
                "AI 请求让电脑端 FurAgent 执行工具「$tool」。\n\n参数：$preview\n\n是否允许？"
            )
            if (!approved) return "User rejected the remote tool call (requireConfirmRemoteCall is on)"
        }

        val toolArgs = args.optJSONObject("args") ?: JSONObject()
        val timeoutSec = args.optInt("timeout", 120).coerceIn(5, 600)

        if (!PcBridgeClient.isConnected()) {
            return "失败：未连接到电脑"
        }

        val remoteList = PcBridgeClient.remoteTools.value
        if (remoteList.isNotEmpty() && remoteList.none { it.name == tool }) {
            return "失败：电脑端没有工具 $tool。先调用 op=list_tools 查看可用工具。"
        }

        return PcBridgeClient.callRemoteTool(tool, toolArgs, timeoutSec)
    }

    private suspend fun doPcSendFile(args: JSONObject, settings: AppSettings): String {
        val localPathRaw = args.optString("local_path", "").trim()
        if (localPathRaw.isBlank()) return "失败：未提供 local_path"

        val localPath = normalizeAlias(localPathRaw)
        PathGuard.check(localPath, settings)?.let { return it }

        val root = File(localPath)
        if (!root.exists()) return "失败：本地文件不存在 $localPath"

        // 目录支持：HTTP /upload 的 dir 参数可在接收端还原相对目录树，
        // 因此逐个文件流式上传即可，调用方不必手动一个一个发。
        val isDir = root.isDirectory
        val files: List<File>
        if (isDir) {
            val collected = FileTransferSupport.collectTransferFiles(root)
                ?: return "失败：目录文件数超过 ${FileTransferSupport.MAX_DIR_FILES} 个上限，请分批发送"
            if (collected.isEmpty()) return "失败：目录为空 $localPath"
            files = collected
        } else {
            files = listOf(root)
        }

        if (!PcBridgeClient.isConnected()) return "失败：未连接到电脑"

        // HTTP 流式优先：body 直接从文件分块读，无大小限制。
        // 端口信息可能过期，先就地补一次握手再判断（避免误报「未就绪」）。
        PcBridgeClient.ensureHttpInfo()
        if (PcBridgeClient.getHttpPort() > 0 && PcBridgeClient.getHttpToken().isNotBlank()) {
            var ok = 0
            var totalBytes = 0L
            val failures = mutableListOf<String>()
            for (f in files) {
                val dir = FileTransferSupport.relativeDir(root, f, isDir)
                val r = withContext(Dispatchers.IO) { uploadViaPcHttp(f, dir) }
                if (r == null) failures.add("${f.name}: ${lastHttpError.ifBlank { "通道异常" }}")
                else if (r.startsWith("失败")) failures.add("${f.name}: ${r.removePrefix("失败：")}")
                else { ok++; totalBytes += f.length() }
            }
            if (ok == files.size) {
                return if (isDir) "已发送目录 $localPath 到电脑：$ok 个文件（${formatFileSize(totalBytes)}）"
                       else "已发送到电脑：$localPath（${formatFileSize(totalBytes)}）"
            }
            return "部分发送：$ok/${files.size} 个文件成功（${formatFileSize(totalBytes)}）。" +
                    "失败 ${failures.size} 个：${failures.take(5).joinToString("；")}" +
                    if (isDir) "。目录传输用 HTTP 流式，失败项可重试。" else "。"
        }

        // base64 回退通道只能写单文件，无 dir 概念——目录必须走 HTTP
        if (isDir) return "失败：发送目录需要 HTTP 直传通道，但电脑未上报 HTTP 文件端口" +
                "（httpPort=${PcBridgeClient.getHttpPort()}）。请重新连接电脑后再发送目录。"

        val file = root
        if (file.length() > MAX_TRANSFER_BYTES) {
            return "失败：文件过大（${formatFileSize(file.length())}），且电脑未上报 HTTP 文件端口" +
                    "（httpPort=${PcBridgeClient.getHttpPort()}）。大文件必须走 HTTP 直传，请重新连接电脑。"
        }

        return withContext(Dispatchers.IO) {
            try {
                val bytes = file.readBytes()
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val callArgs = JSONObject().apply {
                    put("tool", "write_file")
                    put("args", JSONObject().apply {
                        put("path", file.name)
                        put("mode", "base64")
                        put("data", base64)
                    })
                    put("timeout", 60)
                }
                val result = doPcCall(callArgs, settings, skipConfirm = true)
                if (result.startsWith("失败")) result
                else "已发送到电脑：$localPath（${formatFileSize(bytes.size.toLong())}）"
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                AgentLogger.log(
                    "ERR",
                    "发送文件到电脑失败（$localPath）：${e.describe}"
                )
                "失败：读取本地文件失败：${e.message}"
            }
        }
    }

    /** HTTP 流式上传到电脑 receiveDir。null = 通道异常，调用方回退 base64。 */
    private fun uploadViaPcHttp(file: File, dir: String = ""): String? {
        return try {
            val dirParam = if (dir.isBlank()) "" else "&dir=${URLEncoder.encode(dir, "UTF-8")}"
            val url = "${PcBridgeClient.getBaseUrl()}/upload" +
                    "?token=${URLEncoder.encode(PcBridgeClient.getHttpToken(), "UTF-8")}" +
                    "&path=${URLEncoder.encode(file.name, "UTF-8")}" + dirParam
            val body = file.asRequestBody("application/octet-stream".toMediaType())
            httpClient.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    "已发送到电脑：${file.absolutePath}（${formatFileSize(file.length())}）"
                } else {
                    // okhttp 5.x：body 是 non-null，去掉多余的 ?.
                    "失败：HTTP ${resp.code}：${resp.body.string().take(300)}"
                }
            }
        } catch (e: Exception) {
            lastHttpError = "${e.describe}"
            AgentLogger.log(
                "ERR",
                "HTTP 上传到电脑失败（${file.name}）：${e.describe}"
            )
            null
        }
    }

    private suspend fun doPcReceiveFile(args: JSONObject, settings: AppSettings): String {
        val remotePath = args.optString("remote_path", "").trim()
        if (remotePath.isBlank()) return "失败：未提供 remote_path"

        if (!PcBridgeClient.isConnected()) return "失败：未连接到电脑"

        // 落地路径：local_path 显式指定时用它（AI 传了就是想放到那）；
        // 缺省写接收目录（重名自动加时间戳）
        val localPathRaw = args.optString("local_path", "").trim()
        val target: File
        if (localPathRaw.isNotBlank()) {
            val p = normalizeAlias(localPathRaw)
            PathGuard.check(p, settings)?.let { return it }
            target = File(p)
        } else {
            val fileName = FileNaming.extractFileName(remotePath)
            target = FileNaming.resolveReceiveFile(settings.pcReceiveDir, fileName)
        }

        // HTTP 流式优先：分块写盘，无大小限制、不整块进内存。
        // 先补握手同步 httpPort/Token——send_file 分支已有此步，receive 此前遗漏，
        // 刚连上时误判 HTTP 不可用而退回 10MB 上限的 base64 通道，大文件失败。
        PcBridgeClient.ensureHttpInfo()
        if (PcBridgeClient.getHttpPort() > 0 && PcBridgeClient.getHttpToken().isNotBlank()) {
            val r = withContext(Dispatchers.IO) { downloadViaPcHttp(remotePath, target) }
            if (r != null) return r
            // HTTP 通道异常 → 回退 base64（电脑端 read_file 有 10MB 上限）
        }

        return withContext(Dispatchers.IO) {
            try {
                val callArgs = JSONObject().apply {
                    put("tool", "read_file")
                    put("args", JSONObject().apply {
                        put("path", remotePath)
                        put("mode", "base64")
                    })
                    put("timeout", 60)
                }
                val result = doPcCall(callArgs, settings, skipConfirm = true)
                if (result.startsWith("失败")) {
                    // 点破原因：大文件被挡是回退通道的限制，不是网络坏了
                    return@withContext if (result.contains("文件过大")) {
                        "$result\n（桥接可用时走 HTTP 流式传输无大小限制；当前回退 base64 通道受 10MB 上限）"
                    } else result
                }
                val base64 = result.trim()
                if (base64.isBlank()) {
                    return@withContext "失败：电脑返回空数据"
                }
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (bytes.size > MAX_TRANSFER_BYTES) {
                    return@withContext "失败：数据过大（${formatFileSize(bytes.size.toLong())}）"
                }

                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
                "已接收到：${target.absolutePath}（${formatFileSize(bytes.size.toLong())}）"
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                AgentLogger.log(
                    "ERR",
                    "接收电脑文件失败（$remotePath）：${e.describe}"
                )
                "失败：写入本地文件失败：${e.message}"
            }
        }
    }

    /** HTTP 流式下载电脑文件（.part 临时文件 + 改名，避免半成品）。null = 通道异常，调用方回退 base64。 */
    private fun downloadViaPcHttp(remotePath: String, target: File): String? {
        return try {
            val url = "${PcBridgeClient.getBaseUrl()}/download" +
                    "?token=${URLEncoder.encode(PcBridgeClient.getHttpToken(), "UTF-8")}" +
                    "&path=${URLEncoder.encode(remotePath, "UTF-8")}"
            target.parentFile?.mkdirs()
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // okhttp 5.x：body 是 non-null，去掉多余的 ?.
                    return@use "失败：HTTP ${resp.code}：${resp.body.string().take(300)}"
                }
                val tmp = File(target.parentFile, ".${target.name}.part")
                try {
                    resp.body.byteStream().use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out, 128 * 1024) }
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
                "已接收到：${target.absolutePath}（${formatFileSize(target.length())}）"
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "HTTP 下载电脑文件失败（$remotePath）：${e.describe}"
            )
            null
        }
    }

    // relay（手机 → 电脑中转 → 手机）

    private suspend fun doPcRelay(args: JSONObject, settings: AppSettings): String {
        val target = args.optString("target", "").trim()
        val localPathRaw = args.optString("local_path", "").trim()

        if (target.isBlank()) return "失败：未提供 target（目标设备的 client_id）"
        if (localPathRaw.isBlank()) return "失败：未提供 local_path"

        val localPath = normalizeAlias(localPathRaw)
        PathGuard.check(localPath, settings)?.let { return it }

        val file = File(localPath)
        if (!file.exists()) return "失败：本地文件不存在 $localPath"
        if (file.isDirectory) return "失败：这是目录而非文件"

        if (!PcBridgeClient.isConnected()) return "失败：未连接到电脑"

        return try {
            val relayId = PcBridgeClient.sendRelayFile(target, file)
            "已发起中转（relayId=$relayId），文件：$localPath（${formatFileSize(file.length())}）\n" +
                    "用 op=relay_status relay_id=$relayId 查询结果"
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            AgentLogger.log(
                "ERR",
                "发起 relay 失败：${e.describe}"
            )
            "失败：${e.message}"
        }
    }

    private fun doPcRelayStatus(args: JSONObject): String {
        val relayId = args.optString("relay_id", "").trim()
        if (relayId.isBlank()) return "失败：未提供 relay_id"
        val status = PcBridgeClient.getRelayStatus(relayId)
            ?: return "等待中：relayId=$relayId 还没有收到对方回执"
        return if (status.first) {
            "已完成：${status.second}"
        } else {
            "失败：${status.second}"
        }
    }

    // peers（列出所有在线设备）

    private suspend fun doPcPeers(): String {
        if (!PcBridgeClient.isConnected()) {
            return "失败：未连接到电脑。请先在设置里连接电脑。"
        }
        val peers = PcBridgeClient.listPeers()
        if (peers.isEmpty()) {
            return "当前没有其他在线设备（只有本机和电脑）。"
        }
        val localName = PcBridgeClient.getLocalDeviceName()
        val sb = StringBuilder("通过电脑桥接看到的在线设备（${peers.size} 个）：\n\n")
        peers.forEachIndexed { i, p ->
            sb.append("${i + 1}. ${p.deviceName.ifBlank { "未知设备" }}")
            if (p.endpoint == "pc") sb.append(" [电脑]")
            sb.append("\n")
            sb.append("   client_id：${p.id}\n")
            sb.append("   端点类型：${p.endpoint}\n")
            if (p.mac.isNotBlank()) sb.append("   MAC：${p.mac}\n")
            sb.append("   远端：${p.remote}\n\n")
        }
        sb.append("用 op=relay 把文件转发给指定 client_id 的设备。\n")
        sb.append("本机名称：$localName")
        return sb.toString()
    }

    // WOL

    private suspend fun doPcWake(args: JSONObject, context: Context): String {
        val macRaw = args.optString("mac", "").trim()
        if (macRaw.isBlank()) {
            val current = PcBridgeClient.getPcMac()
            if (current.isBlank()) {
                return "失败：未提供 mac，且当前没有已连接的电脑。可以先用 op=known 查看已知电脑。"
            }
            return wakeByMac(context, current, args)
        }
        val normalized = KnownPcStore.normalizeMac(macRaw)
        if (normalized.length != 12) return "失败：MAC 格式不正确：$macRaw"
        return wakeByMac(context, normalized, args)
    }

    private suspend fun wakeByMac(
        context: Context, mac: String, args: JSONObject
    ): String {
        val broadcast = args.optString("broadcast", "").trim()
        val timeoutSec = args.optInt("timeout", 60).coerceIn(10, 300)

        val ok = PcBridgeClient.wakeAndReconnect(
            context = context,
            mac = mac,
            broadcast = broadcast,
            timeoutSec = timeoutSec
        )
        return if (ok) {
            "已唤醒电脑并成功连接（MAC=$mac）"
        } else {
            "已发送 WOL 魔术封包到 $mac，但 $timeoutSec 秒内没连上。请检查：\n" +
                    "1. 电脑 BIOS 里 WOL 是否开启\n" +
                    "2. 网卡属性里\"魔术封包唤醒\"是否勾选\n" +
                    "3. Windows 快速启动是否已关闭（这是最容易漏的一条）\n" +
                    "4. 电脑必须是有线网卡（Wi-Fi 多数不支持 WOL）"
        }
    }

    private fun doPcKnown(context: Context): String {
        val list = KnownPcStore.list(context)
        if (list.isEmpty()) {
            return "暂无已知电脑。连接一次电脑后会自动记录 MAC。"
        }
        val onlineMac = KnownPcStore.normalizeMac(PcBridgeClient.getPcMac())
        val connected = PcBridgeClient.isConnected()

        val sb = StringBuilder("已知电脑 ${list.size} 台：\n\n")
        list.forEachIndexed { i, p ->
            val online = connected && p.mac == onlineMac
            sb.append("${i + 1}. ${p.deviceName.ifBlank { "未知设备" }} ")
            sb.append(if (online) "[在线]" else "[离线]")
            sb.append("\n")
            sb.append("   MAC：${p.displayMac}\n")
            if (p.host.isNotBlank()) {
                sb.append("   上次 IP：${p.host}:${p.port}\n")
            }
            sb.append("   上次在线：${formatAgo(System.currentTimeMillis() - p.lastSeenAt)}\n\n")
        }
        sb.append("唤醒命令：op=wake, mac=<上面的 MAC>")
        return sb.toString().trim()
    }

    // ============ 桥接连接控制 / 自动同步开关 ============

    private fun doPcDisconnect(): String {
        if (!PcBridgeClient.isConnected() &&
            PcBridgeClient.status.value != PcBridgeClient.Status.CONNECTING
        ) {
            return "电脑桥接当前未连接，无需断开。"
        }
        PcBridgeClient.disconnect()
        return "已断开电脑桥接，自动同步循环同时停止。" +
                "整理完数据后用 pc(op=connect) 重连，重连按设置里的电脑 IP 和端口发起。"
    }

    private fun doPcConnect(context: Context, settings: AppSettings): String {
        if (PcBridgeClient.isConnected()) return "电脑桥接已连接，无需重复连接。"
        val host = settings.pcBridgeHost.trim()
        if (host.isBlank()) return "失败：未配置电脑 IP（先在设置 → PC 互联里填写）"
        net.xinkong.furagent.service.BridgeService.start(context)
        return "已拉起互联互通服务并连接 $host:${settings.pcBridgePort}，用 pc(op=status) 确认结果。"
    }

    private fun doPcAutoSync(args: JSONObject, context: Context): String {
        net.xinkong.furagent.data.SyncSettings.init(context)
        val before = net.xinkong.furagent.data.SyncSettings.autoSyncOnConnect
        val enabled = if (args.has("enabled")) args.optBoolean("enabled") else !before
        net.xinkong.furagent.data.SyncSettings.setAutoSyncOnConnect(context, enabled)
        return "自动同步已${if (enabled) "开启" else "关闭"}。" +
                if (enabled) "当前已连接的桥接会在下一个 15 秒周期恢复自动同步。"
                else "自动同步已停，手动 pc(op=sync) 不受影响；整理完可用 op=auto_sync(enabled=true) 恢复。"
    }

    // ============ 双端数据同步 ============
    // 去中心化 LWW：手机和电脑互为服务器，谁更新谁胜。
    // 走 token 鉴权的局域网 HTTP，不碰公网。会话按 id 保留、逐条按时间合并。

    private suspend fun doPcSync(args: JSONObject, context: Context): String {
        if (!PcBridgeClient.isConnected()) return "失败：未连接到电脑，无法同步"
        PcBridgeClient.ensureHttpInfo()
        val base = PcBridgeClient.getBaseUrl()
        val token = PcBridgeClient.getHttpToken()
        if (base.isBlank() || token.isBlank()) return "失败：电脑 HTTP 通道未就绪，请重连后再试"

        val action = args.optString("action", "status").lowercase()
        val encToken = withContext(Dispatchers.IO) {
            URLEncoder.encode(token, "UTF-8")
        }
        val sections = args.optString("sections", "").trim()
        val sectionSet = if (sections.isBlank()) emptySet()
                         else sections.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val sectionsArg = if (sections.isNotBlank()) "&sections=${
            withContext(Dispatchers.IO) {
                URLEncoder.encode(sections, "UTF-8")
            }
        }" else ""
        val pcLabel = PcBridgeClient.pcDeviceName.value.ifBlank { "(unnamed PC)" }
        val originLabel = "$pcLabel @ $base"
        AgentLogger.log("SYNC", "手动同步请求 | 目标电脑=$originLabel | action=$action")

        return withContext(Dispatchers.IO) {
            try {
                when (action) {
                    "status" -> {
                        // 对比两端指纹：只传摘要，不传全量数据。
                        val localFp = net.xinkong.furagent.bridge.AndroidSyncBridge.fingerprint(context)
                        val remoteFp = httpGetText("$base/sync_fingerprint", token)
                            ?: return@withContext "失败：读取电脑指纹失败"
                        if (localFp == remoteFp) {
                            "两端数据已一致（指纹相同）。"
                        } else {
                            "两端数据有差异。\n本机指纹：${localFp.take(80)}\n电脑指纹：${remoteFp.take(80)}\n" +
                                    "用 action=push 把手机数据同步到电脑，action=pull 把电脑数据同步到手机，action=both 双向合并。"
                        }
                    }
                    "push" -> {
                        // sections 必须同时限定打包内容：只写 URL 参数而不过滤包体，
                        // 对端仍会收到会话等其它数据（用户看到「sections=memory 却同步了会话」）。
                        val body = net.xinkong.furagent.bridge.AndroidSyncBridge.export(context, "phone", sectionSet)
                        val confirm = args.optBoolean("confirm", true)
                        val url = "$base/sync_push?confirm=$confirm$sectionsArg"
                        val resp = httpPostText(url, body, token)
                            ?: return@withContext "失败：推送到电脑失败（网络错误）"
                        "已推送手机数据到电脑：\n$resp"
                    }
                    "pull" -> {
                        val url = "$base/sync_pull?device=pc$sectionsArg"
                        val body = httpGetText(url, token) ?: return@withContext "失败：拉取电脑数据失败"
                        val confirm = args.optBoolean("confirm", true)
                        val report = net.xinkong.furagent.bridge.AndroidSyncBridge.apply(context, body, dryRun = !confirm, origin = originLabel)
                        (if (confirm) "已从电脑同步数据到手机：\n" else "【预览】未写入，confirm=true 才落盘：\n") + report.render()
                    }
                    "both" -> {
                        // 先推后拉：保证两端按同一时间戳口径收敛。
                        val pushBody = net.xinkong.furagent.bridge.AndroidSyncBridge.export(context, "phone", sectionSet)
                        val pushResp = httpPostText("$base/sync_push?confirm=true$sectionsArg", pushBody, token)
                            ?: return@withContext "失败：推送阶段失败"
                        val pullBody = httpGetText("$base/sync_pull?device=pc$sectionsArg", token)
                            ?: return@withContext "推送成功但拉取失败：$pushResp"
                        val report = net.xinkong.furagent.bridge.AndroidSyncBridge.apply(context, pullBody, dryRun = false, origin = originLabel)
                        "双向同步完成。\n推送到电脑：$pushResp\n拉取到手机：${report.render()}"
                    }
                    else -> "失败：action 只能是 status / push / pull / both"
                }
            } catch (e: Exception) {
                "失败：同步异常 ${e.describe}"
            }
        }
    }

    private fun httpGetText(url: String, token: String): String? = try {
        httpClient.newCall(Request.Builder().url(url)
            .header(net.xinkong.furagent.shared.util.HttpTokenAuth.HEADER, token)
            .get().build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body.string() else null
        }
    } catch (_: Exception) { null }

    /**
     * 删除即时广播：把刚删掉的 id 推给在线电脑。
     * 只在工具层删除成功后调用；HTTP 接收端直接走 MemoryStore.remove，不会回广播。
     * 电脑离线时发送失败是正常的——墓碑会兜底，等下次同步补删。
     */
    fun broadcastMemoryDelete(ids: Collection<String>): String {
        if (ids.isEmpty()) return ""
        if (!PcBridgeClient.isConnected()) return "（电脑离线，待同步补删）"
        val base = PcBridgeClient.getBaseUrl()
        val token = PcBridgeClient.getHttpToken()
        if (base.isBlank() || token.isBlank()) return "（电脑 HTTP 未就绪，待同步补删）"
        val enc = URLEncoder.encode(token, "UTF-8")
        val body = net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast.body(ids)
        val ok = httpPostText("$base${net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast.PATH}", body, token) != null
        return if (ok) "，已即时同步到电脑" else "（电脑暂不可达，待同步补删）"
    }

    private fun httpPostText(url: String, body: String, token: String): String? = try {
        val reqBody = body.toRequestBody("application/json; charset=utf-8".toMediaType())
        httpClient.newCall(Request.Builder().url(url)
            .header(net.xinkong.furagent.shared.util.HttpTokenAuth.HEADER, token)
            .post(reqBody).build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body.string() else null
        }
    } catch (_: Exception) { null }

    private fun formatAgo(ms: Long): String {
        if (ms < 0) return "刚刚"
        val sec = ms / 1000
        return when {
            sec < 60 -> "${sec}秒"
            sec < 3600 -> "${sec / 60}分钟"
            sec < 86400 -> "${sec / 3600}小时"
            else -> "${sec / 86400}天"
        } + "前"
    }
}