package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.system.DesktopFileLauncher
import net.xinkong.furagent.desktop.system.EnvDetector
import net.xinkong.furagent.shared.ui.Spacing
import kotlin.time.Duration.Companion.milliseconds

/**
 * 功能页「环境」Tab：通用环境检测。
 *
 * 只显示本机检测到的开发工具（含多版本与路径）；未检测到的不占位。
 * 每条安装支持「打开路径」「编辑路径」「设为首选」。内置 Python 随包分发时优先列出。
 */
@Composable
fun EnvironmentTabContent() {
    var statuses by remember { mutableStateOf<List<EnvDetector.ToolStatus>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var visibleCount by remember { mutableIntStateOf(0) }
    var info by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<EnvDetector.ToolStatus?>(null) }
    var editText by remember { mutableStateOf("") }

    LaunchedEffect(refreshKey) {
        loading = true
        EnvDetector.clearCache()
        statuses = EnvDetector.detectedOnly()
        loading = false
    }
    LaunchedEffect(statuses.size, refreshKey) {
        visibleCount = 0
        for (i in statuses.indices) {
            delay(30.milliseconds)
            visibleCount = i + 1
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageTitleBar(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_detection"),
            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_subtitle")
        )
        ScrollableLazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = Spacing.PAGE_H, vertical = Spacing.PAGE_V),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (loading) net.xinkong.furagent.shared.i18n.Localization.t("ui.detecting") else net.xinkong.furagent.shared.i18n.Localization.t("ui.detected_tools", statuses.size),
                        fontSize = 12.sp, color = TextSecondary(), modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { refreshKey++ }) {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.redetect"), fontSize = 11.sp, color = AccentColor())
                    }
                }
            }
            info?.let { msg ->
                item { Text(msg, fontSize = 11.sp, color = TextSecondary()) }
            }
            statuses.forEachIndexed { i, s ->
                item(key = s.key) {
                    AnimatedVisibility(
                        visible = i < visibleCount,
                        enter = fadeIn() + expandVertically(),
                    ) {
                        GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
                            Column(Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        s.displayName,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = TextPrimary(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (s.installations.size > 1) {
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.version_count", s.installations.size), fontSize = 10.sp, color = TextMuted())
                                    }
                                }
                                Text(
                                    if (s.companions.isNotBlank()) "${s.description} · ${s.companions}"
                                    else s.description,
                                    fontSize = 11.sp, color = TextSecondary()
                                )
                                Spacer(Modifier.height(6.dp))
                                s.installations.forEach { inst ->
                                    Column(Modifier.fillMaxWidth()) {
                                        Text(
                                            buildString {
                                                if (inst.source == net.xinkong.furagent.shared.i18n.Localization.t("ui.builtin")) append("[" + net.xinkong.furagent.shared.i18n.Localization.t("ui.builtin") + "] ")
                                                append(inst.version.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.version_unknown") }).append("  ").append(inst.path)
                                            },
                                            fontSize = 10.sp,
                                            color = if (inst.source == net.xinkong.furagent.shared.i18n.Localization.t("ui.builtin")) AccentColor() else TextMuted(),
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row {
                                            TextButton(onClick = { revealPath(inst.path) }) {
                                                Text("打开此路径", fontSize = 10.sp, color = AccentColor())
                                            }
                                            Spacer(Modifier.width(4.dp))
                                            TextButton(onClick = {
                                                editText = inst.path
                                                editing = if (editing?.key == s.key) null else s
                                            }) {
                                                Text("编辑", fontSize = 10.sp, color = TextSecondary())
                                            }
                                        }
                                    }
                                }
                                if (editing?.key == s.key) {
                                    Spacer(Modifier.height(6.dp))
                                    GlassTextField(
                                        value = editText,
                                        onValueChange = { editText = it },
                                        label = "可执行文件路径（覆盖自动检测）",
                                        placeholder = s.path.ifBlank { "请输入完整路径" },
                                        monospace = true,
                                    )
                                    Row {
                                        TextButton(onClick = { editing = null }) { Text("取消", fontSize = 11.sp) }
                                        TextButton(onClick = {
                                            val path = editText.trim()
                                            if (path.isNotBlank()) {
                                                val cur = DesktopSettingsHolder.current
                                                val newMap = cur.customToolPaths.toMutableMap()
                                                newMap[s.key] = path
                                                val next = cur.copy(customToolPaths = newMap)
                                                DesktopSettingsHolder.current = next
                                                next.save()
                                                EnvDetector.clearCache()
                                                refreshKey++
                                                info = "已更新 ${s.displayName} 路径：$path"
                                            }
                                            editing = null
                                        }) { Text("保存", fontSize = 11.sp, color = AccentColor()) }
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                TextButton(onClick = {
                                    val cur = DesktopSettingsHolder.current
                                    val newMap = cur.customToolPaths.toMutableMap()
                                    newMap[s.key] = s.path
                                    val next = cur.copy(customToolPaths = newMap)
                                    DesktopSettingsHolder.current = next
                                    next.save()
                                    EnvDetector.clearCache()
                                    info = "已记录 ${s.displayName} 首选路径：${s.path}"
                                }) {
                                    Text("记录为首选路径", fontSize = 11.sp, color = AccentColor())
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 在系统文件管理器中定位并选中路径（文件选文件，目录开目录）。 */
private fun revealPath(path: String) {
    DesktopFileLauncher.reveal(path)
}
