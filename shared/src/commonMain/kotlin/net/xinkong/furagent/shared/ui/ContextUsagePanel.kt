package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.ContextTraceStore
import net.xinkong.furagent.shared.ContextUsage
import net.xinkong.furagent.shared.formatPercent
import net.xinkong.furagent.shared.formatTokenCount

/**
 * 上下文用量面板（参考 WorkBuddy 的「上下文用量」弹层）。
 *
 * 双端共用纯内容，外壳 Dialog 各端自己套（Android AlertDialog / 桌面 AlertDialog
 * 参数差异大，放共享层容易踩平台 API）。用 MaterialTheme 取色，明暗主题都可读。
 */
private val C_SYSTEM = Color(0xFF5B8DEF)
private val C_TOOLS = Color(0xFF34B37E)
private val C_MESSAGES = Color(0xFFF5A623)
private val C_CONNECTOR = Color(0xFF9B6DE8)
private val C_SKILL = Color(0xFFE86A9A)

private data class Part(val label: String, val tokens: Int, val color: Color)

@Composable
fun ContextUsagePanelContent(
    usage: ContextUsage,
    budgetK: Int,
    onBudgetChange: (Int) -> Unit,
    onCompactNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val parts = listOf(
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.system_prompt_2"), usage.systemTokens, C_SYSTEM),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools_sub_agents"), usage.toolsTokens, C_TOOLS),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_messages"), usage.messagesTokens, C_MESSAGES),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.connectors_mcp"), usage.connectorTokens, C_CONNECTOR),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.skills"), usage.skillTokens, C_SKILL)
    )
    val track = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
            .padding(18.dp)
    ) {
        // 标题行
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.context_usage"),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface
            )
            Spacer(Modifier.weight(1f))
            Text(
                "×",
                fontSize = 18.sp,
                color = muted,
                modifier = Modifier.clickable { onDismiss() }
            )
        }

        Spacer(Modifier.height(14.dp))

        // 大号百分比 + 已用 / 上限
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                formatPercent(usage.ratio),
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                color = onSurface
            )
            Spacer(Modifier.width(10.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_used_budget", formatTokenCount(usage.used), formatTokenCount(usage.budget)),
                fontSize = 12.sp,
                color = muted,
                modifier = Modifier.padding(bottom = 5.dp)
            )
        }

        Spacer(Modifier.height(12.dp))

        // 分段进度条：按各类占「预算」的比例填充，剩余是空轨道
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
        ) {
            val w = size.width
            val h = size.height
            drawRect(color = track, topLeft = Offset.Zero, size = Size(w, h))
            var x = 0f
            parts.forEach { p ->
                val pw = w * usage.windowPercent(p.tokens)
                if (pw > 0f) {
                    drawRect(
                        color = p.color,
                        topLeft = Offset(x, 0f),
                        size = Size(pw.coerceAtMost(w - x), h)
                    )
                    x += pw
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // 五项明细
        parts.forEach { p ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(p.color, CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                Text(p.label, fontSize = 13.sp, color = onSurface)
                Spacer(Modifier.weight(1f))
                Text(
                    formatPercent(usage.windowPercent(p.tokens)),
                    fontSize = 12.sp,
                    color = muted
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
        Spacer(Modifier.height(14.dp))

        // 预算滑块
        // 设置允许 0..2000K（0 = 不限），滑块不能用 0 表示「不限」，
        // 这里统一展示有效预算：0 时按默认窗口显示，拖动后写入具体值。
        val effectiveK = if (budgetK > 0) budgetK else 128
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_budget_context", effectiveK, usage.level),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = onSurface
            )
        }
        Slider(
            value = effectiveK.toFloat().coerceIn(16f, 2000f),
            onValueChange = { onBudgetChange(it.toInt()) },
            valueRange = 16f..2000f,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.drag_to_adjust_the_context_token_limit_the_closer_to_the_lim"),
            fontSize = 11.sp,
            color = muted
        )

        // 详细用量默认折叠：默认视图保持 WorkBuddy 式简洁，需要排查时点开。
        var detailsExpanded by remember { mutableStateOf(false) }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth().clickable { detailsExpanded = !detailsExpanded },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.view_detailed_usage"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (detailsExpanded) net.xinkong.furagent.shared.i18n.Localization.t("ui.collapse_2") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand_2"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (detailsExpanded) {
        // —— 真实 token 用量 + 上下文回溯 ——
        // 之前面板只有估算分段，用户看到「已用 60%」却不知道是哪来的；
        // 这里把本轮注入了哪些段、丢弃了什么、用了哪些工具、服务端实际报了多少
        // token 全部展开。trace 由双端 Agent 埋点，经 ContextTraceStore 推送。
        val trace by ContextTraceStore.state.collectAsState()
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier.fillMaxWidth().height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.actual_usage_this_round_context_traceback"),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = onSurface
        )
        Spacer(Modifier.height(6.dp))
        val real = trace.apiUsage
        if (real != null && real.real) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t(
                    "ui.ctx_api_returned", real.source,
                    formatTokenCount(real.promptTokens),
                    formatTokenCount(real.completionTokens),
                    formatTokenCount(real.totalTokens)),
                fontSize = 12.sp,
                color = C_TOOLS
            )
        } else {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_estimated_no_usage", formatTokenCount(trace.estimated.promptTokens)),
                fontSize = 12.sp,
                color = muted
            )
        }
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t(
                "ui.ctx_session_cumulative",
                formatTokenCount(trace.cumulativePromptTokens.toInt()),
                formatTokenCount(trace.cumulativeCompletionTokens.toInt()),
                trace.apiCallCount),
            fontSize = 11.sp,
            color = muted
        )
        if (trace.entries.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.context_injected_this_round"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = onSurface)
            Spacer(Modifier.height(4.dp))
            trace.entries.take(8).forEach { e ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("· ${e.label}", fontSize = 12.sp, color = onSurface)
                    Spacer(Modifier.weight(1f))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_entry_chars", formatTokenCount(e.tokens), e.chars),
                        fontSize = 11.sp,
                        color = muted
                    )
                }
                if (e.preview.isNotBlank()) {
                    Text("   ${e.preview.take(64)}", fontSize = 10.sp, color = muted)
                }
            }
        }
        if (trace.loadedTools.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t(
                    "ui.ctx_loaded_tools",
                    trace.loadedTools.take(12).joinToString("、") +
                        (if (trace.loadedTools.size > 12) " …" else "")),
                fontSize = 11.sp,
                color = muted
            )
        }
        if (trace.dropped.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            trace.dropped.take(3).forEach { d ->
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_dropped", d), fontSize = 11.sp, color = C_MESSAGES)
            }
        }
        // 最近一次压缩的完整记录：能看到「压成了什么」，而不是只知道「压过了」。
        // 这是判断有没有把关键事实压丢的唯一入口，所以默认折叠、点开看全文。
        trace.compaction?.let { c ->
            Spacer(Modifier.height(8.dp))
            var expanded by remember(c.atMillis) { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_recent_compaction", c.sourceLabel, c.triggerLabel, c.savedChars),
                    fontSize = 11.sp,
                    color = C_TOOLS
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand_summary"),
                    fontSize = 11.sp,
                    color = muted
                )
            }
            if (expanded) {
                Text(
                    c.summary.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.only_a_placeholder_was_generated_this_time_no_summary_body") },
                    fontSize = 10.sp,
                    color = muted,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, start = 4.dp, end = 4.dp)
                        .heightIn(max = 200.dp)
                )
            }
        }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (usage.compacted) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_auto_compacted", formatTokenCount(usage.compactedChars)),
                    fontSize = 11.sp,
                    color = C_TOOLS
                )
                Spacer(Modifier.weight(1f))
            } else {
                Spacer(Modifier.weight(1f))
            }
            Box(
                Modifier
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable { onCompactNow() }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.compact_now"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

/** 输入区右下角的小胶囊：显示当前占用百分比，点击就地展开面板（不再用全屏弹窗）。 */
@Composable
fun ContextUsageChip(
    ratio: Float,
    expanded: Boolean,
    onToggle: () -> Unit,
    panel: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val color = when {
        ratio >= 0.85f -> Color(0xFFE5484D)
        ratio >= 0.65f -> C_MESSAGES
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(modifier) {
        Box(
            modifier = Modifier
                .background(
                    MaterialTheme.colorScheme.surfaceVariant,
                    RoundedCornerShape(14.dp)
                )
                .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                .clickable(onClick = onToggle)
                .padding(horizontal = 9.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                formatPercent(ratio),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = color
            )
        }
        // 就近小浮层：和「深度思考」一样锚在输入区，点外部即收起，不遮罩整屏。
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onToggle,
            modifier = Modifier.widthIn(min = 300.dp, max = 380.dp)
        ) { panel() }
    }
}
