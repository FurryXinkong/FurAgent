package net.xinkong.furagent.ui.pages

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.ToolCategory
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.ui.*

/**
 * 功能页 —— 统一管理 AI 可用工具（与桌面端 FeaturesPage 对等）。
 *
 * 内置工具按 [ToolCategory] 分类折叠（每类一张卡、可整组开关），
 * MCP 工具不再逐个平铺，聚合为一张入口卡跳到 McpPage 按服务器管理。
 * 开关写回 settings.disabledTools；逻辑层据此过滤，本页只动展示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeaturesPage(
    disabledTools: Set<String>,
    onDisabledToolsChange: (Set<String>) -> Unit,
    onBack: () -> Unit,
    initialTab: Int = 0
) {
    val context = LocalContext.current
    ApplyBackgroundBlur(true)
    var selectedTab by remember { mutableIntStateOf(initialTab) } // 0=工具 1=MCP 2=脚本

    // 内置工具：排除 MCP 动态工具与 pytool_<name> 动态脚本，它们各自的页面管。
    val builtin by remember {
        mutableStateOf(
            ToolRegistry.allToolNames()
                .filter { (name, _) -> !name.startsWith("mcp__") && !name.startsWith("pytool_") }
                .groupBy { (name, _) -> ToolCategory.categorize(name) }
                .toSortedMap(compareBy { cat -> CATEGORY_ORDER.indexOf(cat).let { i -> if (i < 0) 999 else i } })
        )
    }
    val expandedCats = remember { mutableStateMapOf<String, Boolean>() }

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.features"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.enable_disable_tools_available_to_ai_to_reduce_misuse_and_sa"),
                onBack = onBack
            )
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )

            // 用 Column 竖向排布：Tab 固定在上，内容列表占剩余空间。
            // 旧实现把 Tab 和 LazyColumn 都放进 Box，LazyColumn 用 fillMaxSize
            // 从 Box 顶部开始画，且后声明在上层，直接把 Tab 整行盖住看不见。
            Column(Modifier.fillMaxSize()) {
            // 顶部 Tab：工具 / MCP 服务器 / 自定义脚本（三页已合并，统一样式）
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.tools"), selectedTab == 0) { selectedTab = 0 }
                FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"), selectedTab == 1) { selectedTab = 1 }
                FeatureTab(net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts"), selectedTab == 2) { selectedTab = 2 }
            }
            when (selectedTab) {
                1 -> McpServerManagement(
                    disabledTools = disabledTools,
                    onDisabledToolsChange = onDisabledToolsChange,
                    showReloadAdd = true
                )
                2 -> SkillPage(onBack, embedded = true)
                else -> {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {

                // ===== 内置工具按分类折叠 =====
                builtin.forEach { (cat, tools) ->
                    item(key = "cat_$cat") {
                        val expanded = expandedCats[cat] == true
                        val enabledCount = tools.count { (name, _) -> name !in disabledTools }
                        val labelKey = CATEGORY_LABELS[cat] ?: cat
                        val label = net.xinkong.furagent.shared.i18n.Localization.t(labelKey)
                        PocoCard {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                                    .animateContentSize(tween(220, easing = FastOutSlowInEasing))
                            ) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { expandedCats[cat] = !expanded },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            label.take(1),
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            label,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.n_tools_n_enabled", tools.size, enabledCount),
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    // 整组开关：全开则点一下全关，否则点一下全开
                                    Switch(
                                        checked = enabledCount == tools.size,
                                        onCheckedChange = { on ->
                                            val names = tools.map { (name, _) -> name }.toSet()
                                            onDisabledToolsChange(
                                                if (on) disabledTools - names else disabledTools + names
                                            )
                                        },
                                        modifier = Modifier.height(24.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Icon(
                                        if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                if (expanded) {
                                    Spacer(Modifier.height(8.dp))
                                    PocoDivider()
                                    tools.forEach { (name, display) ->
                                        val enabled = name !in disabledTools
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    onDisabledToolsChange(
                                                        if (enabled) disabledTools + name else disabledTools - name
                                                    )
                                                }
                                                .padding(vertical = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    display,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    name,
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Spacer(Modifier.width(10.dp))
                                            Switch(
                                                checked = enabled,
                                                onCheckedChange = {
                                                    onDisabledToolsChange(
                                                        if (enabled) disabledTools + name else disabledTools - name
                                                    )
                                                },
                                                modifier = Modifier.height(22.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
    }
}
}


/** 统一的功能页 Tab：选中/未选中同一形状，只靠颜色区分。 */
@Composable
private fun FeatureTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val borderCol = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val txtCol = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        else androidx.compose.ui.graphics.Color.Transparent)
            .border(1.dp, borderCol, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontSize = 12.sp, color = txtCol, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
    }
}

private val CATEGORY_ORDER = listOf(
    "file", "code", "system", "network", "screen", "media",
    "memory", "remote", "skill", "mcp", "other"
)

// Store keys, not resolved strings: top-level Localization.t() locks the startup language.
private val CATEGORY_LABELS = mapOf(
    "file" to "ui.file", "code" to "ui.code", "system" to "drawer.system",
    "network" to "ui.network", "screen" to "ui.screen", "media" to "ui.media",
    "memory" to "ui.memory_knowledge", "remote" to "ui.remote_bridge",
    "skill" to "ui.script_skills", "mcp" to "ui.mcp_tools", "other" to "ui.other"
)
