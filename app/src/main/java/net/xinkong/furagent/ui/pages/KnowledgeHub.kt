package net.xinkong.furagent.ui.pages

import androidx.compose.runtime.Composable
import net.xinkong.furagent.shared.ui.KnowledgeSection

/**
 * 知识库单一入口承载壳（Android，P2 #2）。
 *
 * 取消原一级分段 [记忆 | 日记 | 知识库]；记忆/日记并入知识库页内二级 tab，
 * 7 项顺序 [资料 | 向量 | 画像 | 治理 | 同步 | 记忆 | 日记]。
 * 7 项 tab 行与 AnimatedContent 淡入收在 KnowledgePage 内，两端对称。
 * onBack 继续透传，返回键行为不变。
 */
@Composable
fun KnowledgeHub(
    onBack: () -> Unit,
    initialSection: KnowledgeSection = KnowledgeSection.DOCS
) {
    KnowledgePage(onBack = onBack, initialSection = initialSection)
}
