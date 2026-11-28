package net.xinkong.furagent.shared.data

/**
 * 中断续写的共享纯逻辑。
 *
 * 目标：AI 写到一半被取消（手动停止 / HTTP 429 / 网络错误）后，点「继续」能
 * **原封不动地从半个原消息接下去**，而不是重新生成一条、更不是整段从头写。
 *
 * 实现原理：把已输出的前缀作为一条 assistant 消息放进请求 messages 的末尾
 * （OpenAI/Anthropic 兼容接口普遍支持 assistant prefill），模型自然接着写。
 * 回来后把前缀与续写拼回同一条消息，UI 上就像什么都没发生过。
 *
 * 边界：
 * - 只有真正被中断的消息才可续：interrupted=true、role=assistant、type=text、有正文；
 * - 续写目标必须是历史里最后一条实质消息，后面不能有更新的用户消息或工具调用，
 *   否则会造成上下文错乱（那种情况不显示继续按钮）。
 */
object MessageContinuation {

    /** 一条可续写的目标。 */
    data class Target(
        val messageId: String,
        val prefix: String,
        val index: Int,
    )

    /** 是否是可续写的中断消息本体。 */
    fun isResumable(msg: ChatMessage): Boolean =
        msg.role == "assistant" &&
                msg.type == "text" &&
                msg.interrupted &&
                msg.content.isNotBlank()

    /**
     * 从历史末尾找可续写目标。
     *
     * 允许尾巴上有 system_note（如「已停止生成」）和 reasoning 消息，
     * 它们不是模型要接续的正文；但一旦出现 user / tool 消息就放弃，
     * 避免把「继续」接到用户已经追问过的新上下文上。
     */
    fun findTarget(history: List<ChatMessage>): Target? {
        if (history.isEmpty()) return null
        var i = history.size - 1
        while (i >= 0 && (history[i].type == "system_note" || history[i].type == "reasoning")) {
            i--
        }
        if (i < 0) return null
        val msg = history[i]
        if (!isResumable(msg)) return null
        return Target(messageId = msg.id, prefix = msg.content, index = i)
    }

    /**
     * 拼回「前缀 + 续写」。
     *
     * 有些接口在 assistant prefill 下会把前缀原样回显在续写开头。
     * 这里做幂等处理：已包含前缀就不重复拼接。
     */
    fun merge(prefix: String, continuation: String): String = when {
        prefix.isBlank() -> continuation
        continuation.isBlank() -> prefix
        continuation.startsWith(prefix) -> continuation
        else -> prefix + continuation
    }

    /**
     * 续写时发给模型的 assistant prefill 文本。
     * 末尾不加任何「请继续」类提示词——那会改变语气，用户要求像没中断过一样。
     */
    fun prefill(prefix: String): String = prefix

    /**
     * 构造续写请求用的历史：去掉被中断的半条消息，
     * 由调用方在 messages 末尾补一条 assistant prefill。
     *
     * 尾部 system_note 永久保留（用户要求）：它是用户可见的历史记录，
     * 且不会进入模型请求——buildHistoryMessages 会跳过该类型。
     * 只有不完整的 reasoning 才需要摘掉。
     */
    fun historyForContinuation(history: List<ChatMessage>, target: Target): List<ChatMessage> {
        val out = history.toMutableList()
        // 只摘掉尾部不完整的思考；system_note 是永久记录，保留。
        while (out.isNotEmpty() && out.last().type == "reasoning") {
            out.removeAt(out.size - 1)
        }
        val idx = out.indexOfLast { it.id == target.messageId }
        if (idx >= 0) out.removeAt(idx)
        return out
    }

    /**
     * 构造续写完成后的新历史。
     *
     * [base] 是 [historyForContinuation] 的结果（半条消息已移除），
     * 因此这里把合并后的完整正文作为一条新的 assistant 消息追加到末尾，
     * 保留原 id 以便 UI 把「中断 → 续写」认作同一条消息。
     */
    fun historyAfterContinuation(
        base: List<ChatMessage>,
        target: Target,
        mergedContent: String,
        reasoning: String = "",
    ): List<ChatMessage> = base + ChatMessage(
        id = target.messageId,
        role = "assistant",
        content = mergedContent,
        type = "text",
        interrupted = false,
        reasoning = reasoning,
    )
}
