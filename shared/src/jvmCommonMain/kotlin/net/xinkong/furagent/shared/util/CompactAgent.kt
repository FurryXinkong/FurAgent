package net.xinkong.furagent.shared.util

/**
 * 上下文压缩的模型调用链路（双端共用）。
 *
 * 历史上手机 Agent 与桌面 DesktopAgent 各自完整实现了一遍
 * `buildCompactUserPrompt` + `llmCompact`（1200 字门槛、60s 节流、OneShotConfig、
 * 空返回回退抽取式摘要）——约 70 行逐行雷同，只有"模型/Key 从哪来"不同。
 * 这里把公共算法收敛到一处；平台差异（ModelProfile → 连接参数、API Key 解析、
 * 日志输出）由调用方以 [Connection] + onLog 注入。
 *
 * 节流状态放在 [Flow] 实例里，各端各持一个（原本是两端的 `lastLlmCompactAt`）。
 */
object CompactAgent {

    /** 已解析好的一次压缩请求连接参数——屏蔽两端 ModelProfile 类型差异。 */
    data class Connection(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String,
        val name: String = ""
    ) {
        val usable: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()
    }

    const val MIN_CHARS_FOR_LLM = 1200
    const val LLM_COMPACT_MIN_INTERVAL_MS = 60_000L
    private const val MAX_TOKENS = 1600
    private const val TEMPERATURE = 0.2
    private const val TIMEOUT_SECONDS = 60L

    /** 持有跨轮节流状态。每端一个实例。 */
    class Flow {
        private var lastLlmCompactAt = 0L

        /**
         * 用模型把旧工具过程重写成事实摘要；任何失败都回退本地抽取式摘要。
         *
         * @param connection 已解析的连接参数，null/不可用 → 直接抽取式
         * @param texts 待压缩的旧记录
         * @param onLog 日志回调（两端各自 Logger）
         */
        suspend fun llmCompact(
            connection: Connection?,
            texts: List<String>,
            onLog: (String) -> Unit
        ): String {
            if (texts.isEmpty()) return ""
            if (connection == null || !connection.usable) return ContextCompactor.digest(texts)
            val totalChars = texts.sumOf { it.length }
            // 太短的区段不值得发一次请求
            if (totalChars < MIN_CHARS_FOR_LLM) return ContextCompactor.digest(texts)

            val now = System.currentTimeMillis()
            if (now - lastLlmCompactAt < LLM_COMPACT_MIN_INTERVAL_MS) {
                onLog("[压缩] 距上次模型压缩不足 60s，本轮用抽取式摘要")
                return ContextCompactor.digest(texts)
            }
            lastLlmCompactAt = now

            val cfg = OneShotConfig(
                baseUrl = connection.baseUrl,
                apiKey = connection.apiKey,
                model = connection.model,
                protocol = connection.protocol,
                maxTokens = MAX_TOKENS,
                temperature = TEMPERATURE,
                timeoutSeconds = TIMEOUT_SECONDS
            )
            onLog("[压缩] 用模型压缩 ${texts.size} 条旧记录（$totalChars 字）…")
            val out = LlmOneShot.complete(cfg, ContextCompactor.SYSTEM_PROMPT, buildCompactUserPrompt(texts))
            if (out.isNullOrBlank()) {
                onLog("[压缩] 模型未返回内容，退回抽取式摘要")
                return ContextCompactor.digest(texts)
            }
            onLog("[压缩] 模型摘要 ${out.length} 字")
            return ContextCompactor.summarize(texts) { _, _ -> out }
        }
    }

    /** 四段式事实摘要的用户提示词（两端原本逐字相同）。 */
    fun buildCompactUserPrompt(texts: List<String>): String = buildString {
        appendLine("下面是需要压缩的旧交互记录，请按要求输出四段式事实摘要。")
        appendLine()
        texts.forEachIndexed { i, t ->
            appendLine("--- 记录 ${i + 1} ---")
            appendLine(if (t.length > 1500) t.take(1000) + "\n…（略）…\n" + t.takeLast(500) else t)
        }
    }
}
