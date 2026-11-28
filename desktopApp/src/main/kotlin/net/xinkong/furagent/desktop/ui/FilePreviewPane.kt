package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.system.TextFileEditor
import net.xinkong.furagent.desktop.system.openExternalUrl
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.util.ComposeMarkdownRenderer
import net.xinkong.furagent.shared.util.MarkdownColors
import java.io.File

/**
 * 聊天窗口右侧的文档预览区。
 *
 * 结构：标签栏（切换/关闭）→ 固定顶栏（路径与全部操作，编辑时追加取消/保存）→ 内容区。
 * 文本阅读与编辑共用同一个 [CodeEditor] 实例，只切换只读状态，因此进入编辑不会
 * 变形、不会闪烁、也不会丢失用户点击时的光标位置；行号在两种状态下都保留。
 */
@Composable
fun FilePreviewPane(
    paths: List<String>,
    activePath: String?,
    onSelect: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val current = activePath?.takeIf { it in paths } ?: paths.lastOrNull()
    var loadedText by remember { mutableStateOf<String?>(null) }
    var readError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    val editorScope = rememberCoroutineScope()
    val fieldState = rememberTextFieldState("")

    var editing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<TextFileEditor.Loaded?>(null) }
    var editError by remember { mutableStateOf<String?>(null) }
    var currentText by remember { mutableStateOf("") }

    LaunchedEffect(current, refreshKey) {
        loadedText = null
        readError = null
        editing = false
        saving = false
        original = null
        editError = null
        currentText = ""
        if (current == null) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { TextFileEditor.load(current) }
        result.onSuccess {
            original = it
            loadedText = it.text
            fieldState.setTextAndPlaceCursorAtEnd(it.text)
            currentText = it.text
        }.onFailure {
            readError = it.message ?: Localization.t("ui.edit_failed")
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { fieldState.text.toString() }.collect { text -> currentText = text }
    }

    val canQuickEdit = current?.let(::shouldOpenWithTextViewer) == true
    val dirty = editing && original?.text != currentText

    fun beginEdit() {
        if (current == null) return
        editing = true
        editError = null
    }

    fun cancelEdit() {
        val wasDirty = dirty
        val discarded = currentText
        editing = false
        saving = false
        editError = null
        if (discarded.isNotBlank() && wasDirty) {
            ToastBus.undo(Localization.t("ui.unsaved_discarded")) {
                editing = true
                fieldState.setTextAndPlaceCursorAtEnd(discarded)
                editError = null
            }
        }
    }

    fun saveEdit() {
        val path = current ?: return
        val loaded = original ?: return
        saving = true
        editError = null
        val text = currentText
        editorScope.launch {
            val result = withContext(Dispatchers.IO) { TextFileEditor.save(path, text, loaded) }
            saving = false
            result.onSuccess {
                editing = false
                ToastBus.info(Localization.t("ui.saved"))
                refreshKey++
            }.onFailure {
                editError = it.message ?: Localization.t("ui.save_failed")
                ToastBus.error(Localization.t("ui.save_failed"))
            }
        }
    }

    val isMarkdown = current?.let {
        it.endsWith(".md", ignoreCase = true) || it.endsWith(".markdown", ignoreCase = true)
    } == true
    val textColor = TextPrimary()
    val linkColor = AccentColor()
    val codeBg = CardColor()
    val divider = BorderSubtle()
    val mdColors = remember(textColor, linkColor, codeBg, divider) {
        MarkdownColors(
            textColor = textColor,
            linkColor = linkColor,
            codeBg = codeBg,
            quoteColor = textColor.copy(alpha = 0.6f),
            dividerColor = divider,
            tableBorderColor = divider
        )
    }

    val tabAnimSpec = Motion.timed<Color>(Motion.QUICK_MS, LocalReducedMotion.current)
    Column(modifier.fillMaxHeight().background(CardStrongColor())) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            paths.forEach { path ->
                val selected = path == current
                val tabBg by animateColorAsState(
                    targetValue = if (selected) AccentColor().copy(alpha = 0.14f) else Color.Transparent,
                    animationSpec = tabAnimSpec,
                    label = "previewTabBg"
                )
                val tabBorder by animateColorAsState(
                    targetValue = if (selected) AccentColor().copy(alpha = 0.35f) else BorderSubtle(),
                    animationSpec = tabAnimSpec,
                    label = "previewTabBorder"
                )
                val tabText by animateColorAsState(
                    targetValue = if (selected) AccentColor() else TextSecondary(),
                    animationSpec = tabAnimSpec,
                    label = "previewTabText"
                )
                Row(
                    Modifier
                        .clip(RoundedCornerShape(Radius.SM))
                        .background(tabBg)
                        .border(1.dp, tabBorder, RoundedCornerShape(Radius.SM)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .clickable { onSelect(path) }
                            .padding(start = 10.dp, end = 4.dp, top = 7.dp, bottom = 7.dp)
                    ) {
                        Text(
                            File(path).name,
                            fontSize = 12.sp,
                            color = tabText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    HoverTip(Localization.t("common.close")) {
                        IconActionButton(
                            icon = Icons.Default.Close,
                            onClick = { onCloseTab(path) },
                            contentDescription = Localization.t("common.close"),
                            tint = TextMuted(),
                            size = 24.dp
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .background(CardColor())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                current ?: "",
                fontSize = 11.sp,
                color = TextMuted(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (editing && dirty) {
                Text(
                    Localization.t("ui.unsaved"),
                    fontSize = 11.sp,
                    color = WarningColor(),
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            HoverTip(Localization.t("ui.copy_path")) {
                IconActionButton(
                    icon = Icons.Default.ContentCopy,
                    onClick = {
                        if (current != null) {
                            SafeClipboard.setText(current)
                            ToastBus.info(Localization.t("ui.copied"))
                        }
                    },
                    contentDescription = Localization.t("ui.copy_path"),
                    tint = TextSecondary(),
                    size = 28.dp
                )
            }
            HoverTip(Localization.t("ui.reveal_in_folder")) {
                IconActionButton(
                    icon = Icons.Default.FolderOpen,
                    onClick = { current?.let(::revealLocalFile) },
                    contentDescription = Localization.t("ui.reveal_in_folder"),
                    tint = TextSecondary(),
                    size = 28.dp
                )
            }
            HoverTip(Localization.t("ui.open_file")) {
                IconActionButton(
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    onClick = { current?.let(::openLocalFile) },
                    contentDescription = Localization.t("ui.open_file"),
                    tint = TextSecondary(),
                    size = 28.dp
                )
            }
            if (canQuickEdit) {
                Spacer(Modifier.width(4.dp))
                Box(Modifier.width(1.dp).height(18.dp).background(BorderSubtle()))
                Spacer(Modifier.width(4.dp))
                if (editing) {
                    SecondaryButton(Localization.t("common.cancel"), enabled = !saving) { cancelEdit() }
                    Spacer(Modifier.width(6.dp))
                    PrimaryButton(
                        text = Localization.t("common.save"),
                        enabled = dirty && !saving,
                        loading = saving
                    ) { saveEdit() }
                } else {
                    HoverTip(Localization.t("ui.quick_edit")) {
                        IconActionButton(
                            icon = Icons.Default.Edit,
                            onClick = { beginEdit() },
                            contentDescription = Localization.t("ui.quick_edit"),
                            tint = TextSecondary(),
                            size = 28.dp
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(BorderSubtle()))

        val err = readError
        val loaded = loadedText
        Box(Modifier.weight(1f).fillMaxWidth().background(CardColor())) {
            when {
                err != null -> Text(
                    "${Localization.t("ui.read_failed")}：$err",
                    fontSize = 12.sp,
                    color = ErrorColor(),
                    modifier = Modifier.padding(16.dp)
                )
                loaded == null -> Text(
                    Localization.t("common.loading"),
                    fontSize = 12.sp,
                    color = TextMuted(),
                    modifier = Modifier.padding(16.dp)
                )
                isMarkdown && !editing -> ComposeMarkdownRenderer(
                    text = loaded,
                    colors = mdColors,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    onLinkClick = { openExternalUrl(it) }
                )
                else -> CodeEditor(
                    state = fieldState,
                    readOnly = !editing,
                    error = editError,
                    onBeginEdit = { if (!editing) beginEdit() },
                    onSave = { saveEdit() },
                    onCancel = { cancelEdit() },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
