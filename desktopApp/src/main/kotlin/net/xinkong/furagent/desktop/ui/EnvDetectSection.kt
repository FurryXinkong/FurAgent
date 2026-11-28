package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.desktop.system.EnvDetector
import net.xinkong.furagent.desktop.system.NativeFilePicker
import net.xinkong.furagent.shared.ui.Radius
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/**
 * 环境检测组件（从 SettingsPage.kt 拆分）。
 *
 * 包含 EnvDetectSection / EnvToolRow。
 */
// 环境检测

@Composable
fun EnvDetectSection(
    settings: DesktopSettings,
    onSettingsChange: (DesktopSettings) -> Unit,
    onInfo: (String) -> Unit
) {
    var refreshKey by remember { mutableIntStateOf(0) }
    var statuses by remember { mutableStateOf<List<EnvDetector.ToolStatus>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var installingKey by remember { mutableStateOf<String?>(null) }
    var installOutput by remember { mutableStateOf("") }
    var installingDialog by remember { mutableStateOf<String?>(null) }

    var visibleCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshKey) {
        loading = true
        statuses = EnvDetector.detectAll()
        loading = false
    }

    LaunchedEffect(statuses.size, refreshKey) {
        visibleCount = 0
        for (i in statuses.indices) {
            delay(30.milliseconds)
            visibleCount = i + 1
        }
    }

    val detectedCount = statuses.count { it.detected }

    HintText(net.xinkong.furagent.shared.i18n.Localization.t("ui.detects_common_dev_tools_installed_locally_ai_is_told_about"))
    HintText("点\"选择路径\"可手动指定可执行文件位置；手动路径优先于自动探测。")

    if (loading) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                Modifier.size(14.dp), strokeWidth = 2.dp, color = AccentColor()
            )
            Spacer(Modifier.width(10.dp))
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.detecting"), fontSize = 12.sp, color = TextSecondary())
        }
    } else {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.detected_n_tools", detectedCount, statuses.size),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = TextSecondary(),
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = {
                    EnvDetector.clearCache()
                    refreshKey++
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_check"), fontSize = 11.sp, color = AccentColor())
            }
        }
        GlassDivider(color = BorderSubtle())
        statuses.forEachIndexed { i, s ->
            AnimatedVisibility(
                visible = i < visibleCount,
                enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                        expandVertically(
                            animationSpec = furSpec(Motion.NORMAL_MS),
                            expandFrom = Alignment.Top
                        ),
                exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                        shrinkVertically(furSpec(Motion.QUICK_MS))
            ) {
                Column {
                    EnvToolRow(
                        status = s,
                        customPath = settings.customToolPaths[s.key] ?: "",
                        onInstall = {
                            installingKey = s.key
                            installOutput = ""
                            installingDialog = s.key
                        },
                        onPickPath = {
                            // 改用原生文件对话框
                            val f = NativeFilePicker.pickFile(
                                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_p_executable_p1", s.displayName)
                            ) ?: return@EnvToolRow
                            if (!f.exists() || !f.isFile) {
                                onInfo("所选文件不存在或不是文件：${f.absolutePath}")
                                return@EnvToolRow
                            }
                            if (!f.canExecute()) {
                                onInfo("所选文件没有执行权限：${f.absolutePath}")
                                return@EnvToolRow
                            }
                            val newMap = settings.customToolPaths.toMutableMap()
                            newMap[s.key] = f.absolutePath
                            onSettingsChange(settings.copy(customToolPaths = newMap))
                            onInfo("已设置 ${s.displayName} 路径：${f.absolutePath}")
                        },
                        onClearPath = {
                            val oldPath = settings.customToolPaths[s.key] ?: ""
                            val newMap = settings.customToolPaths.toMutableMap()
                            newMap.remove(s.key)
                            onSettingsChange(settings.copy(customToolPaths = newMap))
                            onInfo("已清除 ${s.displayName} 手动路径，回退到自动探测")
                            if (oldPath.isNotBlank()) {
                                ToastBus.undo("已清除 ${s.displayName} 手动路径") {
                                    val restore = settings.customToolPaths.toMutableMap()
                                    restore[s.key] = oldPath
                                    onSettingsChange(settings.copy(customToolPaths = restore))
                                }
                            }
                        },
                        onUseDetected = {
                            if (s.path.isBlank()) {
                                onInfo("未检测到 ${s.displayName} 的可执行文件路径，无法填入")
                                return@EnvToolRow
                            }
                            val newMap = settings.customToolPaths.toMutableMap()
                            newMap[s.key] = s.path
                            onSettingsChange(settings.copy(customToolPaths = newMap))
                            onInfo("已填入 ${s.displayName} 路径：${s.path}")
                        }
                    )
                    if (i != statuses.lastIndex) GlassDivider(color = BorderSubtle())
                }
            }
        }
    }

    installingDialog?.let { key ->
        val def = EnvDetector.TOOLS.firstOrNull { it.key == key }
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { if (installingKey == null) installingDialog = null },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnClickOutside = false
            )
        ) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = CardColor(),
                    shape = RoundedCornerShape(Radius.MD),
                    border = BorderStroke(1.dp, BorderColor()),
                    shadowElevation = 20.dp,
                    modifier = Modifier.width(800.dp).heightIn(min = 400.dp, max = 700.dp)
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text(
                            "正在安装：${def?.displayName ?: key}",
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary()
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            def?.let { EnvDetector.currentInstallCommand(it) } ?: "",
                            fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = TextMuted()
                        )
                        Spacer(Modifier.height(12.dp))
                        GlassDivider(color = BorderSubtle())
                        Spacer(Modifier.height(12.dp))
                        Box(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 250.dp, max = 500.dp)
                                .clip(RoundedCornerShape(Radius.XS))
                                .background(BgColor())
                                .padding(10.dp)
                        ) {
                            val vScroll = rememberScrollState()
                            LaunchedEffect(installOutput) {
                                vScroll.animateScrollTo(vScroll.maxValue)
                            }
                            Text(
                                installOutput.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.waiting_for_output") },
                                fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                color = TextPrimary(), lineHeight = 15.sp,
                                modifier = Modifier.verticalScroll(vScroll)
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (installingKey != null) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.installing_please_do_not_close_the_window"),
                                    fontSize = 11.sp, color = WarningColor(),
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                            SecondaryButton(
                                text = net.xinkong.furagent.shared.i18n.Localization.t("common.close"),
                                enabled = installingKey == null
                            ) {
                                installingDialog = null
                                EnvDetector.clearCache()
                                refreshKey++
                            }
                        }
                    }
                }
            }
        }

        LaunchedEffect(installingDialog) {
            if (installingKey == key) {
                val (ok, _) = EnvDetector.install(key) { line ->
                    installOutput = (installOutput + line + "\n").takeLast(20000)
                }
                installOutput += if (ok) "\n安装完成" else "\n安装失败"
                installingKey = null
            }
        }
    }

}

@Composable
fun EnvToolRow(
    status: EnvDetector.ToolStatus,
    customPath: String,
    onInstall: () -> Unit,
    onPickPath: () -> Unit,
    onClearPath: () -> Unit,
    onUseDetected: () -> Unit
) {
    val hasCustom = customPath.isNotBlank()
    val customValid = remember(customPath) {
        if (customPath.isBlank()) false
        else {
            val f = File(customPath)
            f.exists() && f.isFile && f.canExecute()
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val dotColor = when {
                hasCustom && customValid -> AccentColor()
                hasCustom && !customValid -> ErrorColor()
                status.detected -> ResultColor()
                else -> TextMuted()
            }
            Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        status.displayName,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextPrimary()
                    )
                    if (hasCustom) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier.clip(RoundedCornerShape(Radius.XS))
                                .background(
                                    if (customValid) AccentSoft()
                                    else ErrorColor().copy(alpha = 0.15f)
                                )
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text(
                                if (customValid) net.xinkong.furagent.shared.i18n.Localization.t("ui.customized") else net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_custom_path"),
                                fontSize = 9.sp,
                                color = if (customValid) AccentColor() else ErrorColor(),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    buildString {
                        if (hasCustom) {
                            append(customPath)
                            if (!customValid) append(net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid"))
                        } else if (status.detected) {
                            append(status.version.ifBlank { status.path })
                        } else {
                            append(status.description)
                        }
                    },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (hasCustom && !customValid) ErrorColor()
                    else if (status.detected || hasCustom) TextSecondary()
                    else TextMuted(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_path"), onClick = onPickPath)
            if (hasCustom) {
                DangerButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_2"), onClick = onClearPath)
            } else if (status.detected && status.path.isNotBlank()) {
                SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.use_detected_path"), onClick = onUseDetected)
            }
            if (!status.detected) {
                SecondaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.one_click_install"), onClick = onInstall)
            }
        }
    }
}
