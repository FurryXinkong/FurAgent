package net.xinkong.furagent.ui

import net.xinkong.furagent.shared.ui.FurDivider

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.data.HistoryStore
import net.xinkong.furagent.data.SessionStore
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.tools.BackupHelper
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.shared.ui.Radius
import java.io.File

/**
 * Android 端对话框组件（从 MainActivity.kt 拆分）。
 *
 * 包含 AndroidSubSessionListDialog / AndroidBackupHistoryDialog。
 */

/** 子代理入口：历史子会话列表（title 以 ↳ 开头），点击切入。 */
@Composable
fun AndroidSubSessionListDialog(sessionId: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var items by remember { mutableStateOf(emptyList<Pair<String, String>>()) }

    LaunchedEffect(sessionId) {
        items = withContext(Dispatchers.IO) {
            // 若当前会话本身是子会话，归属到母会话，展示同一批子代理
            val self = sessionId?.let { SessionStore.load(context, it) }
            val owner = self?.parentId ?: sessionId
            if (owner == null) emptyList()
            else SessionStore.list(context)
                // 只列当前会话（或所属母会话）派生的子会话
                .filter { it.parentId == owner }
                .map { it.id to it.title }
        }
    }

    // P2 #9：由 PocoAlertDialog 的全屏风格大弹窗改为上下文用量同款自适应小浮层，
    // 尺寸随内容收缩、贴近屏幕中部，不再铺满。
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(Radius.MD),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            modifier = Modifier
                .widthIn(min = 260.dp, max = 360.dp)
                .heightIn(max = 460.dp)
        ) {
            Column(Modifier.padding(vertical = 10.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sub_agents_sessions"),
                        fontSize = 14.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "×", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clickable { onDismiss() }
                    )
                }
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp)
                ) {
                    if (items.isEmpty()) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.no_sub_sessions_yet_when_ai_needs_a_fresh_context_for_a_subt"),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    for ((i, pair) in items.withIndex()) {
                        val (id, title) = pair
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    SubSessionNavigator.open?.invoke(id)
                                    onDismiss()
                                }
                                .padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Extension, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                title,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "→",
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (i != items.lastIndex) FurDivider()
                    }
                }
            }
        }
    }
}

/** 修改历史 + 一键回档（聊天页底栏入口）。 */
@Composable
fun AndroidBackupHistoryDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val backupDir = remember {
        val trashDir = File(context.filesDir, "temp/trash")
        BackupHelper.backupDirFor(trashDir.absolutePath)
    }
    val store = remember { HistoryStore.getInstance(context) }
    var entries by remember { mutableStateOf(emptyList<BackupHelper.BackupEntry>()) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(backupDir) {
        entries = store.listHistory(backupDir, 100)
    }

    PocoAlertDialog(
        onDismiss = onDismiss,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_history"),
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                if (entries.isEmpty()) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.no_backups_yet_after_enabling_pre_write_backup_restore_ai_ar"),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                for ((i, e) in entries.withIndex()) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            val actionLabel = when (e.action) {
                                "write" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.write")
                                "append" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.append")
                                "code_edit" -> net.xinkong.furagent.shared.i18n.Localization.t("common.edit")
                                else -> e.action
                            }
                            Text(
                                "${File(e.path).name} · $actionLabel",
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${DateFormats.formatShortDateTime(e.ts)} · ${e.path}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                status = net.xinkong.furagent.shared.i18n.Localization.t("ui.restoring")
                                statusIsError = false
                                val bytes = store.readBackup(e)
                                if (bytes == null) {
                                    status = net.xinkong.furagent.shared.i18n.Localization.t("ui.backup_file_missing")
                                    statusIsError = true
                                    return@launch
                                }
                                try {
                                    val target = File(e.path)
                                    target.parentFile?.mkdirs()
                                    target.writeBytes(bytes)
                                    status = "已回档：${e.path}"
                                    statusIsError = false
                                } catch (ex: Exception) {
                                    status = "回档失败：${ex.message}"
                                    statusIsError = true
                                }
                            }
                        }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.restore"))
                        }
                    }
                    if (i != entries.lastIndex) FurDivider()
                }
                status?.let {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        Icon(
                            if (statusIsError) Icons.Default.Error else Icons.Default.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(it, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.close"),
        onConfirm = onDismiss,
        dismissText = null
    )
}

/**
 * 会话专用提示词编辑（P1-1）。
 *
 * 与桌面端 SessionPromptDialog 对齐：
 *  - 只作用于当前会话，追加在全局系统提示词之后
 *  - 留空保存 = 清除本会话的专用提示词
 *  - 保存后下一条消息生效（AgentRunner 每轮实时读盘）
 */
@Composable
/**
 * 会话设置：会话专用提示词 + 该会话的三个采样参数。
 * 采样参数写回当前会话，未设置时才继承模型档位默认值，不影响其他会话。
 */
fun AndroidSessionPromptDialog(
    sessionId: String,
    temperature: Double,
    presencePenalty: Double,
    frequencyPenalty: Double,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var loaded by remember(sessionId) { mutableStateOf(false) }
    var temp by remember(temperature) { mutableStateOf(temperature.toFloat()) }
    // P2 #8：惩罚范围收窄到 ±1；历史配置里超出范围的值在这里 clamp 后再交给滑块。
    var pres by remember(presencePenalty) { mutableStateOf(presencePenalty.toFloat().coerceIn(-1f, 1f)) }
    var freq by remember(frequencyPenalty) { mutableStateOf(frequencyPenalty.toFloat().coerceIn(-1f, 1f)) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(sessionId) {
        scope.launch(Dispatchers.IO) {
            val session = SessionStore.load(context, sessionId)
            text = session?.systemPrompt ?: ""
            val s = session?.sampling
            temp = (s?.temperature ?: temperature).toFloat()
            pres = (s?.presencePenalty ?: presencePenalty).toFloat().coerceIn(-1f, 1f)
            freq = (s?.frequencyPenalty ?: frequencyPenalty).toFloat().coerceIn(-1f, 1f)
            loaded = true
        }
    }

    PocoAlertDialog(
        asPage = true,
        onDismiss = onDismiss,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.session_settings"),
        text = {
            // 编辑页宿主已经提供 verticalScroll，这里不再嵌套滚动容器。
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.session_prompt_hint"),
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!loaded) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("common.loading"),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_always_reply_concisely_in_chinese_for_code_give_the_conc"),
                                fontSize = 12.sp
                            )
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                        minLines = 4,
                        shape = RoundedCornerShape(Radius.SM),
                        colors = pocoFieldColors()
                    )
                }

                FurDivider()
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.sampling_params_session_hint"),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.sampling_temperature"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.lower_is_more_stable_good_for_tool_use_higher_is_more_creati"),
                    value = temp, range = 0f..1.5f, steps = 29
                ) { temp = it }
                SamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.presence_penalty"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.positive_encourages_new_topics_negative_encourages_repetitio"),
                    value = pres, range = -1f..1f, steps = 19
                ) { pres = it }
                SamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.frequency_penalty"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.positive_suppresses_repeated_wording_negative_encourages_it"),
                    value = freq, range = -1f..1f, steps = 19
                ) { freq = it }
            }
        },
        confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.save"),
        onConfirm = {
            val trimmed = text.trim()
            val session = SessionStore.load(context, sessionId)
            if (session != null) {
                val sampling = net.xinkong.furagent.shared.data.SessionSampling(
                    temperature = temp.toDouble(),
                    presencePenalty = pres.toDouble(),
                    frequencyPenalty = freq.toDouble()
                )
                SessionStore.save(context, session.copy(systemPrompt = trimmed, sampling = sampling))
            }
            onSaved(trimmed)
            onDismiss()
        },
        dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
        onDismissClick = onDismiss
    )
}

@Composable
private fun SamplingSlider(
    label: String, hint: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.weight(1f))
            Text(
                String.format(java.util.Locale.US, "%.2f", value),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Text(hint, fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        GradientSlider(value = value, onValueChange = onChange, valueRange = range, steps = steps)
    }
}
