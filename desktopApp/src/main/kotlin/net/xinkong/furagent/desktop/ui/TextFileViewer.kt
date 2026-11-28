package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.shared.util.describe

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.LineNumberedTextViewer
import net.xinkong.furagent.shared.ui.glassPageBg
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File


/** 交给内置阅读器的扩展名；其余仍交给系统默认程序打开。 */
private val VIEWER_TEXT_EXTENSIONS = setOf(
    "txt", "md", "markdown", "log", "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "cfg",
    "conf", "properties", "csv", "tsv", "kt", "kts", "java", "py", "js", "jsx", "ts", "tsx",
    "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "sh", "bat", "ps1", "sql",
    "html", "htm", "css", "scss", "less", "vue", "gradle", "gitignore", "env", "diff", "patch",
    "tex", "rst", "adoc"
)

/** 是否用内置带行号阅读器打开（无扩展名的文件也按文本处理，避免误丢给系统）。 */
fun shouldOpenWithTextViewer(path: String): Boolean {
    val f = File(path)
    if (!f.isFile) return false
    val ext = f.extension.lowercase()
    return ext.isBlank() || ext in VIEWER_TEXT_EXTENSIONS
}

/**
 * 桌面端内置文本阅读器。
 *
 * 与安卓端共用 shared/ui/LineNumberedText.kt：带行号、LazyColumn 逐行渲染、
 * 可选中复制、跟随 MaterialTheme 深色/浅色。以前桌面端打开文件一律
 * rundll32/open/xdg-open 丢给外部程序，项目内没有自己的阅读器。
 */
@Composable
fun TextFileViewerDialog(path: String, onDismiss: () -> Unit) {
    var lines by remember { mutableStateOf<List<String>?>(null) }
    var hasMore by remember { mutableStateOf(false) }
    var copyText by remember { mutableStateOf("") }
    var readError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(path) {
        val result = loadTextFile(path)
        lines = result.lines
        hasMore = result.hasMore
        copyText = result.copyText
        readError = result.error
    }

    val err = readError
    val loaded = lines
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center
        ) {
            Row(
                Modifier
                    .size(1040.dp, 660.dp)
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp))
            ) {
                // 左侧信息栏：与知识库/设置等页的左栏同一套语言。
                Column(
                    Modifier
                        .width(196.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        .padding(horizontal = 14.dp, vertical = 16.dp)
                ) {
                    net.xinkong.furagent.shared.ui.KnowledgeNavGroupTitle(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.text_viewer")
                    )
                    Text(
                        File(path).name,
                        fontSize = 13.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(12.dp))
                    net.xinkong.furagent.shared.ui.FurDivider()
                    Spacer(Modifier.height(8.dp))
                    InfoLine(net.xinkong.furagent.shared.i18n.Localization.t("ui.file_path"), path)
                    InfoLine(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.line_count"),
                        if (loaded == null) "—" else if (hasMore) "${loaded.size}+" else "${loaded.size}"
                    )
                    InfoLine(net.xinkong.furagent.shared.i18n.Localization.t("ui.encoding"), "UTF-8")
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(
                        onClick = {
                            try {
                                Toolkit.getDefaultToolkit().systemClipboard
                                    .setContents(StringSelection(copyText), null)
                                ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.full_text_copied"))
                            } catch (e: Exception) {
                                ToastBus.error("复制失败：${e.message}")
                            }
                        },
                        enabled = copyText.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_loaded_content"), fontSize = 12.sp) }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius)
                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.close"), fontSize = 12.sp) }
                }

                // 右侧内容区
                Column(Modifier.weight(1f).fillMaxHeight().padding(16.dp)) {
                    when {
                        err != null -> Text("读取失败：$err", fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                        loaded == null -> Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("common.loading"),
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else -> LineNumberedTextViewer(
                            lines = loaded,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            hasMore = hasMore,
                            loadedLineCount = loaded.size
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
    }
}

internal data class ReaderLoadResult(
    val lines: List<String>,
    val hasMore: Boolean,
    val copyText: String,
    val error: String?
)

/**
 * 兼容别名：真正实现在 shared.util.TextFileReader（双端共用）。
 * 保留本函数与 ReaderLoadResult 供弹窗与守卫测试使用。
 */
internal suspend fun loadTextFile(path: String): ReaderLoadResult =
    net.xinkong.furagent.shared.util.TextFileReader.load(path).let {
        ReaderLoadResult(it.lines, it.hasMore, it.copyText, it.error)
    }
