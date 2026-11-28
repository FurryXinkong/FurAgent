package net.xinkong.furagent.desktop.bridge

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.shared.tools.ToolResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 桌面端 `sync` 工具：让桌面 AI 也能主动发起双端同步（对称于手机 pc op=sync）。
 *
 * 桌面不连自己——桌面数据就在本机，直接 collect/apply；
 * 需要跨端时才经 BridgeServer 连到某台在线手机的 HTTP 服务。
 */
object DesktopSyncTools {

    data class Tool(val name: String, val displayName: String, val description: String, val paramsSchema: String)

    val TOOLS = listOf(
        Tool(
            name = "sync",
            displayName = "双端数据同步",
            description = "Bidirectional data sync between phone and PC, decentralized LWW (last write wins)." +
                    "不传 client_id 时操作本机：action=status 看本机数据摘要、push 打包本机数据供对端拉取、" +
                    "apply 把已有同步包合并进本机。传 client_id 时直接对那台手机做双向同步：" +
                    "action=both 先推后拉（推荐）、push 电脑→手机、pull 手机→电脑、status 对比两端是否一致。" +
                    "同步范围：会话/记忆/知识库/剧本(playbook)/脚本/日记/MCP；参数 sections 传逗号分隔子集：sessions,memory,kb,playbook,mcp,diary,scripts（不传=全部），只同步记忆用 sections=memory。断网各用本地、重连按时间合并。",
            paramsSchema = """{"type":"object","properties":{"action":{"type":"string","enum":["status","push","pull","both","apply"],"description":"Defaults to status"},"client_id":{"type":"string","description":"Target phone client_id; omit to operate on this machine"},"sections":{"type":"string","description":"Comma-separated subset: sessions,memory,kb,playbook,mcp,diary,scripts; omit = all"},"bundle":{"type":"string","description":"Sync bundle text for action=apply"},"confirm":{"type":"boolean","description":"Whether apply/push actually writes, default true"}},"required":[]}"""
        )
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    suspend fun execute(args: JSONObject): ToolResult = withContext(Dispatchers.IO) {
        try {
            val action = args.optString("action", "status").lowercase()
            val clientId = args.optString("client_id", "").takeIf { it.isNotBlank() }
            if (clientId != null) executeRemote(clientId, action, args)
            else executeLocal(action, args)
        } catch (e: Exception) {
            ToolResult.fail("同步失败：${e.describe}")
        }
    }

    /** 本机操作：打包 / 应用同步包，不需要网络。 */
    private fun executeLocal(action: String, args: JSONObject): ToolResult = when (action) {
        "status", "push" -> {
            val sections = parseSections(args.optString("sections", ""))
            val bundle = DesktopSyncBridge.exportBundle("pc", sections)
            val summary = bundle.items.groupingBy { it.kind }.eachCount()
                .entries.sortedBy { it.key }.joinToString(" · ") { "${it.key}=${it.value}" }
            ToolResult.ok(
                "本机数据快照：${bundle.items.size} 项（$summary）。\n" +
                        "指纹：${bundle.fingerprint().take(120)}\n" +
                        "这是本机数据。要同步到手机请传 client_id 和 action=both；" +
                        "或把这份快照交给对端用 sync(action=apply, bundle=...)。"
            )
        }
        "apply" -> {
            val bundleText = args.optString("bundle", "")
            if (bundleText.isBlank()) return ToolResult.fail("action=apply 需要提供 bundle 文本")
            val confirm = args.optBoolean("confirm", true)
            val report = DesktopSyncBridge.apply(bundleText, dryRun = !confirm)
            ToolResult.ok((if (confirm) "已合并同步包到本机：\n" else "【预览】confirm=true 才落盘：\n") + report.render())
        }
        else -> ToolResult.fail("本机操作 action 只能是 status / push / apply；跨端同步请传 client_id")
    }

    /** 跨端：经桥接连到手机的 HTTP 服务做双向同步。 */
    private suspend fun executeRemote(clientId: String, action: String, args: JSONObject): ToolResult {
        val resolved = PhoneTools.findPhoneClientId(clientId)
            ?: return ToolResult.fail("找不到手机 $clientId（不在线或 client_id 不对）")
        val httpInfo = PhoneTools.clientHttpInfo(resolved)
            ?: return ToolResult.fail("手机 HTTP 通道未就绪，请重连后再试")
        val host = PhoneTools.clientHost(resolved)
            ?: return ToolResult.fail("手机 IP 未知")
        val targetName = BridgeServer.clients.value.firstOrNull { it.id == resolved }?.deviceName
            ?.takeIf { it.isNotBlank() } ?: "(unnamed device)"
        val targetLabel = "$targetName [${resolved.take(8)}] @ $host"
        DesktopLogger.info("Sync", "跨端同步请求 | 目标设备=$targetLabel | action=$action")
        val base = "http://$host:${httpInfo.first}"
        val token = withContext(Dispatchers.IO) {
            URLEncoder.encode(httpInfo.second, "UTF-8")
        }
        val sections = args.optString("sections", "")
        val sectionsArg = if (sections.isNotBlank()) "&sections=${
            withContext(Dispatchers.IO) {
                URLEncoder.encode(sections, "UTF-8")
            }
        }" else ""

        return when (action) {
            "status" -> {
                val localFp = DesktopSyncBridge.fingerprint()
                val remoteFp = httpGet("$base/sync_fingerprint", token)
                    ?: return ToolResult.fail("读取手机指纹失败")
                ToolResult.ok(if (localFp == remoteFp) {
                    "两端数据已一致。"
                } else {
                    "两端数据有差异。\n本机：${localFp.take(100)}\n手机：${remoteFp.take(100)}\n" +
                            "用 action=both 合并。"
                })
            }
            "push", "both" -> {
                // 电脑打包 → 推到手机
                val pushBody = DesktopSyncBridge.export("pc", parseSections(sections))
                val pushResp = httpPost("$base/sync_push?confirm=true$sectionsArg", pushBody, token)
                    ?: return ToolResult.fail("推送到手机失败")
                if (action == "push") return ToolResult.ok("电脑→手机同步完成：$pushResp")
                // 手机打包 → 拉回电脑合并
                val pullBody = httpGet("$base/sync_pull?device=phone$sectionsArg", token)
                    ?: return ToolResult.fail("推送成功但拉取手机数据失败：$pushResp")
                val report = DesktopSyncBridge.apply(pullBody, dryRun = false, origin = "Bridge $targetLabel")
                ToolResult.ok("双向同步完成。\n推送到手机：$pushResp\n拉取到电脑：${report.render()}")
            }
            "pull" -> {
                val pullBody = httpGet("$base/sync_pull?device=phone$sectionsArg", token)
                    ?: return ToolResult.fail("拉取手机数据失败")
                val confirm = args.optBoolean("confirm", true)
                val report = DesktopSyncBridge.apply(pullBody, dryRun = !confirm, origin = "Bridge $targetLabel")
                ToolResult.ok((if (confirm) "手机→电脑同步完成：\n" else "【预览】confirm=true 才落盘：\n") + report.render())
            }
            else -> ToolResult.fail("跨端 action 只能是 status / push / pull / both")
        }
    }

    private fun parseSections(s: String): Set<String> =
        if (s.isBlank()) emptySet() else s.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()

    private fun httpGet(url: String, token: String): String? = try {
        http.newCall(Request.Builder().url(url)
            .header(net.xinkong.furagent.shared.util.HttpTokenAuth.HEADER, token)
            .get().build()).execute().use {
            if (it.isSuccessful) it.body.string() else null
        }
    } catch (_: Exception) { null }

    private fun httpPost(url: String, body: String, token: String): String? = try {
        val reqBody = body.toRequestBody("application/json; charset=utf-8".toMediaType())
        http.newCall(Request.Builder().url(url)
            .header(net.xinkong.furagent.shared.util.HttpTokenAuth.HEADER, token)
            .post(reqBody).build()).execute().use {
            if (it.isSuccessful) it.body.string() else null
        }
    } catch (_: Exception) { null }
}
