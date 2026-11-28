package net.xinkong.furagent.shared.balance

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 模型余额：每完成一轮完整对话后查一次，结果给两端顶栏显示。
 *
 * 设计要点：
 *  - **只认接口地址**：profile.balanceUrl 非空才查，留空就完全不查（没有开关）。
 *  - 只查余额，不碰模型调用：GET <用户填的地址> + Bearer Key，失败只记错误、不影响回答。
 *  - 两端共用同一份结果，桌面 UI 和手机顶栏读的是同一个 StateFlow。
 *  - 查询发生在任务流**结束**时（Agent 正常答完之后），不和模型请求抢时间。
 *
 * DeepSeek 官方接口：GET https://api.deepseek.com/user/balance
 * 返回：{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"110.00",...}]}
 */
object BalanceMonitor {

    data class Snapshot(
        val profileId: String,
        /** 已经格式化好的展示文本，如 "¥110.00"；空表示没有成功结果。 */
        val text: String = "",
        val at: Long = System.currentTimeMillis(),
        val error: String = ""
    )

    private val client = OkHttpClient.Builder()
        .callTimeout(8, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow<Snapshot?>(null)
    val state: StateFlow<Snapshot?> = _state

    /** 一轮任务流结束后调用；任何失败都安静地记进状态，绝不抛给对话链路。 */
    suspend fun refreshAfterTurn(
        profileId: String,
        apiKey: String,
        url: String
    ) {
        val endpoint = url.trim()
        if (endpoint.isBlank() || profileId.isBlank()) return
        if (apiKey.isBlank()) {
            _state.value = Snapshot(profileId, error = "API Key 为空，跳过余额查询")
            return
        }
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $apiKey")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val body = response.body?.string().orEmpty()
                    val text = parseBalance(body)
                    _state.value = Snapshot(profileId, text = text)
                }
            }.onFailure { e ->
                _state.value = Snapshot(
                    profileId,
                    error = e.message?.take(120) ?: e.javaClass.simpleName
                )
            }
        }
    }

    /**
     * 从响应体解析出展示文本。余额 0 是有效值，必须正常显示；
     * 只有缺字段 / 解析失败 / 值为空才算「坏值」，由调用方记 error 并隐藏。
     */
    fun parseBalance(body: String): String {
        val root = JSONObject(body)
        val infos = root.optJSONArray("balance_infos")
        val info = if (infos != null && infos.length() > 0) infos.optJSONObject(0) else null
        val total = info?.optString("total_balance", "").orEmpty().trim()
        if (total.isEmpty()) throw IllegalStateException("响应里没有 balance_infos.total_balance")
        val currency = info?.optString("currency", "").orEmpty()
        return format(currency, normalizeAmount(total))
    }

    /** 金额统一保留两位小数：0 → 0.00，0.5 → 0.50，已是两位的不动。 */
    private fun normalizeAmount(total: String): String {
        val d = total.toDoubleOrNull() ?: return total
        return String.format(java.util.Locale.US, "%.2f", d)
    }

    private fun format(currency: String, total: String): String = when (currency.uppercase()) {
        "CNY" -> "¥$total"
        "USD" -> "\$$total"
        else -> if (currency.isBlank()) total else "$currency $total"
    }
}
