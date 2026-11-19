package net.xinkong.furagent.ui.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.data.Memory
import net.xinkong.furagent.data.MemoryStore
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.DateFormats
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.theme.AppRadius

/**
 * 长期记忆 —— 整屏页面。
 *
 * 每条记忆加 Switch：关闭后不注入 system prompt，但仍留在列表。
 * 新加的记忆默认开启。
 */
@Composable
fun MemoryPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }

    // 最新在前：Store 保持升序是为 prompt 注入 takeLast 取最新，这里只翻转展示
    val allMemories = remember(refreshKey) { MemoryStore.list(context).asReversed() }
    val memories = remember(allMemories, searchQuery) {
        if (searchQuery.isBlank()) allMemories
        else allMemories.filter { it.content.contains(searchQuery, ignoreCase = true) }
    }

    var editingId by remember { mutableStateOf<String?>(null) }
    var editingContent by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var newContent by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }

    val enabledCount = allMemories.count { it.enabled }

    ApplyBackgroundBlur(true)

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.p_entries_p_enabled_p2", allMemories.size, enabledCount),
                onBack = onBack,
                actions = {
                    if (allMemories.isNotEmpty()) {
                        TextButton(onClick = { showClearConfirm = true }) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear"), color = MaterialTheme.colorScheme.error)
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
                    shape = RoundedCornerShape(AppRadius.MD_MINUS),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_a_memory_manually"))
                }
            }
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                // 必须用完整 padding：bottomBar（"添加记忆"按钮）高度在 padding.calculateBottomPadding() 里。
                // 旧代码只取 top，列表铺到屏幕底，最后一条被固定按钮栏盖住点不到。
                .padding(padding)
                .imePadding()
        ) {
            GlassSheen(
                modifier = Modifier.fillMaxWidth(),
                height = 100.dp,
                alpha = 0.06f
            )

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.search_memories")) },
                leadingIcon = {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        TextButton(onClick = { searchQuery = "" }) { Text("×") }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                singleLine = true,
                shape = RoundedCornerShape(AppRadius.MD_MINUS),
                colors = pocoFieldColors()
            )

            if (memories.isEmpty()) {
                val empty = searchQuery.isBlank()
                PocoEmptyState(
                    icon = Icons.Default.Psychology,
                    title = if (empty) net.xinkong.furagent.shared.i18n.Localization.t("ui.no_memories_yet") else net.xinkong.furagent.shared.i18n.Localization.t("ui.no_matches"),
                    subtitle = if (empty) net.xinkong.furagent.shared.i18n.Localization.t("ui.tell_ai_remember_i_don_t_like_cilantro_and_it_will_remember") else null,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(memories, key = { it.id }) { m ->
                        Box(
                            Modifier.animateItem(
                                fadeInSpec = tween(220),
                                placementSpec = tween(260),
                                fadeOutSpec = tween(160)
                            )
                        ) {
                            MemoryRow(
                                memory = m,
                                onToggleEnabled = { enabled ->
                                    MemoryStore.setEnabled(context, m.id, enabled)
                                    refreshKey++
                                },
                                onToggleMode = {
                                    val policy = net.xinkong.furagent.shared.memory.MemoryPolicy
                                    val next = if (policy.shouldInject(m.injectMode))
                                        policy.MODE_QUERY else policy.MODE_ALWAYS
                                    MemoryStore.setMode(context, m.id, next)
                                    refreshKey++
                                },
                                onCopy = {
                                    try {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                                as ClipboardManager
                                        cm.setPrimaryClip(
                                            ClipData.newPlainText("memory", m.content)
                                        )
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                                    } catch (_: Exception) { }
                                },
                                onEdit = {
                                    editingId = m.id
                                    editingContent = m.content
                                },
                                onDelete = { pendingDeleteId = m.id }
                            )
                        }
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
    }

    // 弹窗

    pendingDeleteId?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_memory")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_this_memory_cannot_be_undone")) },
            confirmButton = {
                TextButton(onClick = {
                    MemoryStore.remove(context, id)
                    refreshKey++
                    pendingDeleteId = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_all_memories")) },
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_memories_cannot_be_undone_continue_p1", allMemories.size)) },
            confirmButton = {
                TextButton(onClick = {
                    MemoryStore.clear(context)
                    refreshKey++
                    showClearConfirm = false
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cleared"))
                }) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.clear"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    editingId?.let { id ->
        AlertDialog(
            onDismissRequest = { editingId = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_memory")) },
            text = {
                OutlinedTextField(
                    value = editingContent,
                    onValueChange = { editingContent = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                    minLines = 3,
                    shape = RoundedCornerShape(AppRadius.MD_MINUS),
                    colors = pocoFieldColors()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (editingContent.isNotBlank()) {
                        MemoryStore.update(context, id, editingContent.trim())
                        refreshKey++
                    }
                    editingId = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save")) }
            },
            dismissButton = {
                TextButton(onClick = { editingId = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_memory")) },
            text = {
                OutlinedTextField(
                    value = newContent,
                    onValueChange = { newContent = it },
                    placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_the_user_is_an_android_developer")) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                    minLines = 3,
                    shape = RoundedCornerShape(AppRadius.MD_MINUS),
                    colors = pocoFieldColors()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (newContent.isNotBlank()) {
                        MemoryStore.add(context, newContent.trim())
                        refreshKey++
                        newContent = ""
                    }
                    showAdd = false
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.add")) }
            },
            dismissButton = {
                TextButton(onClick = { showAdd = false; newContent = "" }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }


}


// 记忆行

@Composable
private fun MemoryRow(
    memory: Memory,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleMode: () -> Unit,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    val time = DateFormats.formatShortDateTime(memory.createdAt)

    PocoCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    memory.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (memory.enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                    }
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        time,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!memory.enabled) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.deactivated"),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        net.xinkong.furagent.shared.memory.MemoryPolicy.label(memory.injectMode),
                        fontSize = 11.sp,
                        color = if (net.xinkong.furagent.shared.memory.MemoryPolicy
                                .shouldInject(memory.injectMode))
                            MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(Modifier.height(2.dp))
                TextButton(onClick = onToggleMode, contentPadding = PaddingValues(0.dp)) {
                    Text(
                        if (net.xinkong.furagent.shared.memory.MemoryPolicy
                                .shouldInject(memory.injectMode))
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.switch_to_query_only_saves_tokens") else net.xinkong.furagent.shared.i18n.Localization.t("ui.switch_to_full_injection"),
                        fontSize = 10.sp
                    )
                }
            }
            Spacer(Modifier.width(8.dp))

            Switch(
                checked = memory.enabled,
                onCheckedChange = onToggleEnabled,
                colors = pocoSwitchColors()
            )

            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.more"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.copy")) },
                        onClick = { showMenu = false; onCopy() }
                    )
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.edit")) },
                        onClick = { showMenu = false; onEdit() }
                    )
                    DropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error) },
                        onClick = { showMenu = false; onDelete() }
                    )
                }
            }
        }
    }
}