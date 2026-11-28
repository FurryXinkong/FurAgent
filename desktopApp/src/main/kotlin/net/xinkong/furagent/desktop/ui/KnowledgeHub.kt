package net.xinkong.furagent.desktop.ui

import androidx.compose.runtime.Composable
import net.xinkong.furagent.shared.ui.KnowledgeSection

/**
 * 知识库单一入口承载壳（P2 #2）。
 *
 * 原本这里有一行一级分段 [记忆 | 日记 | 知识库]，现按用户要求取消：
 * 记忆/日记并入知识库页内的二级 tab 行，顺序为
 * [资料 | 向量 | 画像 | 治理 | 同步 | 记忆 | 日记]（7 项）。
 * 承载壳保留给 Main 的单一路由入口；7 项 tab 行与 AnimatedContent 淡入
 * 收在 KnowledgePage 内（那里已是二级 tab 的所在地），两端对称。
 * onOpenSession 深链仍透传到记忆 tab，不丢。
 */
@Composable
fun KnowledgeHub(
    onOpenSession: (String) -> Unit,
    initialSection: KnowledgeSection = KnowledgeSection.DOCS
) {
    KnowledgePage(onOpenSession = onOpenSession, initialSection = initialSection)
}
