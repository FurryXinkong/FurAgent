package net.xinkong.furagent.desktop.bridge

import net.xinkong.furagent.desktop.tools.PhoneTools
import net.xinkong.furagent.shared.memory.MemoryDeleteBroadcast
import net.xinkong.furagent.desktop.system.DesktopLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 桌面端删除即时广播：把刚删掉的 id 推给所有在线手机。
 *
 * 与墓碑的分工：广播负责在线端秒级生效，墓碑负责离线端上线后补删。
 * 只在工具层删除成功后调用；HTTP 接收端直接调 MemoryStore.remove，不会回广播。
 */
object DesktopMemoryDeleteBroadcast {

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 返回简要结果，供工具输出里如实告知用户是否有端没收到。 */
    fun broadcast(ids: Collection<String>): String {
        if (ids.isEmpty()) return ""
        val clients = BridgeServer.clients.value
        if (clients.isEmpty()) return "（无在线手机，待同步补删）"

        val body = MemoryDeleteBroadcast.body(ids)
        var sent = 0
        var failed = 0
        for (client in clients) {
            try {
                val host = PhoneTools.clientHost(client.id) ?: run { failed++; continue }
                val httpInfo = PhoneTools.getClientHttp(client.id) ?: run { failed++; continue }
                if (httpInfo.port <= 0 || httpInfo.token.isBlank()) { failed++; continue }
                val token = URLEncoder.encode(httpInfo.token, "UTF-8")
                val url = "http://$host:${httpInfo.port}${MemoryDeleteBroadcast.PATH}?token=$token"
                val req = Request.Builder().url(url)
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) sent++ else failed++
                }
            } catch (e: Exception) {
                failed++
                DesktopLogger.warn("Sync", "删除广播到手机 ${client.id.take(8)} 失败：${e.message}")
            }
        }
        return when {
            failed == 0 -> "，已即时同步到 $sent 台手机"
            sent == 0 -> "（$failed 台手机暂不可达，待同步补删）"
            else -> "，已即时同步到 $sent 台手机（$failed 台待同步补删）"
        }
    }
}
