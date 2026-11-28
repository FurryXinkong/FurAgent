package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.Button

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius

/**
 * env_store 变量管理页面。
 *
 * 对应 AndroidToolHost 里的 SharedPreferences("FurAgentEnv")，key 前缀 env_。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg() + 顶部 GlassSheen
 *   - 空状态图标 56dp
 */
@Composable
fun EnvStorePage(onBack: () -> Unit) {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }

    val entries = remember(refreshKey) {
        try {
            val prefs = context.getSharedPreferences("FurAgentEnv", Context.MODE_PRIVATE)
            prefs.all
                .filterKeys { it.startsWith("env_") }
                .mapKeys { it.key.removePrefix("env_") }
                .mapValues { it.value?.toString() ?: "" }
                .toList()
                .sortedBy { it.first }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "读取 env_store 失败：${e.describe}"
            )
            emptyList()
        }
    }

    var editingKey by remember { mutableStateOf<String?>(null) }
    var editingValue by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var newKey by remember { mutableStateOf("") }
    var newValue by remember { mutableStateOf("") }
    var pendingDeleteKey by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    fun save(key: String, value: String): Boolean {
        return key.isNotBlank() && try {
            context.getSharedPreferences("FurAgentEnv", Context.MODE_PRIVATE)
                .edit {
                    putString("env_$key", value)
                }
            true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "写入 env_store 失败：${e.message}")
            false
        }
    }

    fun remove(key: String): Boolean {
        return try {
            context.getSharedPreferences("FurAgentEnv", Context.MODE_PRIVATE)
                .edit {
                    remove("env_$key")
                }
            true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "删除 env_store 失败：${e.message}")
            false
        }
    }

    fun clearAll(): Boolean {
        return try {
            val prefs = context.getSharedPreferences("FurAgentEnv", Context.MODE_PRIVATE)
            prefs.edit {
                prefs.all.keys.filter { it.startsWith("env_") }.forEach { remove(it) }
            }
            true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "清空 env_store 失败：${e.message}")
            false
        }
    }

    ApplyBackgroundBlur(true)

    // 删除确认
    pendingDeleteKey?.let { key ->
        AlertDialog(
            onDismissRequest = { pendingDeleteKey = null },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnClickOutside = false, dismissOnBackPress = false
            ),
            shape = RoundedCornerShape(Radius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_variable")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_this_cannot_be_undone_p1", key)) },
            confirmButton = {
                TextButton(onClick = {
                    if (remove(key)) {
                        refreshKey++
                    }
                    pendingDeleteKey = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteKey = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    // 清空确认
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnClickOutside = false, dismissOnBackPress = false
            ),
            shape = RoundedCornerShape(Radius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all_variables")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_variables_this_cannot_be_undone_p1", entries.size)) },
            confirmButton = {
                TextButton(onClick = {
                    if (clearAll()) {
                        refreshKey++
                    }
                    showClearConfirm = false
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.clear"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.environment_variables"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_variables_readable_writable_by_ai_via_env_store_p1", entries.size),
                onBack = onBack,
                actions = {
                    if (entries.isNotEmpty()) {
                        TextButton(onClick = { showClearConfirm = true }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("common.clear"), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            )
        },
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Button(
                    onClick = { showAdd = true },
                    shape = RoundedCornerShape(Radius.SM),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_variable"))
                }
            }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                // 完整 padding：bottomBar（"添加变量"按钮）高度在 calculateBottomPadding 里。
                // 旧代码只取 top，LazyColumn fillMaxSize 铺到底，最后一条被按钮栏盖住。
                .padding(padding)
                .imePadding()
        ) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )

            // 新增 / 编辑环境变量：就地编辑卡（非模态，列表仍可见）
            if (showAdd || editingKey != null) {
                Box(
                    Modifier.fillMaxWidth().align(Alignment.TopCenter)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    PocoCard {
                        Column(Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (showAdd) net.xinkong.furagent.shared.i18n.Localization.t("ui.add_variable")
                                    else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_variable"),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = {
                                    showAdd = false; editingKey = null
                                    newKey = ""; newValue = ""
                                }) { Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            }
                            if (showAdd) {
                                OutlinedTextField(
                                    value = newKey, onValueChange = { newKey = it },
                                    label = { Text("key") },
                                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_user_name")) },
                                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(Radius.SM), colors = pocoFieldColors()
                                )
                            } else {
                                Text("key：${editingKey}", style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            OutlinedTextField(
                                value = if (showAdd) newValue else editingValue,
                                onValueChange = { if (showAdd) newValue = it else editingValue = it },
                                label = { Text("值") },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
                                minLines = 3, shape = RoundedCornerShape(Radius.SM), colors = pocoFieldColors()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    showAdd = false; editingKey = null
                                    newKey = ""; newValue = ""
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
                                TextButton(onClick = {
                                    if (showAdd) {
                                        val k = newKey.trim()
                                        if (k.isBlank()) {
                                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.key_cannot_be_empty"))
                                        } else if (save(k, newValue)) {
                                            refreshKey++; showAdd = false; newKey = ""; newValue = ""
                                        }
                                    } else {
                                        val k = editingKey
                                        if (k != null && save(k, editingValue)) {
                                            refreshKey++; editingKey = null
                                        }
                                    }
                                }) { Text(if (showAdd) net.xinkong.furagent.shared.i18n.Localization.t("common.add") else net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
                            }
                        }
                    }
                }
            }

            if (entries.isEmpty()) {
                PocoEmptyState(
                    icon = Icons.Default.Storage,
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.no_variables"),
                    subtitle = "AI 可以通过 env_store 工具在不同对话轮次间传递数据。\n也可以在这里手动添加。",
                    modifier = Modifier.fillMaxSize(),
                    action = {
                        Button(
                            onClick = { showAdd = true },
                            shape = RoundedCornerShape(Radius.SM)
                        ) {
                            Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_variable"))
                        }
                    }
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(entries, key = { it.first }) { (key, value) ->
                        EnvEntryCard(
                            key = key,
                            value = value,
                            onCopy = {
                                try {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                            as android.content.ClipboardManager
                                    cm.setPrimaryClip(
                                        android.content.ClipData.newPlainText(key, value)
                                    )
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                                } catch (_: Exception) { }
                            },
                            onEdit = {
                                editingKey = key
                                editingValue = value
                            },
                            onDelete = { pendingDeleteKey = key }
                        )
                    }
                    item { Spacer(Modifier.height(16.dp)) }
                }
            }
        }
    }
}


// 变量卡片

// UI 统一 用 PocoCard 承载。

@Composable
private fun EnvEntryCard(
    key: String,
    value: String,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    PocoCard {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    key,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onCopy, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.ContentCopy, net.xinkong.furagent.shared.i18n.Localization.t("common.copy"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Edit, net.xinkong.furagent.shared.i18n.Localization.t("common.edit"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Default.Delete, net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            SelectionContainer {
                Text(
                    value.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.empty") },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}