package net.xinkong.furagent.shared.util

/**
 * 文本安全裁剪：宁可少给一条完整的，也不给半句残缺的。
 *
 * 硬 `take(N)` 会把句子切在半截（例如"…噪音（"后面直接断），模型读到的是残缺信息，
 * 比整条不给更糟——它会把半句当成完整事实来推理。本工具在预算内截到**完整句子边界**；
 * 若第一句本身就超长、预算内找不到边界，则原样返回，让调用方整条跳过。
 */
object TextClip {

    /** 句子结束符：中英文句号、叹号、问号、分号、右括号、换行。 */
    private val SENTENCE_END = charArrayOf('。', '！', '？', '；', '!', '?', ';', '）', ')', '\n')

    /**
     * 从头部裁剪到不超过 [max] 的最后一个完整句子边界。
     *
     * - 原文不超预算：原样返回（仅压缩空白）。
     * - 超预算但预算内有句末：截到句末（含结束符），返回长度 ≤ max。
     * - 第一句就超长、预算内无句末：返回原文（长度 > max），**调用方应整条跳过**。
     *
     * 调用方判据：`val r = head(s, max); if (r.length > max) skip() else use(r)`
     */
    fun head(text: String, max: Int): String {
        if (max <= 0) return ""
        val flat = text.replace(Regex("\\s+"), " ").trim()
        if (flat.length <= max) return flat
        val window = flat.take(max)
        var cut = -1
        for (ch in SENTENCE_END) cut = maxOf(cut, window.lastIndexOf(ch))
        // 边界太靠前（< 半个预算）说明这句本身就长，硬截会丢掉大半——整条交还上层取舍。
        return if (cut >= max / 2) window.take(cut + 1).trim() else flat
    }
}
