package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.ui.PocoCard
import net.xinkong.furagent.ui.theme.AppRadius
import org.json.JSONObject

/**
 * 电脑互联 - 远程执行 Tab。
 *
 * 让手机直接操控电脑跑命令 / Python 脚本。底层复用已有的 WS 工具调用
 * （PcBridgeClient.callRemoteTool → 桌面 execute_command / python），
 * 不新建协议——这里只是把它产品化成一个顺手的控制台。
 */
@Composable
fun PcRemoteExecTab(
    modifier: Modifier = Modifier,
    connected: Boolean,
    onInfo: (String) -> Unit
) {
    var mode by remember { mutableIntStateOf(0) } // 0=命令 1=Python
    var code by remember { mutableStateOf("") }
    var timeout by remember { mutableStateOf("60") }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    var resultOk by remember { mutableStateOf(true) }
    val scroll = rememberScrollState()
    val context = androidx.compose.ui.platform.LocalContext.current

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!connected) {
            PocoCard {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_not_connected_2"), color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                Spacer(Modifier.height(4.dp))
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.connect_a_pc_in_configuration_first_before_using_remote_exec"), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
        }

        // 模式切换
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ExecModeChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.shell_command"), 0, mode) { mode = it }
            ExecModeChip(net.xinkong.furagent.shared.i18n.Localization.t("ui.python_script"), 1, mode) { mode = it }
        }

        PocoCard {
            Text(
                (if (mode == 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.shell_command_to_run_on_the_pc") else net.xinkong.furagent.shared.i18n.Localization.t("ui.python_code_to_run_on_the_pc")) +
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.the_pc_may_show_a_confirmation_before_execution_approve_it_t"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
            )
            Spacer(Modifier.height(8.dp))
            androidx.compose.material3.OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                placeholder = {
                    Text(
                        if (mode == 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_ls_la_furagent") else net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_print_hello_from_phone"),
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp
                    )
                },
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                minLines = 6,
                shape = RoundedCornerShape(AppRadius.MD)
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.timeout_s"), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = timeout, onValueChange = { timeout = it },
                    modifier = Modifier.width(90.dp), singleLine = true,
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp)
                )
            }
        }

        Button(
            enabled = connected && !running && code.isNotBlank(),
            onClick = {
                running = true
                result = ""
                val tool = if (mode == 0) "execute_command" else "python"
                val args = if (mode == 0) {
                    JSONObject().apply {
                        put("command", code)
                        put("timeout", timeout.toIntOrNull()?.coerceIn(5, 600) ?: 60)
                    }
                } else {
                    JSONObject().apply {
                        put("op", "run_code")
                        put("code", code)
                        put("timeout", timeout.toIntOrNull()?.coerceIn(5, 600) ?: 60)
                    }
                }
                kotlinx.coroutines.GlobalScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        PcBridgeClient.callRemoteTool(tool, args, (timeout.toIntOrNull() ?: 60) + 10)
                    }
                    resultOk = !r.startsWith("失败") && !r.startsWith("执行失败")
                    result = r
                    running = false
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (running) net.xinkong.furagent.shared.i18n.Localization.t("ui.running_2") else net.xinkong.furagent.shared.i18n.Localization.t("ui.run_on_pc"))
        }

        if (result.isNotBlank()) {
            PocoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (resultOk) net.xinkong.furagent.shared.i18n.Localization.t("ui.execution_result") else net.xinkong.furagent.shared.i18n.Localization.t("ui.execution_failed"),
                        color = if (resultOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        copyToClipboard(context, result)
                        onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.result_copied"))
                    }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy"), fontSize = 12.sp) }
                }
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        result.take(20000),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun ExecModeChip(label: String, index: Int, current: Int, onClick: (Int) -> Unit) {
    val selected = index == current
    Box(
        Modifier
            .clip(RoundedCornerShape(AppRadius.SM))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent)
            .clickable { onClick(index) }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label, fontSize = 12.sp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal
        )
    }
}

private fun copyToClipboard(context: android.content.Context, text: String) {
    try {
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("exec result", text))
    } catch (_: Exception) { }
}
