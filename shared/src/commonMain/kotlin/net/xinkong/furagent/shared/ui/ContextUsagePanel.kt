package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import net.xinkong.furagent.shared.CompactionPolicy
import net.xinkong.furagent.shared.ContextTraceStore
import net.xinkong.furagent.shared.ContextUsage
import net.xinkong.furagent.shared.ContextUsageStore
import net.xinkong.furagent.shared.formatPercent
import net.xinkong.furagent.shared.formatTokenCount
import net.xinkong.furagent.shared.ui.components.FurClickableSurface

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
    compactRatioPercent: Int,
    onCompactRatioChange: (Int) -> Unit,
    onCompactNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val parts = listOf(
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.system_prompt_2"), usage.systemTokens, C_SYSTEM),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools_sub_agents"), usage.toolsTokens, C_TOOLS),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_messages"), usage.messagesTokens, C_MESSAGES),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.connectors_mcp"), usage.connectorTokens, C_CONNECTOR),
        Part(net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"), usage.skillTokens, C_SKILL)
    )
    val track = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // 整块面板只订阅一次 trace：折叠明细区与「最近压缩摘要」共用，避免重复重组。
    val trace by ContextTraceStore.state.collectAsState()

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
            val level = net.xinkong.furagent.shared.i18n.Localization.t(
                ContextUsage.levelKey(usage.ratio, compactRatioPercent / 100f)
            )
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_budget_context", effectiveK, level),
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

        // 压缩触发比例：用户真正能设定的压缩时机（50%~95%）。
        Spacer(Modifier.height(12.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t(
                "ui.ctx_compact_ratio", compactRatioPercent
            ),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = onSurface
        )
        Slider(
            value = compactRatioPercent.toFloat().coerceIn(50f, 95f),
            onValueChange = { onCompactRatioChange(it.toInt()) },
            valueRange = 50f..95f,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("ui.ctx_compact_ratio_hint"),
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
        }
        Spacer(Modifier.height(10.dp))
        val compacting by ContextUsageStore.compacting.collectAsState()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            Box(
                Modifier
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable(enabled = !compacting) { onCompactNow() }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    if (compacting)
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.compacting_context")
                    else
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.compact_now"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        // 压缩的显性结果：默认视图直接展示最近一次压缩的摘要正文，
        // 不再要求用户连点「展开 → 最近压缩 → 展开摘要」三层才能看到。
        // 摘要是判断"关键事实有没有被压丢"的唯一依据，必须一眼可见。
        trace.compaction?.let { c ->
            if (c.summary.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t(
                        "ui.ctx_recent_compaction", c.sourceLabel, c.triggerLabel, c.savedChars
                    ),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = C_TOOLS
                )
                Text(
                    c.summary,
                    fontSize = 10.sp,
                    color = muted,
                    lineHeight = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp)
                        .heightIn(max = 120.dp)
                        .verticalScroll(rememberScrollState())
                )
            }
        }
    }
}

/** 输入区右下角的小胶囊：显示当前占用百分比，点击就地展开面板（不再用全屏弹窗）。 */
@Composable
fun ContextUsageChip(
    ratio: Float,
    compactRatio: Float = CompactionPolicy.DEFAULT_RATIO,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    panel: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    // 与面板共用同一档位判定：用户把压缩阈值调到 50% 时，胶囊同步变红。
    val color = when (ContextUsage.levelKey(ratio, compactRatio)) {
        "ui.ctx_level_near_compaction" -> Color(0xFFE5484D)
        "ui.ctx_level_ample" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> C_MESSAGES
    }
    Box(modifier) {
        // 命中区 ≥48dp（WCAG 2.5.8）+ 裁剪圆角 + 自绘 hover，视觉胶囊居中（诉求 #4）。
        FurClickableSurface(
            shape = RoundedCornerShape(14.dp),
            onClick = onToggle,
            hoverColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            pressedColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            baseColor = MaterialTheme.colorScheme.surfaceVariant,
            minHitSize = 48.dp
        ) {
            Box(
                modifier = Modifier
                    .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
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
        }
        // 就近小浮层：和「深度思考」一样锚在输入区，点外部即收起，不遮罩整屏。
        CompactDropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismiss,
            modifier = Modifier.widthIn(min = 300.dp, max = 380.dp)
        ) { panel() }
    }
}
