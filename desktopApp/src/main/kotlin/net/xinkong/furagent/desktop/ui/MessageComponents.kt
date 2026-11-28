@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class
)
package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.system.DesktopSpeechHelper
import net.xinkong.furagent.desktop.tools.DesktopTools.SubSessionProgress
import net.xinkong.furagent.shared.balance.BalanceMonitor
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.*
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.util.*
import java.io.File

@Composable
internal fun MessageItemWithMenu(
    msg: ChatMessage,
    onCopy: (ChatMessage) -> Unit,
    onRegenerate: (ChatMessage) -> Unit,
    onEditAndRegenerate: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onContinue: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit,
    toolStatus: Boolean? = null,
    /** 与上一条消息同分钟时传 false：不渲染时间戳行，气泡间不再被重复时间戳撑开。 */
    showTime: Boolean = true,
    /** 该消息是否处于就地编辑态：气泡原位变成编辑卡，不再弹居中大 Dialog。 */
    editing: Boolean = false,
    onCancelEdit: () -> Unit = {},
    onSaveEdit: (ChatMessage, String) -> Unit = { _, _ -> }
) {
    // 思考过程独立成块渲染（一层折叠）；仍套自定义复制菜单——
    // 原生右键菜单被 NoNativeTextMenu 全局屏蔽，若不套菜单该类消息将完全无法复制（诉求 #8）。
    if (msg.type == "reasoning") {
        CopyableWorkItem(msg = msg, onCopy = onCopy) {
            Box(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                ReasoningStep(msg.content)
            }
        }
        return
    }
    // 就地编辑：气泡原位替换成编辑卡，点外部即取消，不遮罩、不居中、不打断上下文。
    if (editing) {
        InlineEditCard(
            msg = msg,
            onCancel = onCancelEdit,
            onSave = { draft -> onSaveEdit(msg, draft) }
        )
        return
    }
    var menuOpen by remember { mutableStateOf(false) }
    var menuOffset by remember { mutableStateOf(Offset.Zero) }

    Box {
        Box(
            Modifier.pointerInput(msg.id) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            val pos = event.changes.firstOrNull()?.position ?: Offset.Zero
                            menuOffset = pos
                            menuOpen = true
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            }
        ) {
            MessageRow(msg, onImageClick, toolStatus, showTime)
        }

        // 菜单关闭时不要留下 1dp 锚点 Box：它带 offset 且是独立命中节点，
        // 菜单反复开关后残留的锚点堆叠在消息区，可能吞掉那一小片区域的点击。
        if (menuOpen) {
        Box(
            Modifier
                .offset {
                    IntOffset(menuOffset.x.toInt(), menuOffset.y.toInt())
                }
                .size(1.dp)
        ) {
            CompactDropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = CardColor()
            ) {
                CompactDropdownMenuItem(
                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.copy"), fontSize = 12.sp, color = TextPrimary()) },
                    onClick = { menuOpen = false; onCopy(msg) }
                )

                // 朗读此消息（仅 assistant 的 text 消息）
                if (msg.role == "assistant" && msg.type == "text" && msg.content.isNotBlank()) {
                    CompactDropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = null,
                                    tint = TextSecondary(),
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.read_this_message_aloud"), fontSize = 12.sp, color = TextPrimary())
                            }
                        },
                        onClick = {
                            menuOpen = false
                            val clean = cleanForSpeech(msg.content)
                            if (clean.isNotBlank()) {
                                val ok = DesktopSpeechHelper.speakSmart(clean)
                                if (ok) ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.reading_aloud"))
                                else ToastBus.warn(net.xinkong.furagent.shared.i18n.Localization.t("ui.read_aloud_failed_not_supported_by_this_system"))
                            }
                        }
                    )
                }

                if (msg.type == "tool_call") {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_run"), fontSize = 12.sp, color = TextPrimary()) },
                        onClick = { menuOpen = false; onReExecute(msg) }
                    )
                }
                // 体验优化 任意 text 类型都可编辑
                if (msg.type == "text") {
                    CompactDropdownMenuItem(
                        text = {
                            Text(
                                if (msg.role == "user") net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_and_regenerate") else net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_this_message_content"),
                                fontSize = 12.sp, color = TextPrimary()
                            )
                        },
                        onClick = { menuOpen = false; onEditAndRegenerate(msg) }
                    )
                }
                if (msg.interrupted && msg.role == "assistant" && msg.type == "text") {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.continue_generation"), fontSize = 12.sp, color = TextPrimary()) },
                        onClick = { menuOpen = false; onContinue(msg) }
                    )
                }
                if (msg.role == "assistant" && msg.type == "text") {
                    CompactDropdownMenuItem(
                        text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.regenerate"), fontSize = 12.sp, color = TextPrimary()) },
                        onClick = { menuOpen = false; onRegenerate(msg) }
                    )
                }
                CompactDropdownMenuItem(
                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete"), fontSize = 12.sp, color = ErrorColor()) },
                    onClick = { menuOpen = false; onDelete(msg) }
                )
            }
        }
        }
    }

}

// 空状态

@Composable
internal fun EmptyChatState(hasApiKey: Boolean, onOpenSettings: () -> Unit, onPromptClick: ((String) -> Unit)? = null) {
    // 视觉重做：对齐 WorkBuddy 的克制风格。
    // 旧版 42sp 巨型标题 + 60dp 上下留白，视觉头重脚轻、中间一大片空。
    // 新版收敛字号、补引导语与快捷 pill，把"冷清的空白"变成"有方向感的起点"。
    // 文案统一走 Strings（渐进式 i18n）。
    Column(
        Modifier.fillMaxSize().padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("app.name"),
            fontSize = 32.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.8).sp,
            color = TextPrimary()
        )
        Spacer(Modifier.height(8.dp))
        Text(
            net.xinkong.furagent.shared.i18n.Localization.t("welcome.input_hint"),
            fontSize = 15.sp,
            color = TextSecondary()
        )

        if (!hasApiKey) {
            Spacer(Modifier.height(28.dp))
            GlassShadow(elevation = Shadow.MD, shape = RoundedCornerShape(Radius.LG)) {
                Surface(
                    color = CardColor(),
                    shape = RoundedCornerShape(Radius.LG),
                    border = BorderStroke(1.dp, BorderColor()),
                    modifier = Modifier.width(400.dp)
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("welcome.no_key_title"),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = WarningColor()
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("welcome.no_key_body"),
                            fontSize = 12.sp,
                            color = TextSecondary()
                        )
                        Spacer(Modifier.height(14.dp))
                        PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("welcome.no_key_action")) { onOpenSettings() }
                    }
                }
            }
        }
    }
}

/**
 * 消息就地编辑卡：替代原来的居中大 Dialog。
 * 草稿状态按消息 id 保存，进入编辑态才创建，滚动/重组不丢；取消即丢弃。
 */
@Composable
internal fun InlineEditCard(
    msg: ChatMessage,
    onCancel: () -> Unit,
    onSave: (String) -> Unit
) {
    DesktopInlineEditor(
        value = msg.content,
        onSave = onSave,
        onCancel = onCancel,
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_message"),
        saveLabel = net.xinkong.furagent.shared.i18n.Localization.t("ui.save_and_regenerate"),
        draftKey = msg.id,
        singleLine = false
    )
}

// 消息分发

/**
 * 代码块「复制」统一反馈（诉求 #8）：SafeClipboard.setText 有 3 次重试，
 * 但返回 Boolean 此前被忽略——剪贴板被占时静默失败。这里成功/失败都出 Toast。
 */
private fun copyCodeWithFeedback(code: String) {
    val ok = SafeClipboard.setText(code)
    if (ok) {
        ToastBus.info(net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
    } else {
        ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_failed_clipboard_busy"))
    }
}

@Composable
internal fun MessageRow(msg: ChatMessage, onImageClick: (String) -> Unit, toolStatus: Boolean? = null, showTime: Boolean = true) {
    when (msg.type) {
        "tool_call" -> ToolCallRow(msg, toolStatus)
        "tool_result" -> {
            // 子会话卡片：result 首行 SUB_SESSION:{id} 时渲染为子代理入口卡
            if (SubSessionInfo.isSubSession(msg.content)) SubSessionCard(msg)
            else ToolResultRow(msg, onImageClick)
        }
        "system_note" -> SystemNoteRow(msg)
        else -> TextMessageRow(msg, onImageClick = onImageClick, showTime = showTime)
    }
}

// 子会话卡片：AI 派生的独立子会话入口（不带历史的子代理）

object SubSessionNavigator {
    /** Main.kt 注册：打开子会话 */
    var open: ((String) -> Unit)? = null
    /** 从哪个会话点进来的（子会话顶部「返回」用；非子会话时为 null） */
    var originId: String? = null
}

@Composable
internal fun SubSessionCard(msg: ChatMessage) {
    // 解析逻辑统一走 shared SubSessionInfo
    val info = remember(msg.content) { SubSessionInfo.parse(msg.content) } ?: return
    val subId = info.id
    val title = info.title
    // 卡片原先固定显示「消息数：1」（派发瞬间写死的旧文本），永远不准。
    // 改为订阅子会话进度：运行中显示实时步数，结束后提示点击查看。
    val progressState by SubSessionProgress.state.collectAsState()
    val summary = progressState.results[subId]?.summary?.takeIf { it.isNotBlank() } ?: info.summary
    val live = remember(progressState) { SubSessionProgress.snapshot()[subId] }
    val metaText = if (live != null) {
        "子会话 · 进行中 · 已 ${live.steps} 步" +
                (if (live.elapsedMs > 0) " · ${live.elapsedMs / 1000}s" else "") +
                (if (live.lastTool.isNotBlank()) " · 当前 ${live.lastTool}" else "")
    } else {
        val lastResult = progressState.results[subId]
        when (lastResult?.status) {
            "failed" -> net.xinkong.furagent.shared.i18n.Localization.t("team.failed")
            else -> net.xinkong.furagent.shared.i18n.Localization.t("team.sub_session_done")
        }
    }

    Surface(
        color = CardColor(),
        shape = RoundedCornerShape(Radius.SM),
        border = BorderStroke(1.dp, BorderSubtle()),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { SubSessionNavigator.open?.invoke(subId) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Extension, contentDescription = null, modifier = Modifier.size(20.dp), tint = TextSecondary())
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        metaText,
                        fontSize = 11.sp,
                        color = TextSecondary()
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text("→", fontSize = 15.sp, color = TextSecondary())
            }
            if (summary.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                // 不硬截断：由 maxLines 控制折叠高度，
                // 避免 take(300) 把长摘要从中间砍断（可能砍掉关键错误信息）。
                Text(
                    summary,
                    fontSize = 12.sp,
                    color = TextSecondary(),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// 文本气泡

@Composable
internal fun TextMessageRow(
    msg: ChatMessage,
    isStreaming: Boolean = false,
    onImageClick: (String) -> Unit = {},
    showTime: Boolean = true
) {
    val isUser = msg.role == "user"
    val shadowColor = glassShadowColor()

    // 文件存在性探测必须在 IO 线程：早期在 remember 计算里同步 File.exists()，
    // 动画期间 Compose 每帧重组都会重做，UNC/网络盘会直接把 UI 事件线程卡死。
    var contentImages by remember(msg.content) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(msg.content) {
        contentImages = withContext(Dispatchers.IO) { ImagePathExtractor.extract(msg.content) }
    }
    val allImages = remember(msg.imagePaths, contentImages) {
        (msg.imagePaths + contentImages).distinct()
    }
    val displayContent = remember(msg.content, contentImages) {
        if (contentImages.isEmpty()) msg.content
        else {
            var t = msg.content
            contentImages.forEach { p ->
                t = t.replace(Regex("""!\[[^\]]*]\(${Regex.escape(p)}\)"""), "")
                t = t.lines().filter { line ->
                    line.trim().trim('`', '*', '"', '\'').removePrefix("file://") != p
                }.joinToString("\n")
            }
            t.trim()
        }
    }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            Modifier.widthIn(max = 1000.dp),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
        ) {
            // 思考归位 reasoning 已作为 type="reasoning" 消息收进「工作过程」面板，
            // 不再在普通气泡上方重复流派一份。
            if (isUser) {
                // 用户消息：柔和浅色气泡
                Surface(
                    color = AccentColor().copy(alpha = 0.12f),
                    shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
                    contentColor = TextPrimary()
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 9.dp)) {
                        if (displayContent.isNotBlank()) {
                            SelectionContainer {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    MarkdownText(
                                        text = stripInlineBlocks(displayContent),
                                        color = TextPrimary(),
                                        plainText = isStreaming,
                                        onCopyCode = ::copyCodeWithFeedback
                                    )
                                    if (isStreaming) {
                                        Spacer(Modifier.width(4.dp))
                                        BlinkingCursor(AccentColor())
                                    }
                                }
                            }
                        }
                        if (allImages.isNotEmpty()) {
                            if (displayContent.isNotBlank()) Spacer(Modifier.height(8.dp))
                            allImages.forEach { path ->
                                MessageImage(path) { onImageClick(path) }
                                Spacer(Modifier.height(6.dp))
                            }
                        }
                    }
                }
            } else {
                // AI 消息：柔和气泡
                Surface(
                    color = CardColor().copy(alpha = 0.4f),
                    shape = RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp),
                    contentColor = TextPrimary()
                ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 9.dp)) {
                        if (displayContent.isNotBlank()) {
                            SelectionContainer {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    MarkdownText(
                                        text = stripInlineBlocks(displayContent),
                                        color = TextPrimary(),
                                        plainText = isStreaming,
                                        onCopyCode = ::copyCodeWithFeedback
                                    )
                                    if (isStreaming) {
                                        Spacer(Modifier.width(4.dp))
                                        BlinkingCursor(AccentColor())
                                    }
                                }
                            }
                        }
                        if (allImages.isNotEmpty()) {
                            if (displayContent.isNotBlank()) Spacer(Modifier.height(8.dp))
                            allImages.forEach { path ->
                                MessageImage(path) { onImageClick(path) }
                                Spacer(Modifier.height(6.dp))
                            }
                        }
                    }
                }
            }
            if (!isStreaming) InlineBlocks(content = msg.content)
            if (!isStreaming && showTime) {
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        DateFormats.formatTimeShort(msg.timestamp),
                        fontSize = 11.sp,
                        color = TextMuted(),
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    if (msg.interrupted) {
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            color = ErrorColor().copy(alpha = 0.12f),
                            shape = RoundedCornerShape(Radius.MICRO)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.interrupted"),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = ErrorColor(),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}


// 图片展示

// 图片位图缓存：列表条目离屏后状态丢弃，回屏时避免重复读盘解码（约 24 张）
private val imageBitmapCache = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, ImageBitmap>
    ): Boolean = size > 24
}

@Composable
internal fun MessageImage(path: String, onClick: () -> Unit = {}) {
    val ext = path.substringAfterLast('.', "").lowercase()
    val unsupported = ext in UNSUPPORTED_IMAGE_EXTS
    val bitmap by produceState(
        synchronized(imageBitmapCache) { imageBitmapCache[path] },
        path
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                try {
                    if (unsupported) return@withContext null
                    val img = javax.imageio.ImageIO.read(File(path)) ?: return@withContext null
                    val maxDim = 320
                    val scale = minOf(maxDim.toFloat() / img.width, maxDim.toFloat() / img.height, 1f)
                    val w = (img.width * scale).toInt().coerceAtLeast(1)
                    val h = (img.height * scale).toInt().coerceAtLeast(1)
                    val buffered = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                    val g = buffered.createGraphics()
                    g.drawImage(img, 0, 0, w, h, null)
                    g.dispose()
                    val result = buffered.toComposeImageBitmap()
                    synchronized(imageBitmapCache) { imageBitmapCache[path] = result }
                    result
                } catch (_: Exception) { null }
            }
        }
    }

    val bmp = bitmap
    when {
        unsupported -> Text(
            "（$ext 格式不支持，请用 JPG/PNG/WEBP）",
            fontSize = 11.sp, color = ErrorColor(), modifier = Modifier.padding(4.dp)
        )
        bmp != null -> Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = Modifier
                .heightIn(max = 320.dp)
                .clip(RoundedCornerShape(Radius.XS))
                .clickable(onClick = onClick),
            contentScale = ContentScale.Fit
        )
        else -> Text(
            "（图片加载失败：$path）",
            fontSize = 11.sp, color = ErrorColor(), modifier = Modifier.padding(4.dp)
        )
    }
}

// 工具调用气泡

// 展开/收起用 pointerInput + detectTapGestures 挂在气泡 Row 上：
// - detectTapGestures 只在 touch slop 内抬起才触发 onTap，拖选手势优先交给
//   内部 SelectionContainer，因此「点任意位置展开」与「拖选文字复制」不再互斥；
// - 不再用 clickable（它会拦截所有 pointer，导致 Ctrl+C / 右键菜单失效）；
// - 右上角箭头仅作视觉指示，不再单独 clickable（诉求 #3，C7 注释同步）。

@Composable
internal fun ToolCallRow(msg: ChatMessage, status: Boolean? = null) {
    val shadowColor = glassShadowColor()
    var expanded by remember(msg.id) { mutableStateOf(false) }
    val collapsible = remember(msg.content) { needsCollapse(msg.content) }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
            Row(
                Modifier
                    .widthIn(max = 1000.dp)
                    .clip(RoundedCornerShape(Radius.MD))
                    .background(CardColor())
                    .border(1.dp, ToolColor().copy(alpha = 0.3f), RoundedCornerShape(Radius.MD))
                    // 整块可点展开/收起：slop 内抬起才触发，拖选文字仍交给 SelectionContainer。
                    .pointerInput(msg.id) {
                        detectTapGestures(onTap = { expanded = !expanded })
                    }
                    .animateContentSize(
                        animationSpec = spring(
                            dampingRatio = 0.78f,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )
            ) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(ToolColor()))
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (status != null) {
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .background(
                                        if (status) ResultColor() else ErrorColor(),
                                        CircleShape
                                    )
                                    .border(1.5.dp, if (status) ResultColor().copy(alpha = 0.3f) else ErrorColor().copy(alpha = 0.3f), CircleShape)
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_call"),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = ToolColor()
                        )
                        if (collapsible && !expanded) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "共 ${msg.content.length} 字符",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted()
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (collapsible) {
                            val rotation by animateFloatAsState(
                                targetValue = if (expanded) 180f else 0f,
                                animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                                label = "toolCallArrow"
                            )
                            // 箭头仅作视觉指示，整块展开由外层 pointerInput 负责。
                            Box(
                                Modifier.size(28.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.ExpandMore,
                                    contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                                    tint = TextSecondary(),
                                    modifier = Modifier
                                        .size(16.dp)
                                        .graphicsLayer { rotationZ = rotation }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    SelectionContainer {
                        Text(
                            msg.content,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextPrimary(),
                            lineHeight = 18.sp,
                            maxLines = if (expanded || !collapsible) 500 else 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
    }
}

@Composable
internal fun ToolResultRow(msg: ChatMessage, onImageClick: (String) -> Unit) {
    val shadowColor = glassShadowColor()
    var expanded by remember(msg.id) { mutableStateOf(false) }

    // 文件存在性探测必须在 IO 线程：早期在 remember 计算里同步 File.exists()，
    // 动画期间 Compose 每帧重组都会重做，UNC/网络盘会直接把 UI 事件线程卡死。
    var images by remember(msg.content) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(msg.content) {
        images = withContext(Dispatchers.IO) { ImagePathExtractor.extract(msg.content) }
    }
    val displayContent = remember(msg.content, images) {
        if (images.isEmpty()) msg.content
        else {
            var t = msg.content
            images.forEach { p ->
                t = t.replace(Regex("""!\[[^\]]*]\(${Regex.escape(p)}\)"""), "")
                t = t.lines().filter { line ->
                    line.trim().trim('`', '*', '"', '\'').removePrefix("file://") != p
                }.joinToString("\n")
            }
            t.trim()
        }
    }

    val collapsible = remember(displayContent) { needsCollapse(displayContent) }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
            Row(
                Modifier
                    .widthIn(max = 1000.dp)
                    .clip(RoundedCornerShape(Radius.MD))
                    .background(CardColor())
                    .border(1.dp, ResultColor().copy(alpha = 0.3f), RoundedCornerShape(Radius.MD))
                    .animateContentSize(
                        animationSpec = spring(
                            dampingRatio = 0.78f,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )
            ) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(ResultColor()))
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_result"),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = ResultColor()
                        )
                        if (msg.durationMs > 0) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                formatDuration(msg.durationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted()
                            )
                        }
                        if (collapsible && !expanded) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "共 ${displayContent.length} 字符",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted()
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (collapsible) {
                            val rotation by animateFloatAsState(
                                targetValue = if (expanded) 180f else 0f,
                                animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                                label = "toolResultArrow"
                            )
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(Radius.XS))
                                    .clickable { expanded = !expanded },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.ExpandMore,
                                    contentDescription = if (expanded) net.xinkong.furagent.shared.i18n.Localization.t("common.collapse") else net.xinkong.furagent.shared.i18n.Localization.t("ui.expand"),
                                    tint = TextSecondary(),
                                    modifier = Modifier
                                        .size(16.dp)
                                        .graphicsLayer { rotationZ = rotation }
                                )
                            }
                        }
                    }
                    if (displayContent.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        // 大文本分段统一：与 Android 端一致
                        // 未展开：前 200 行 + "..."；展开：前 2000 行 + 尾注
                        val maxInitialLines = 200
                        val lines = remember(displayContent) { displayContent.lines() }
                        val shownText = when {
                            !expanded && lines.size > maxInitialLines ->
                                lines.take(maxInitialLines).joinToString("\n")
                            expanded && lines.size > 2000 ->
                                lines.take(2000).joinToString("\n")
                            else -> displayContent
                        }
                        SelectionContainer {
                            Text(
                                shownText,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextPrimary(),
                                lineHeight = 18.sp,
                                maxLines = if (expanded) Int.MAX_VALUE else 8,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (expanded && lines.size > 2000) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "... 仅显示前 2000 行，共 ${lines.size} 行",
                                fontSize = 11.sp,
                                color = TextMuted().copy(alpha = 0.6f)
                            )
                        }
                    }
                    if (images.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        images.forEach { path ->
                            MessageImage(path) { onImageClick(path) }
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                }
            }
    }
}

// 系统提示胶囊

@Composable
internal fun SystemNoteRow(msg: ChatMessage) {
    net.xinkong.furagent.shared.ui.SystemNoticePill(
        text = msg.content,
        surfaceColor = CardStrongColor(),
        textColor = TextSecondary(),
        shape = RoundedCornerShape(Radius.PILL)
    )
}

// 深度思考面板（默认折叠，可展开）
@Composable
internal fun ReasoningPanel(text: String) = MessageRenderers.ReasoningPanel(
    text = text,
    accent = AccentColor(),
    muted = TextMuted(),
    bodyColor = TextSecondary(),
    headerShape = RoundedCornerShape(Radius.MICRO)
)

// 思考状态行

@Composable
internal fun DateSeparatorChip(text: String) = net.xinkong.furagent.shared.ui.DateSeparatorChip(
    text = text,
    surfaceColor = CardColor().copy(alpha = 0.6f),
    textColor = TextMuted(),
    shape = RoundedCornerShape(Radius.PILL)
)

@Composable
internal fun ThinkingBubble(text: String) {
    // 一张卡承载两种状态：工具执行中显示「执行中 <工具名> + 主参数摘要」，否则「思考中…」。
    // 两种状态共用同一套 Surface / 边框 / 留白，避免出现两套视觉语言。
    val run = ToolRunStatus.parse(text)
    val infiniteTransition = rememberInfiniteTransition(label = "thinking_desktop")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = furDurationSpec<Float>(Motion.SLOW_MS),
            repeatMode = RepeatMode.Reverse
        ),
        label = "thinkingAlpha"
    )
    // 秒表统一基于真实开始时间 + formatDuration，与任务浮条、工具结果同一口径。
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(run?.startedAtMs) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            nowMs = System.currentTimeMillis()
        }
    }
    val elapsedText = if (run != null && run.startedAtMs > 0)
        formatDuration((nowMs - run.startedAtMs).coerceAtLeast(0L)) else ""
    // 只显示主参数摘要，不把裸 JSON（如 {"name":"document"}）铺在消息流里。
    val detail = if (run != null) toolArgsSummary(run.args) else text
    Surface(
        color = CardColor(),
        shape = RoundedCornerShape(Radius.MD),
        border = BorderStroke(0.5.dp, ToolColor().copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .alpha(alpha)
                        .clip(CircleShape)
                        .background(FluidGradient.diagonal())
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (run != null)
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.running")
                    else
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.thinking"),
                    fontSize = 12.sp,
                    color = TextSecondary().copy(alpha = alpha),
                    fontWeight = FontWeight.Medium
                )
                if (run != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        run.tool, fontSize = 12.sp, color = ToolColor(),
                        fontWeight = FontWeight.SemiBold
                    )
                    if (elapsedText.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(elapsedText, fontSize = 11.sp, color = TextMuted())
                    }
                }
            }
            if (detail.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    detail,
                    fontSize = 12.sp,
                    color = TextMuted(),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * API 错误状态气泡。
 *
 * 为什么不用 AI 聊天气泡
 * 「HTTP 429 · 用量配额已用尽」不是 AI 说的话，是系统状态。
 * 用聊天气泡会让用户以为 AI 在回答，而且会污染对话历史。
 *
 * 样式与 [ThinkingBubble] 一致（卡片色 + 细边框），但：
 *   - 图标用警告三角，不用转圈（错误不是进行中）
 *   - 边框用警告橙（WarningColor），与限速提示同色，不用刺眼的红
 *   - 文案单行，不展开（详细信息看日志）
 */
@Composable
internal fun ErrorBubble(text: String, onRetry: (() -> Unit)? = null) {
    Surface(
        color = CardColor(),
        shape = RoundedCornerShape(Radius.MD),
        border = BorderStroke(0.5.dp, WarningColor().copy(alpha = 0.45f))
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = WarningColor(),
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text,
                fontSize = 12.sp,
                color = WarningColor().copy(alpha = 0.9f),
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            if (onRetry != null) {
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = onRetry,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.retry"),
                        tint = AccentColor(),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

// 输入区上方：新对话横幅 / 修改文件卡 · 输入区下方：token 状态栏

/** 用系统默认程序打开本地文件（点击修改文件卡里的文件/路径时用）。 */
internal fun openLocalFile(path: String) {
    net.xinkong.furagent.desktop.system.DesktopFileLauncher.open(path).onFailure { e ->
        net.xinkong.furagent.desktop.system.DesktopLogger.warn("Chat", "打开文件失败：$path · ${e.message}")
        ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_failed"))
    }
}

/** 在文件管理器中定位文件所在目录（与「用默认程序打开文件」是两种操作）。 */
internal fun revealLocalFile(path: String) {
    net.xinkong.furagent.desktop.system.DesktopFileLauncher.reveal(path).onFailure { e ->
        net.xinkong.furagent.desktop.system.DesktopLogger.warn("Chat", "打开所在文件夹失败：$path · ${e.message}")
        ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("ui.reveal_failed"))
    }
}
@Composable
internal fun ModifiedFilesCard(
    files: List<SessionAnalytics.ModifiedFile>,
    onOpenFile: (String) -> Unit = { openLocalFile(it) }
) {
    // 体验 默认展开路径列表（不再需要先点一下才看到文件）
    var showPaths by remember { mutableStateOf(true) }
    // 展开的路径列表在 LazyColumn 里，滚轮会被外层吃掉；
    // 这里自己接管滚轮事件，保证列表能滚。
    val fileScroll = rememberScrollState()
    val fileScope = rememberCoroutineScope()
    val totalSize = remember(files) { SessionAnalytics.totalSizeBytes(files) }
    val sizeStr = when {
        totalSize >= 1024L * 1024 -> net.xinkong.furagent.shared.util.formatFileSize(totalSize)
        totalSize >= 1024 -> "%.1f KB".format(totalSize / 1024.0)
        else -> "$totalSize B"
    }
    Surface(
        color = CardColor(),
        shape = RoundedCornerShape(Radius.SM),
        border = BorderStroke(1.dp, BorderSubtle()),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            // 头部：{N} 个文件 > · 总大小
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { showPaths = !showPaths },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${files.size} 个文件",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary()
                )
                Spacer(Modifier.weight(1f))
                Text(sizeStr, fontSize = 12.sp, color = TextSecondary())
            }
            Spacer(Modifier.height(10.dp))

            // 体验 不再显示横滑文件方块（占地方且与下方列表重复），
            // 直接展开完整路径列表，每行可点击打开文件。
            if (showPaths) {
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .onPointerEvent(PointerEventType.Scroll) { ev ->
                            val dy = ev.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                            if (dy != 0f) {
                                fileScope.launch { fileScroll.scrollBy(dy * 80f) }
                            }
                        }
                        .verticalScroll(fileScroll)
                ) {
                    files.forEach { f ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.MICRO))
                                .clickable { onOpenFile(f.path) }
                                .padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                f.path,
                                fontSize = 12.sp,
                                color = TextSecondary(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            val actionLabel = when (f.lastAction) {
                                "write" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.write")
                                "edit" -> net.xinkong.furagent.shared.i18n.Localization.t("common.edit")
                                "delete" -> net.xinkong.furagent.shared.i18n.Localization.t("common.delete")
                                "move" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.move")
                                "download" -> net.xinkong.furagent.shared.i18n.Localization.t("ui.download")
                                else -> f.lastAction
                            }
                            Text(
                                "$actionLabel ×${f.count}",
                                fontSize = 11.sp,
                                color = TextSecondary().copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 模型余额，固定在顶栏最右侧。没查过或没开开关时什么都不占。 */
@Composable
private fun BalanceChip() {
    val snapshot by BalanceMonitor.state.collectAsState()
    val text = snapshot?.text.orEmpty()
    if (text.isBlank()) return
    Text(
        "余额: $text",
        fontSize = 11.sp,
        color = TextSecondary(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

// 顶部功能区：子会话进度 + 子代理/修改历史入口（带边框，固定于消息区顶部）

@Composable
internal fun ChatTopBar(
    modifier: Modifier = Modifier,
    sessionId: String? = null,
    onOpenHistory: () -> Unit = {},
    temperature: Double = 0.1,
    presencePenalty: Double = 0.0,
    frequencyPenalty: Double = 0.0,
) {
    var subListOpen by remember { mutableStateOf(false) }
    var promptOpen by remember { mutableStateOf(false) }
    var hasPrompt by remember(sessionId) { mutableStateOf(false) }
    val progress by SubSessionProgress.state.collectAsState()
    val topBarScope = rememberCoroutineScope()

    // 会话专用提示词已配置标记（按钮上的 ●）
    LaunchedEffect(sessionId) {
        val sid = sessionId ?: return@LaunchedEffect
        topBarScope.launch(Dispatchers.IO) {
            hasPrompt = !DesktopSessionStore.load(sid)?.systemPrompt.isNullOrBlank()
        }
    }

    // 贴顶通栏：背景用侧边栏同款色 token（SidebarBg），底线用侧边栏分隔线同款（BorderColor）
    Column(modifier = modifier.background(SidebarBg())) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 三个入口固定在最左边 子代理 / 修改历史 / 提示词
            // 以前子会话进度段在最前面，一跑子代理就把这三个按钮顶到右边、
            // 甚至被弹窗盖住点不到。现在固定顺序：按钮在左，进度在右。
            // 在子会话内：一键返回来路会话（标准带边框按钮）
            if (sessionId?.startsWith("sub_") == true && SubSessionNavigator.originId != null) {
                OutlinedButton(
                    onClick = {
                        SubSessionNavigator.originId?.let { SubSessionNavigator.open?.invoke(it) }
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    border = BorderStroke(1.dp, BorderSubtle()),
                    shape = RoundedCornerShape(Radius.TINY),
                    modifier = Modifier.height(26.dp)
                ) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.back_2"), fontSize = 12.sp, color = AccentColor())
                }
                Spacer(Modifier.width(10.dp))
            }
            // P2 #9：子代理列表从全局居中大 Dialog 改为贴在按钮旁的 DropdownMenu 小浮层。
            Box {
                OutlinedButton(
                    onClick = { subListOpen = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    border = BorderStroke(1.dp, BorderSubtle()),
                    shape = RoundedCornerShape(Radius.TINY),
                    modifier = Modifier.height(26.dp)
                ) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.sub_agents"), fontSize = 12.sp, color = TextSecondary())
                }
                CompactDropdownMenu(
                    expanded = subListOpen,
                    onDismissRequest = { subListOpen = false },
                    modifier = Modifier.widthIn(min = 280.dp, max = 380.dp)
                ) {
                    SubSessionListPanel(sessionId = sessionId, onDismiss = { subListOpen = false })
                }
            }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(
                onClick = { onOpenHistory() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                border = BorderStroke(1.dp, BorderSubtle()),
                shape = RoundedCornerShape(Radius.TINY),
                modifier = Modifier.height(26.dp)
            ) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_history"), fontSize = 12.sp, color = TextSecondary())
            }
            // 会话专用提示词入口：已配置时高亮 ●，一眼可见当前会话带指令
            if (sessionId != null) {
                Spacer(Modifier.width(6.dp))
                OutlinedButton(
                    onClick = { promptOpen = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    border = BorderStroke(1.dp, if (hasPrompt) AccentColor().copy(alpha = 0.5f) else BorderSubtle()),
                    shape = RoundedCornerShape(Radius.TINY),
                    modifier = Modifier.height(26.dp)
                ) {
                    Text(
                        if (hasPrompt) net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt") else net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_2"),
                        fontSize = 12.sp,
                        color = if (hasPrompt) AccentColor() else TextSecondary()
                    )
                }
            }

            // 云端能力配置入口（ASR/TTS/OCR）：用户指定放在「提示词」右侧。
            Spacer(Modifier.width(6.dp))
            CloudMediaButton()

            // 子会话进度 放在最右边：占剩余空间，永远不会挤掉左边的按钮
            if (progress.running) {
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f).padding(end = 8.dp), contentAlignment = Alignment.CenterEnd) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f, fill = false)) {
                            if (progress.activeCount > 1 && progress.agents.isNotEmpty()) {
                                // 并行时逐个展示每个子代理在干什么，而不是只显示聚合步数。
                                Text(
                                    "并行 ${progress.activeCount} 个子会话执行中",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = TextPrimary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                progress.agents.forEach { a ->
                                    val line = buildString {
                                        if (a.title.isNotBlank()) append(a.title)
                                        if (a.phase.isNotBlank()) append(" · ${a.phase}")
                                        if (a.steps > 0) append(" · ${a.steps}步")
                                        if (a.elapsedMs > 0) append(" · ${a.elapsedMs / 1000}s")
                                        if (a.lastTool.isNotBlank()) append(" · ${a.lastTool}")
                                    }
                                    Text(
                                        line,
                                        fontSize = net.xinkong.furagent.shared.ui.FurUi.CaptionText,
                                        color = TextSecondary(),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (a.snippet.isNotBlank()) {
                                        Text(
                                            "    ${a.snippet}",
                                            fontSize = 10.sp,
                                            color = TextMuted(),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    "子代理 · ${progress.title}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = TextPrimary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    buildString {
                                        append("${progress.steps} 步")
                                        if ((progress.agents.firstOrNull()?.elapsedMs ?: 0L) > 0) {
                                            append(" · ${progress.agents.first().elapsedMs / 1000}s")
                                        }
                                        if (progress.phase.isNotBlank()) append(" · ${progress.phase}")
                                        if (progress.lastTool.isNotEmpty()) append(" · ${progress.lastTool}")
                                    },
                                    fontSize = net.xinkong.furagent.shared.ui.FurUi.CaptionText,
                                    color = TextSecondary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (progress.snippet.isNotBlank()) {
                                    Text(
                                        progress.snippet,
                                        fontSize = 10.sp,
                                        color = TextMuted(),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        CircularProgressIndicator(
                            Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = AccentColor()
                        )
                    }
                }
            }
            // 余额固定在最右侧：不参与子会话进度的 weight 分配
            Spacer(Modifier.width(10.dp))
            BalanceChip()
        }
        // 唯一边框：通栏底线（基础组件 HorizontalDivider，颜色与侧边栏分隔线一致）
        HorizontalDivider(
            thickness = 1.dp,
            color = BorderColor()
        )
    }
    if (promptOpen && sessionId != null) {
        SessionPromptDialog(
            sessionId = sessionId,
            temperature = temperature,
            presencePenalty = presencePenalty,
            frequencyPenalty = frequencyPenalty,
            onDismiss = { promptOpen = false },
            onSaved = { saved -> hasPrompt = saved.isNotBlank() }
        )
    }
}

/**
 * 会话专用提示词编辑：只作用于当前会话，追加在全局系统提示词之后。
 * 空文本保存 = 清除本会话的专用提示词。
 */
@Composable
internal fun SessionPromptDialog(
    sessionId: String,
    temperature: Double,
    presencePenalty: Double,
    frequencyPenalty: Double,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit
) {
    var text by remember { mutableStateOf("") }
    var loaded by remember(sessionId) { mutableStateOf(false) }
    var noTools by remember(sessionId) { mutableStateOf(false) }
    var noMemory by remember(sessionId) { mutableStateOf(false) }
    var temp by remember(temperature) { mutableStateOf(temperature.toFloat()) }
    // P2 #8：惩罚范围收窄到 ±1；历史配置里超出范围的值在这里 clamp 后再交给滑块。
    var pres by remember(presencePenalty) { mutableStateOf(presencePenalty.toFloat().coerceIn(-1f, 1f)) }
    var freq by remember(frequencyPenalty) { mutableStateOf(frequencyPenalty.toFloat().coerceIn(-1f, 1f)) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sessionId) {
        scope.launch(Dispatchers.IO) {
            val session = DesktopSessionStore.load(sessionId)
            text = session?.systemPrompt ?: ""
            noTools = session?.toolsDisabled == true
            noMemory = session?.memoryDisabled == true
            // 会话覆盖优先；未设置时沿用当前模型档位默认值。
            val s = session?.sampling
            temp = (s?.temperature ?: temperature).toFloat()
            pres = (s?.presencePenalty ?: presencePenalty).toFloat().coerceIn(-1f, 1f)
            freq = (s?.frequencyPenalty ?: frequencyPenalty).toFloat().coerceIn(-1f, 1f)
            loaded = true
        }
    }
    GlassDialog(
        title = net.xinkong.furagent.shared.i18n.Localization.t("ui.session_settings"),
        onDismiss = onDismiss,
        fullScreen = true,
        width = 560.dp,
        content = {
            Column {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.session_prompt_hint"),
                    fontSize = 12.sp, color = TextSecondary(), lineHeight = 18.sp
                )
                Spacer(Modifier.height(10.dp))
                if (!loaded) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("common.loading"), fontSize = 12.sp, color = TextMuted())
                } else {
                    GlassTextField(
                        text, { text = it },
                        placeholder = net.xinkong.furagent.shared.i18n.Localization.t("ui.e_g_always_reply_concisely_in_chinese_for_code_give_the_conc"),
                        singleLine = false, minLines = 6, maxLines = 16
                    )
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = BorderSubtle())
                Spacer(Modifier.height(10.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.sampling_params_session_hint"),
                    fontSize = 11.sp, color = TextSecondary(), lineHeight = 16.sp
                )
                Spacer(Modifier.height(8.dp))
                DesktopSamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.sampling_temperature"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.lower_is_more_stable_good_for_tool_use_higher_is_more_creati"),
                    value = temp, range = 0f..1.5f, steps = 29
                ) { temp = it }
                Spacer(Modifier.height(10.dp))
                DesktopSamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.presence_penalty"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.positive_encourages_new_topics_negative_encourages_repetitio"),
                    value = pres, range = -1f..1f, steps = 19
                ) { pres = it }
                Spacer(Modifier.height(10.dp))
                DesktopSamplingSlider(
                    label = net.xinkong.furagent.shared.i18n.Localization.t("ui.frequency_penalty"),
                    hint = net.xinkong.furagent.shared.i18n.Localization.t("ui.positive_suppresses_repeated_wording_negative_encourages_it"),
                    value = freq, range = -1f..1f, steps = 19
                ) { freq = it }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = BorderSubtle())
                Spacer(Modifier.height(10.dp))
                Text(
                    "本会话能力",
                    fontSize = 12.sp, color = TextSecondary(), lineHeight = 18.sp
                )
                Spacer(Modifier.height(8.dp))
                SessionCapabilityToggle(
                    label = "禁用工具调用",
                    hint = "开着时这一轮不提供任何工具：不能读写文件、不能执行命令、不能操作电脑，只能纯文字回答。",
                    checked = noTools
                ) { noTools = it }
                Spacer(Modifier.height(10.dp))
                SessionCapabilityToggle(
                    label = "禁用记忆",
                    hint = "开着时不注入长期记忆、用户画像、记忆地图、项目画像、知识库与执行路径，只保留本会话的聊天记录。",
                    checked = noMemory
                ) { noMemory = it }
            }
        },
        actions = {
            OutlinedButton(
                onClick = { EditorPageBus.close() },
                border = BorderStroke(1.dp, BorderSubtle()),
                shape = RoundedCornerShape(Radius.TINY)
            ) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"), fontSize = 13.sp, color = TextSecondary())
            }
            OutlinedButton(
                onClick = {
                    val trimmed = text.trim()
                    val sampling = net.xinkong.furagent.shared.data.SessionSampling(
                        temperature = temp.toDouble(),
                        presencePenalty = pres.toDouble(),
                        frequencyPenalty = freq.toDouble()
                    )
                    runCatching {
                        DesktopSessionStore.load(sessionId)?.let { s ->
                            DesktopSessionStore.save(
                                s.copy(
                                    systemPrompt = trimmed,
                                    sampling = sampling,
                                    toolsDisabled = if (noTools) true else null,
                                    memoryDisabled = if (noMemory) true else null
                                )
                            )
                        }
                    }
                    onSaved(trimmed)
                    EditorPageBus.close()
                },
                border = BorderStroke(1.dp, AccentColor().copy(alpha = 0.6f)),
                shape = RoundedCornerShape(Radius.TINY)
            ) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("common.save"), fontSize = 13.sp, color = AccentColor())
            }
        }
    )
}

/**
 * 会话级能力开关的一行：左标题+说明，右 Switch。
 * 与采样滑块同一视觉层级，放在 SessionPromptDialog 的「本会话能力」区块里。
 */
@Composable
private fun SessionCapabilityToggle(
    label: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, color = TextPrimary())
            Text(hint, fontSize = 11.sp, color = TextSecondary(), lineHeight = 16.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun DesktopSamplingSlider(
    label: String, hint: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, color = TextPrimary())
            Spacer(Modifier.weight(1f))
            Text(String.format(java.util.Locale.US, "%.2f", value), fontSize = 13.sp, color = AccentColor())
        }
        Text(hint, fontSize = 11.sp, color = TextSecondary())
        GradientSlider(value = value, onValueChange = onChange, valueRange = range, steps = steps)
    }
}

/**
 * 子代理入口：历史子会话列表（title 以 ↳ 开头），点击切入。
 * P2 #9：由全局居中大 Dialog 改为上下文用量同款就地浮层内容，
 * 尺寸由内容决定、贴近触发按钮，不铺满全屏。
 */
@Composable
internal fun SubSessionListPanel(sessionId: String?, onDismiss: () -> Unit) {
    var items by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var ownerId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sessionId) {
        scope.launch(Dispatchers.IO) {
            // 若当前会话本身是子会话，归属到母会话，展示同一批子代理
            val self = sessionId?.let { DesktopSessionStore.load(it) }
            val owner = self?.parentId ?: sessionId
            ownerId = owner
            items = if (owner == null) emptyList() else DesktopSessionStore.list()
                .filter { it.parentId == owner }
                .map { it.id to it.title }
        }
    }

    Column(Modifier.widthIn(min = 280.dp, max = 380.dp)) {
        // 小标题行：与上下文用量面板一致，点 × 收起。
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.sub_agents_sessions"),
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary(),
                modifier = Modifier.weight(1f)
            )
            Text(
                "×", fontSize = 16.sp, color = TextSecondary(),
                modifier = Modifier.clickable { onDismiss() }
            )
        }
        Column(
            Modifier
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
        ) {
            if (items.isEmpty()) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_sub_sessions_yet_when_ai_needs_a_fresh_context_for_a_subt"),
                    fontSize = 12.sp,
                    color = TextSecondary(),
                    modifier = Modifier.padding(vertical = 12.dp)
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
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Extension, contentDescription = null, modifier = Modifier.size(16.dp), tint = TextSecondary())
                    Spacer(Modifier.width(8.dp))
                    Text(
                        title,
                        fontSize = 13.sp,
                        color = TextPrimary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text("→", fontSize = 13.sp, color = TextSecondary())
                }
                if (i != items.lastIndex) GlassDivider(color = BorderSubtle())
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
            TextButton(onClick = {
                scope.launch(Dispatchers.IO) {
                    val owner = ownerId
                    if (owner != null) {
                        DesktopSessionStore.list()
                            .filter { it.parentId == owner }
                            .forEach { DesktopSessionStore.delete(it.id) }
                    }
                    items = if (owner == null) emptyList() else DesktopSessionStore.list()
                        .filter { it.parentId == owner }
                        .map { it.id to it.title }
                }
            }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_sub_sessions"),
                    fontSize = 12.sp, color = ErrorColor()
                )
            }
        }
    }
}

// 修改历史 + 一键回档（聊天页底栏入口）

/** patch 渲染：+ 绿 / - 红 / @@ 蓝 / 上下文灰。 */
@Composable
internal fun PatchView(patch: String) = MessageRenderers.PatchView(
    patch = patch,
    containerColor = CardStrongColor(),
    containerShape = RoundedCornerShape(Radius.TINY),
    metaColor = TextMuted(),
    accent = AccentColor(),
    addedColor = ResultColor(),
    removedColor = ErrorColor(),
    bodyColor = TextSecondary(),
    topPadding = 6.dp
)

// 输入卡片 / ChipSurface / ThinkingToggleChip / ModelQuickSelector / AttachmentThumb
// → 已拆到 ChatInputCard.kt
