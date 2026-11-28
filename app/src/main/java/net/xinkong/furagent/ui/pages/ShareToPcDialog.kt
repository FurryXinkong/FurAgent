package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.util.formatFileSize
import net.xinkong.furagent.system.SharedFileBus
import net.xinkong.furagent.ui.PocoAlertDialog
import java.io.File

/**
 * 分享文件进 FurAgent 后的弹窗：只提供"发送到电脑"，不再填输入框发给 AI。
 * 发给 AI 的入口收敛到"更多功能 → 发送文件"。
 */
@Composable
fun ShareToPcDialog(
    share: SharedFileBus.PendingShare,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val status by PcBridgeClient.status.collectAsState()
    val httpPort by PcBridgeClient.httpPort.collectAsState()
    val httpToken by PcBridgeClient.httpToken.collectAsState()
    val httpReady = status == PcBridgeClient.Status.CONNECTED && httpPort > 0 && httpToken.isNotBlank()

    var sending by remember { mutableStateOf(false) }
    var done by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }
    var resultText by remember { mutableStateOf("") }
    val files = share.files

    // 全部文件落盘后即可用 File 流直传，不依赖 content:// URI。
    fun sendAll() {
        if (sending || !httpReady || files.isEmpty()) return
        scope.launch {
            sending = true
            done = 0
            resultText = ""
            var allOk = true
            val msgs = mutableListOf<String>()
            files.forEach { f ->
                progress = 0f
                val file = File(f.path)
                if (!file.exists()) {
                    allOk = false
                    msgs += "${f.name}: file not found"
                    return@forEach
                }
                val (ok, msg) = PcBridgeClient.uploadStreamToPc(
                    fileName = f.name,
                    contentLength = file.length(),
                    openStream = { file.inputStream() },
                    onProgress = { read, total -> progress = if (total > 0) read.toFloat() / total else 0f }
                )
                if (!ok) allOk = false
                msgs += "${f.name}: $msg"
                done++
            }
            sending = false
            progress = 1f
            resultText = (if (allOk) "OK" else "FAILED") + " · " + msgs.joinToString("; ")
        }
    }

    PocoAlertDialog(
        onDismiss = { if (!sending) onDismiss() },
        title = Localization.t("ui.send_to_pc"),
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    Localization.t("ui.shared_files_send_to_pc_hint"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                files.forEach { f ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Description, null, modifier = Modifier.size(18.dp))
                        Text(
                            f.name,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(formatFileSize(f.size), style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(
                    if (httpReady) Localization.t("ui.http_channel_ready")
                    else Localization.t("ui.http_channel_not_ready_connect_first"),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (httpReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                if (sending) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text("${done}/${files.size}", style = MaterialTheme.typography.labelSmall)
                }
                if (resultText.isNotBlank()) {
                    Text(resultText, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmText = Localization.t("ui.send"),
        onConfirm = { sendAll() },
        confirmEnabled = httpReady && !sending && files.isNotEmpty(),
        dismissText = Localization.t("common.cancel"),
        onDismissClick = { if (!sending) onDismiss() }
    )
}
