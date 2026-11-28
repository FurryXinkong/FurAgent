@file:OptIn(
    ExperimentalFoundationApi::class
)

package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.desktop.system.DesktopSpeechHelper
import net.xinkong.furagent.shared.ThinkingLevel
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.*
import net.xinkong.furagent.shared.util.*
import java.io.File
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

data class PendingAttachment(
    val path: String,
    val name: String,
    val isImage: Boolean
)

internal val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
internal val UNSUPPORTED_IMAGE_EXTS = setOf("heic", "heif", "avif", "tiff", "tif")
// 图片扩展名正则已抽到 shared ImagePathExtractor，这里不再使用

object ChatFocusTracker {
    @Volatile var chatPageVisible: Boolean = false
}

/**
 * 送给 TTS 前清理文本。
 */


internal fun cleanForSpeech(text: String): String =
    // 完整 15 正则清洗已移入 shared/util/SpeechCleaner
    SpeechCleaner.cleanForSpeech(text)


internal fun needsCollapse(content: String): Boolean =
    shouldCollapseContent(content, maxLines = 3, maxChars = 200)


@Composable
fun ChatPage(
    sessionId: String?,
    messages: List<ChatMessage>,
    streamingText: String,
    thinking: String,
    reasoning: String,
    /* 错误状态 API 错误（如「HTTP 429 · 用量配额已用尽」），渲染成状态小气泡。 */
    errorText: String = "",
    isLoading: Boolean,
    inputText: String,
    hasApiKey: Boolean,
    modelName: String,
    thinkingLevel: ThinkingLevel = ThinkingLevel.DEFAULT,
    supportsThinking: Boolean = true,
    chatProfiles: List<Pair<String, String>> = emptyList(),
    currentProfileId: String = "",
    onThinkingLevelChange: (ThinkingLevel) -> Unit = {},
    onSelectProfile: (String) -> Unit = {},
    scrollToMessageId: String? = null,
    onScrollToMessageHandled: () -> Unit = {},
    samplingTemperature: Double = 0.1,
    samplingPresence: Double = 0.0,
    samplingFrequency: Double = 0.0,
    onInputChange: (String) -> Unit,
    onSend: (List<PendingAttachment>) -> Unit,
    onStop: () -> Unit,
    onQueue: (List<PendingAttachment>) -> Unit = {},
    queuedCount: Int = 0,
    /** 生成中已入队、即时显示但尚未被回复的用户消息（不写历史，仅展示） */
    pendingUserMessages: List<String> = emptyList(),
    onOpenSettings: () -> Unit,
    onOpenHistory: () -> Unit = {},
    onCopyMessage: (ChatMessage) -> Unit = {},
    onRegenerateMessage: (ChatMessage) -> Unit = {},
    onEditAndRegenerate: (ChatMessage) -> Unit = {},
    /** 就地编辑：正在编辑的消息 id / 取消 / 保存（草稿由消息项自己持有）。 */
    editingMessageId: String? = null,
    onCancelEdit: () -> Unit = {},
    onSaveEdit: (ChatMessage, String) -> Unit = { _, _ -> },
    onReExecuteTool: (ChatMessage) -> Unit = {},
    onContinueMessage: (ChatMessage) -> Unit = {},
    onDeleteMessage: (ChatMessage) -> Unit = {},
    onRetryError: (() -> Unit)? = null,
    /** AI 结构化问答：内联在对话流末尾，替代全屏模态弹窗。 */
    askHeader: String? = null,
    askQuestion: String? = null,
    askOptions: List<String> = emptyList(),
    onAskAnswer: (String) -> Unit = {},
    onAskSkip: (() -> Unit)? = null
) {
    var attachments by remember { mutableStateOf<List<PendingAttachment>>(emptyList()) }
    var bottomReservedPx by remember { mutableIntStateOf(140) }
    var viewingImage by remember { mutableStateOf<String?>(null) }
    var previewPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var activePreview by remember { mutableStateOf<String?>(null) }
    var previewWidth by remember { mutableFloatStateOf(520f) }

    /** 文本类文件在右侧预览区打开；其他类型仍交系统默认程序。 */
    fun openFromChat(path: String) {
        if (!File(path).exists()) return
        if (shouldOpenWithTextViewer(path)) {
            if (path !in previewPaths) previewPaths = previewPaths + path
            activePreview = path
        } else {
            openLocalFile(path)
        }
    }

    // 子代理只读 子会话（sub_ 开头）是 AI 派发的任务上下文，用户只能看不能发
    val isSubSession = sessionId?.startsWith("sub_") == true

    val speechState by DesktopSpeechHelper.state.collectAsState()

    DisposableEffect(Unit) {
        ChatFocusTracker.chatPageVisible = true
        onDispose { ChatFocusTracker.chatPageVisible = false }
    }

    Row(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().weight(1f)) {
        NoNativeTextMenu {
        ChatMessageList(
            sessionId = sessionId,
            messages = messages,
            streamingText = streamingText,
            thinking = thinking,
            reasoning = reasoning,
            isLoading = isLoading,
            pendingUserMessages = pendingUserMessages,
            errorText = errorText,
            hasApiKey = hasApiKey,
            onOpenSettings = onOpenSettings,
            onOpenHistory = onOpenHistory,
            onPromptFill = onInputChange,
            onCopyMessage = onCopyMessage,
            onRegenerateMessage = onRegenerateMessage,
            onEditAndRegenerate = onEditAndRegenerate,
            editingMessageId = editingMessageId,
            onCancelEdit = onCancelEdit,
            onSaveEdit = onSaveEdit,
            onReExecuteTool = onReExecuteTool,
            onContinueMessage = onContinueMessage,
            onDeleteMessage = onDeleteMessage,
            onImageClick = { viewingImage = it },
            bottomReservedPx = bottomReservedPx,
            scrollToMessageId = scrollToMessageId,
            onScrollToMessageHandled = onScrollToMessageHandled,
            samplingTemperature = samplingTemperature,
            samplingPresence = samplingPresence,
            samplingFrequency = samplingFrequency,
            onRetryError = onRetryError,
            askHeader = askHeader,
            askQuestion = askQuestion,
            askOptions = askOptions,
            onAskAnswer = onAskAnswer,
            onAskSkip = onAskSkip,
            onOpenFile = { path -> openFromChat(path) },
            modifier = Modifier.fillMaxSize()
        )
        }

        val bgBottom = BgGradientBottom()
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(220.dp)
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.00f to Color.Transparent,
                            0.35f to bgBottom.copy(alpha = 0.35f),
                            0.65f to bgBottom.copy(alpha = 0.80f),
                            1.00f to bgBottom
                        )
                    )
                )
        )

        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    if (bottomReservedPx != coords.size.height) {
                        bottomReservedPx = coords.size.height
                    }
                }
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.fillMaxWidth(0.75f).widthIn(max = 1800.dp)) {
                    Column {
                        // 子代理页不要输入框 不是禁用，是根本不渲染。
                        // 子会话是 AI 派发的任务上下文，用户没有发消息的场景，
                        // 留个灰掉的输入框只会让人一直想点。
                        if (!isSubSession) {
                            // 任务进度常驻条：与输入框同层，跟随输入框一起上移，不随消息列表滚动。
                            TaskProgressBanner(
                                // 只传已落库的 assistant 正文，理由同手机端：
                                // streamingText 每 token 变化会导致每个字都重扫全量历史；
                                // 工具消息里的 tasks 样本会覆盖真实进度。
                                historyTexts = remember(messages) {
                                    messages
                                        .filter { it.role == "assistant" && it.type == "text" }
                                        .map { it.content }
                                },
                                sessionKey = sessionId ?: "",
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            ChatInputCard(
                                inputText = inputText,
                                onInputChange = onInputChange,
                                onSend = {
                                    val current = attachments
                                    attachments = emptyList()
                                    onSend(current)
                                },
                                onStop = onStop,
                                isLoading = isLoading,
                                onQueue = { onQueue(attachments) },
                                queuedCount = queuedCount,
                                enabled = hasApiKey,
                                readOnlyHint = null,
                                attachments = attachments,
                                onAttachmentsChange = { attachments = it },
                                onImageClick = { viewingImage = it },
                                modelName = modelName,
                                thinkingLevel = thinkingLevel,
                                supportsThinking = supportsThinking,
                                chatProfiles = chatProfiles,
                                currentProfileId = currentProfileId,
                                onThinkingLevelChange = onThinkingLevelChange,
                                onSelectProfile = onSelectProfile
                            )
                        }
                        // 本会话 token 总计：服务端真实 usage 优先；网关不返回 usage 时
                        // 用本地估算兜底并带 ≈ 标记。与输入框工具行的「本轮预算」不是一回事：
                        // 这里显示整段会话累计，换成估算也不会和预算重复。
                        val tokenTrace by net.xinkong.furagent.shared.ContextTraceStore.state.collectAsState()
                        val estimatedTokens = remember(messages) {
                            net.xinkong.furagent.shared.util.SessionAnalytics.costStats(messages).totalTokens
                        }
                        val sessionTokens = if (tokenTrace.apiCallCount > 0)
                            tokenTrace.cumulativePromptTokens + tokenTrace.cumulativeCompletionTokens
                        else estimatedTokens
                        val tokenText = net.xinkong.furagent.shared.formatTokenCount(
                            sessionTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        )
                        net.xinkong.furagent.shared.ui.SessionStatusBar(
                            text = net.xinkong.furagent.shared.i18n.Localization.t(
                                "ui.session_token_total", tokenText
                            ) + if (tokenTrace.apiCallCount > 0) "" else " ≈",
                            color = TextMuted(),
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        }

        SpeechProgressOverlay(speechState)
    }

    FurPaneTransition(visible = previewPaths.isNotEmpty()) {
        Spacer(
            Modifier
                .fillMaxHeight()
                .width(5.dp)
                .background(BorderColor())
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        previewWidth = (previewWidth - drag.x / density).coerceIn(320f, 900f)
                    }
                }
        )
        FilePreviewPane(
            paths = previewPaths,
            activePath = activePreview,
            onSelect = { activePreview = it },
            onCloseTab = { path ->
                previewPaths = previewPaths - path
                if (activePreview == path) activePreview = previewPaths.lastOrNull()
            },
            modifier = Modifier.width(previewWidth.dp)
        )
    }
    }

    viewingImage?.let { path ->
        ImageViewerDialog(path = path, onDismiss = { viewingImage = null })
    }
}

// 朗读浮层单独封装：ChatPage 外层是 Row，直接调 AnimatedVisibility 会撞 RowScope 重载。

@Composable
private fun SpeechProgressOverlay(state: DesktopSpeechHelper.State) {
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = state.speaking || state.error != null,
            enter = fadeIn(furSpec(Motion.NORMAL_MS)) + slideInVertically(
                animationSpec = furSpec(Motion.EXPAND_MS),
                initialOffsetY = { -it }
            ),
            exit = fadeOut(furSpec(Motion.QUICK_MS)) + slideOutVertically(
                animationSpec = furSpec(Motion.NORMAL_MS),
                targetOffsetY = { -it }
            ),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 32.dp, vertical = 8.dp)
        ) {
            SpeechProgressBar(
                state = state,
                onStop = { DesktopSpeechHelper.stop() },
                onClearError = { DesktopSpeechHelper.clearError() }
            )
        }
    }
}

// 朗读进度条

@Composable
private fun SpeechProgressBar(
    state: DesktopSpeechHelper.State,
    onStop: () -> Unit,
    onClearError: () -> Unit
) {
    val shadowColor = glassShadowColor()
    val isError = state.error != null

    Box(
        Modifier
            .fillMaxWidth()
            .widthIn(max = 900.dp)
            .shadow(
                elevation = Shadow.LG,
                shape = RoundedCornerShape(Radius.MD),
                clip = false,
                ambientColor = shadowColor,
                spotColor = shadowColor
            )
    ) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.MD),
            border = BorderStroke(
                1.dp,
                if (isError) ErrorColor().copy(alpha = 0.6f)
                else AccentColor().copy(alpha = 0.4f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (isError) Icons.Default.Error else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = null,
                        tint = if (isError) ErrorColor() else AccentColor(),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        if (isError) net.xinkong.furagent.shared.i18n.Localization.t("ui.read_aloud_failed") else net.xinkong.furagent.shared.i18n.Localization.t("ui.reading_aloud"),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isError) ErrorColor() else AccentColor()
                    )
                    if (!isError) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "· ${(state.progress * 100).roundToInt()}%",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextMuted()
                        )
                    }
                    Spacer(Modifier.weight(1f))

                    if (isError) {
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onClearError),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.close"),
                                tint = TextSecondary(),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else {
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onStop),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.stop_reading"),
                                tint = ErrorColor(),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                if (!isError) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { state.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = AccentColor(),
                        trackColor = BorderSubtle()
                    )
                }

                if (isError) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        state.error,
                        fontSize = 11.sp,
                        color = ErrorColor(),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                } else if (state.text.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        state.text,
                        fontSize = 11.sp,
                        color = TextSecondary(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

// 消息列表

@Composable
private fun ChatMessageList(
    sessionId: String?,
    messages: List<ChatMessage>,
    streamingText: String,
    thinking: String,
    reasoning: String,
    /** 任务是否进行中：实时思考只在运行中显示，结束后不残留 */
    isLoading: Boolean = false,
    /** 生成中即时显示的用户消息（display-only，不在 messages 历史里） */
    pendingUserMessages: List<String> = emptyList(),
    errorText: String = "",
    hasApiKey: Boolean,
    onOpenSettings: () -> Unit,
    onOpenHistory: () -> Unit = {},
    /** 空态快捷引导点击：把建议文案填入输入框（不直接发送）。 */
    onPromptFill: (String) -> Unit = {},
    onCopyMessage: (ChatMessage) -> Unit,
    onRegenerateMessage: (ChatMessage) -> Unit,
    onEditAndRegenerate: (ChatMessage) -> Unit,
    editingMessageId: String? = null,
    onCancelEdit: () -> Unit = {},
    onSaveEdit: (ChatMessage, String) -> Unit = { _, _ -> },
    onReExecuteTool: (ChatMessage) -> Unit,
    onContinueMessage: (ChatMessage) -> Unit = {},
    onDeleteMessage: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit,
    /** 点击修改文件卡里的路径：文本进右侧预览，其他交系统程序。 */
    onOpenFile: (String) -> Unit = { openLocalFile(it) },
    bottomReservedPx: Int,
    scrollToMessageId: String?,
    onScrollToMessageHandled: () -> Unit,
    samplingTemperature: Double = 0.1,
    samplingPresence: Double = 0.0,
    samplingFrequency: Double = 0.0,
    onRetryError: (() -> Unit)? = null,
    askHeader: String? = null,
    askQuestion: String? = null,
    askOptions: List<String> = emptyList(),
    onAskAnswer: (String) -> Unit = {},
    onAskSkip: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    key(sessionId) {
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val density = LocalDensity.current

        val bottomPadding = with(density) { (bottomReservedPx + 16).toDp() }

        val chatItems = remember(messages) { buildChatItems(messages) }
        // 压缩进度：复用「本轮执行异常已中断」同款灰色小胶囊，
        // 手动 / 自动压缩全程显示，结束即消失。
        val compacting by net.xinkong.furagent.shared.ContextUsageStore.compacting.collectAsState()
        // 任务完成结果卡的数据源（remember 必须在 Composable 上下文，不能放 LazyListScope）
        val modifiedFiles = remember(messages) {
            // 体验 只统计「本次对话」这一轮（最后一条 user 消息之后）改过的文件，
            // 而不是整个会话历史里所有改过的文件。
            val lastUserIdx = messages.indexOfLast { it.role == "user" }
            val turn = if (lastUserIdx >= 0) messages.subList(lastUserIdx, messages.size) else messages
            SessionAnalytics.collectModifiedFiles(turn)
        }

        val isAtBottom by remember {
            derivedStateOf { !listState.canScrollForward }
        }

        val totalCount = chatItems.size +
                (if (thinking.isNotEmpty() && streamingText.isEmpty()) 1 else 0) +
                (if (streamingText.isNotEmpty()) 1 else 0) +
                pendingUserMessages.size +
                (if (askHeader != null && askQuestion != null && askOptions.size >= 2) 1 else 0)

        suspend fun jumpToBottom() {
            if (totalCount <= 0) return
            try {
                listState.scrollToItem(totalCount - 1)
                // scrollBy 会被 clamp 到实际可滚动距离，不需要 repeat 循环
                listState.scrollBy(100_000f)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }

        LaunchedEffect(Unit) {
            if (messages.isNotEmpty() || totalCount > 0) {
                kotlinx.coroutines.delay(30.milliseconds)
                jumpToBottom()
            }
        }

        LaunchedEffect(scrollToMessageId, chatItems.size) {
            if (scrollToMessageId != null) {
                val idx = chatItems.indexOfFirst {
                    (it is ChatListItem.Single && it.msg.id == scrollToMessageId) ||
                            (it is ChatListItem.ToolsGroup &&
                                    it.items.any { m -> m.id == scrollToMessageId }) ||
                            (it is ChatListItem.WorkProcess &&
                                    it.items.any { m -> m.id == scrollToMessageId })
                }
                if (idx >= 0) {
                    try {
                        listState.animateScrollToItem(idx)
                    } catch (_: Exception) {
                        ensureActive()
                    }
                }
                onScrollToMessageHandled()
            }
        }

        // 用 userScrolledUp 标志替代 canScrollForward 判断。
        // canScrollForward 在新内容刚加入时因布局未稳定而返回错误值，导致滚动永远不触发。
        var userScrolledUp by remember { mutableStateOf(false) }

        // 检测用户主动上滑：滚动进行中且还能往下滚 → 用户上滑了
        // 程序自动滚动标志：普通变量即可（两个 collect 在同一作用域的协程里读写，
        // 不需要触发重组）。它让下面的手势检测忽略"程序自己滚到底"，
        // 否则自动滚动会把 canScrollForward 置 false、误把用户的上滑锁解除。
        var autoScrolling = false
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
                .collect { (scrolling, canForward) ->
                    if (!scrolling || autoScrolling) return@collect
                    if (canForward) userScrolledUp = true   // 用户手势上滑 → 锁定
                    else userScrolledUp = false              // 用户手势滚到底 → 解锁
                }
        }

        // 新消息出现时自动滚动（chatItems.size 变化）
        var lastItemCount by remember { mutableIntStateOf(0) }
        LaunchedEffect(chatItems.size) {
            if (chatItems.size > lastItemCount) {
                lastItemCount = chatItems.size
                val last = messages.lastOrNull()
                // 自动跟随规则：
                //   1. 用户没上滑 → 永远跟随
                //   2. 用户上滑了，但来了新的用户消息 → 跟随
                //   3. 用户上滑了，AI 正在流式输出 → 不跟随（用户在看历史，别拽回去）
                // 旧逻辑只看 last?.role == "user"，导致 AI 流式输出时完全不跟随。
                val shouldFollow = !userScrolledUp || last?.role == "user"
                if (scrollToMessageId == null && shouldFollow) {
                    jumpToBottom()
                }
            } else {
                lastItemCount = chatItems.size
            }
        }

        // 流式/思考内容变化时自动滚动（snapshotFlow 替代 LaunchedEffect 频繁 key 重启）
        LaunchedEffect(Unit) {
            // 只在 item 数变化时跟随到底，不再逐 token 强制滚动。
            // 逐 token 的 scrollToItem+scrollBy 会持续覆盖用户手势 = 滚动卡死；
            // 流式文字变长但 item 数不变时 LazyColumn 会自然延展，无需跳底。
            snapshotFlow { totalCount }
                .collect { count ->
                    val last = messages.lastOrNull()
                    val shouldFollow = !userScrolledUp || last?.role == "user"
                    if (shouldFollow && count > 0) {
                        autoScrolling = true
                        try {
                            listState.scrollToItem(count - 1)
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                        } finally {
                            autoScrolling = false
                        }
                    }
                }
        }

        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.fillMaxSize()) {
                // 顶部功能区（基础布局流首行，贴顶贴边零缝隙）
                ChatTopBar(
                    modifier = Modifier.fillMaxWidth(),
                    sessionId = sessionId,
                    onOpenHistory = onOpenHistory,
                    temperature = samplingTemperature,
                    presencePenalty = samplingPresence,
                    frequencyPenalty = samplingFrequency
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(end = 16.dp),
                    contentPadding = PaddingValues(
                        start = 32.dp,
                        end = 32.dp,
                        top = 8.dp,
                        bottom = bottomPadding
                    ),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                if (chatItems.isEmpty() && streamingText.isEmpty() && thinking.isEmpty()) {
                    item {
                        EmptyChatState(
                            hasApiKey = hasApiKey,
                            onOpenSettings = onOpenSettings,
                            // 快捷引导点击后填入输入框，用户可直接改写再发送。
                            onPromptClick = { onPromptFill(it) }
                        )
                    }
                }

                // 团队成员聚合卡：把当前会话派生的所有子代理汇总成一行（对齐 WorkBuddy）。
                // 数据来自消息里的 SUB_SESSION 返回；点击成员打开对应子会话。
                val hasTeam = messages.any {
                    it.type == "tool_result" && it.content.startsWith("SUB_SESSION:")
                }
                if (hasTeam) {
                    item(key = "team_members") {
                        val teamSubs = remember(messages) {
                            SubSessionInfo.collectFromTexts(
                                messages.filter { it.type == "tool_result" }.map { it.content }
                            )
                        }
                        val progress by net.xinkong.furagent.desktop.tools.DesktopTools.SubSessionProgress.state.collectAsState()
                        val members = teamSubs.map { sub ->
                            val agent = progress.agents.firstOrNull { it.id == sub.id }
                            val lastResult = progress.results[sub.id]
                            val running = progress.running && agent != null
                            val currentPhase = agent?.phase.orEmpty()
                            val currentSnippet = agent?.snippet.orEmpty()
                            val finalText = (lastResult?.summary ?: sub.summary).take(200)
                            // 步骤列表：运行中显示「当前阶段 + 最新动作」，完成后显示最终结果。
                            // 这些文本来自子会话实时进度（SubSessionProgress），无需额外 IO。
                            val steps = buildList {
                                if (agent != null && agent.steps > 0) {
                                    add(net.xinkong.furagent.shared.ui.MemberStep(
                                        title = "已执行 ${agent.steps} 步",
                                        done = !running
                                    ))
                                }
                                if (currentPhase.isNotBlank()) {
                                    add(net.xinkong.furagent.shared.ui.MemberStep(
                                        title = currentPhase,
                                        done = false,
                                        detail = currentSnippet.take(120)
                                    ))
                                }
                                if (!running && finalText.isNotBlank()) {
                                    add(net.xinkong.furagent.shared.ui.MemberStep(
                                        title = net.xinkong.furagent.shared.i18n.Localization.t("team.done"),
                                        done = true,
                                        detail = finalText
                                    ))
                                }
                            }
                            net.xinkong.furagent.shared.ui.TeamMember(
                                id = sub.id,
                                name = sub.title,
                                detail = if (running) {
                                    (currentSnippet.ifBlank { currentPhase })
                                } else {
                                    finalText.take(60)
                                },
                                status = when {
                                    running -> net.xinkong.furagent.shared.ui.MemberStatus.RUNNING
                                    lastResult?.status == "failed" ->
                                        net.xinkong.furagent.shared.ui.MemberStatus.FAILED
                                    else -> net.xinkong.furagent.shared.ui.MemberStatus.DONE
                                },
                                steps = steps,
                                fullDetail = if (running) currentSnippet else finalText
                            )
                        }
                        net.xinkong.furagent.shared.ui.TeamMembersCard(
                            members = members,
                            onMemberClick = { m -> SubSessionNavigator.open?.invoke(m.id) },
                            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp)
                        )
                    }
                }

                itemsIndexed(chatItems, key = { _, it -> it.key }) { index, item ->
                    // 入场动画统一交给 LazyColumn 的 animateItem，不再自己维护 alpha。
                    // 旧实现把「最后一条」用 remember 初始化成 alpha=0，再靠 item 内的
                    // LaunchedEffect 拉回 1f；从其他页面切回来时 ChatPage 整棵 composition
                    // 重建，底部工作过程条目若还没滚进可视区就不会被组合、LaunchedEffect
                    // 也不启动，于是整块气泡长期全透明（看起来像凭空消失），要等新的
                    // 工具调用触发滚动才回来。历史条目一律默认可见。
                    Box(
                        Modifier.animateItem(
                            fadeInSpec = furSpec(Motion.NORMAL_MS),
                            placementSpec = furSpec(Motion.SLOW_MS),
                            fadeOutSpec = null
                        )
                    ) {
                            when (item) {
                                is ChatListItem.Single -> {
                                    // 与上一条消息同分钟 → 隐藏本条时间戳行（重复时间戳是气泡间隔的主源）
                                    val prev = chatItems.getOrNull(index - 1)
                                    val showTime = prev !is ChatListItem.Single ||
                                        item.msg.timestamp / 60_000L != prev.msg.timestamp / 60_000L
                                    MessageItemWithMenu(
                                        msg = item.msg,
                                        showTime = showTime,
                                        onCopy = onCopyMessage,
                                        onRegenerate = onRegenerateMessage,
                                        onEditAndRegenerate = onEditAndRegenerate,
                                        editing = editingMessageId == item.msg.id,
                                        onCancelEdit = onCancelEdit,
                                        onSaveEdit = onSaveEdit,
                                        onReExecute = onReExecuteTool,
                                        onContinue = onContinueMessage,
                                        onDelete = onDeleteMessage,
                                        onImageClick = onImageClick
                                    )
                                }
                                is ChatListItem.ToolsGroup -> {
                                    ToolsGroupRow(
                                        group = item,
                                        onCopy = onCopyMessage,
                                        onReExecute = onReExecuteTool,
                                        onDelete = onDeleteMessage,
                                        onImageClick = onImageClick
                                    )
                                }
                                is ChatListItem.WorkProcess -> {
                                    WorkProcessRow(
                                        group = item,
                                        onCopy = onCopyMessage,
                                        onReExecute = onReExecuteTool,
                                        onDelete = onDeleteMessage,
                                        onImageClick = onImageClick,
                                        // 实时思考归位 运行中把流式思考挂到最后一条工作过程里（
                                        // 即最后一个工具调用之后）展开显示。
                                        liveReasoning = if (isLoading &&
                                            item === chatItems.lastOrNull() &&
                                            streamingText.isEmpty()
                                        ) reasoning else ""
                                    )
                                }
                                is ChatListItem.DateSeparator -> {
                                    DateSeparatorChip(item.displayText)
                                }
                            }
                    }
                }

                // 任务完成结果卡：本次会话编辑过的文件（功能强制常开）
                if (streamingText.isEmpty() && modifiedFiles.isNotEmpty()) {
                    item(key = "modified_files_result") {
                        ModifiedFilesCard(modifiedFiles, onOpenFile = onOpenFile)
                    }
                }

                // 深度思考直显 还没出现工作过程气泡时（第一次工具调用之前），
                // 流式思考没有宿主可挂；而下面的 thinking 气泡又只在 reasoning 为空时显示，
                // 结果开了深度思考后，从发消息到第一次工具调用之间思考过程完全看不到。
                // 这里在没有宿主时把思考过程单独显示出来。
                val liveReasoningHost = chatItems.lastOrNull() is ChatListItem.WorkProcess
                if (isLoading && reasoning.isNotBlank() && streamingText.isEmpty() && !liveReasoningHost) {
                    item(key = "live_reasoning_standalone") {
                        Box(Modifier.animateItem(fadeOutSpec = null)) {
                            LiveReasoningStep(reasoning)
                        }
                    }
                }

                // 实时思考 已归位到工作过程末尾（见 WorkProcessRow 的 liveReasoning），
                // 不再在气泡外面单独画一行「深度思考」。
                if (thinking.isNotEmpty() && streamingText.isEmpty() && reasoning.isBlank()) {
                    item {
                        Box(Modifier.animateItem(fadeOutSpec = null)) {
                            // 全限定顶层版：外层新增 Column 后，裸调会误解析为 ColumnScope 成员扩展
                            androidx.compose.animation.AnimatedVisibility(
                                visible = true,
                                enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                                        slideInVertically(
                                            animationSpec = furSpec(Motion.NORMAL_MS),
                                            initialOffsetY = { it / 4 }
                                        ),
                                exit = fadeOut(furSpec(Motion.QUICK_MS))
                            ) {
                                ThinkingBubble(thinking)
                            }
                        }
                    }
                }

                // 压缩中：灰色系统胶囊，和异常提示同款，不占 AI 气泡、不改聊天记录。
                if (compacting) {
                    item(key = "compacting_notice") {
                        Box(Modifier.animateItem(fadeOutSpec = null)) {
                            SystemNoteRow(
                                ChatMessage(
                                    role = "system",
                                    type = "system_note",
                                    content = net.xinkong.furagent.shared.i18n.Localization.t("ui.compacting_context")
                                )
                            )
                        }
                    }
                }

                // 错误状态气泡 与「重试中」同款样式，不是 AI 聊天气泡。
                // 任务结束后仍保留（sessionError 不在 finally 里清），
                // 直到用户下次发消息才清。
                if (errorText.isNotEmpty() && streamingText.isEmpty()) {
                    item {
                        Box(Modifier.animateItem(fadeOutSpec = null)) {
                            ErrorBubble(errorText, onRetry = onRetryError)
                        }
                    }
                }

                if (streamingText.isNotEmpty()) {
                    item {
                        Box(Modifier.animateItem(fadeOutSpec = null)) {
                            TextMessageRow(
                                ChatMessage(role = "assistant", content = streamingText, type = "text"),
                                isStreaming = true,
                                onImageClick = onImageClick
                            )
                        }
                    }
                }

                // 生成中即时显示的用户消息：紧跟在正在生成的那条之后，
                // 但不写入历史、不打断生成。等本轮结束由消费逻辑正式写入并触发下一轮。
                pendingUserMessages.forEach { pending ->
                    item {
                        Box(Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)) {
                            TextMessageRow(
                                ChatMessage(role = "user", content = pending, type = "text"),
                                onImageClick = onImageClick
                            )
                        }
                    }
                }

                // AI 结构化问答：内联卡片（非模态，不遮挡背后 UI）。
                item(key = "ask_user_card") {
                    Box(Modifier.animateItem()) {
                        net.xinkong.furagent.shared.ui.AskUserCard(
                            header = askHeader,
                            question = askQuestion,
                            options = askOptions,
                            onAnswer = onAskAnswer,
                            onSkip = onAskSkip,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
            
            if (chatItems.size >= 15) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 4.dp, top = 8.dp, bottom = 8.dp)
                        .fillMaxHeight()
                        .width(8.dp),
                    style = LocalScrollbarStyle.current.copy(
                        minimalHeight = 32.dp,
                        thickness = 8.dp,
                        shape = RoundedCornerShape(Radius.PILL),
                        hoverDurationMillis = 200,
                        unhoverColor = TextMuted().copy(alpha = 0.3f),
                        hoverColor = AccentColor().copy(alpha = 0.8f)
                    )
                )
            }
            }
            }

            AnimatedVisibility(
                visible = !isAtBottom && (chatItems.isNotEmpty() || streamingText.isNotEmpty()),
                enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                        slideInVertically(
                            animationSpec = furSpec(Motion.EXPAND_MS),
                            initialOffsetY = { it / 2 }
                        ) +
                        expandVertically(furSpec(Motion.EXPAND_MS)),
                exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                        shrinkVertically(furSpec(Motion.NORMAL_MS)) +
                        slideOutVertically(
                            animationSpec = furSpec(Motion.NORMAL_MS),
                            targetOffsetY = { it / 2 }
                        ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = 40.dp,
                        bottom = with(density) { (bottomReservedPx + 20).toDp() }
                    )
            ) {
                ExtendedFloatingActionButton(
                    onClick = {
                        scope.launch {
                            // 复用 jumpToBottom 的两阶段滚动逻辑，
                            // 等布局稳定后持续滚动直到真正触底。
                            jumpToBottom()
                        }
                    },
                    icon = { Icon(Icons.Default.VerticalAlignBottom, net.xinkong.furagent.shared.i18n.Localization.t("ui.back_to_bottom")) },
                    text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.latest")) },
                    containerColor = AccentColor(),
                    contentColor = OnAccent()
                )
            }

        }
    }
}

// MiniMap 已废弃，改用官方 VerticalScrollbar

// 消息组折叠

// 会话内可折叠面板（工具调用组 / 深度思考共用）

/**
 * 会话内所有可折叠列表的统一容器。
 *
 * 工具调用组、深度思考面板都基于它，保证布局、内边距、展开动画完全一致，
 * 唯一可定制的是强调色（accent）与头部内容（header）。
 *
 * 展开状态由容器自己管理：
 *  - 执行中（isRunning=true）默认展开，让用户实时看到执行内容；
 *  - 执行完成（isRunning 变为 false）自动折叠；
 *  - 用户手动点过之后不再自动干预。
 *
 * @param accent    强调色，决定边框与图标色
 * @param isRunning 是否正在执行（有调用未返回）
 * @param header    头部内容（图标 + 标题 + 右侧信息），不含展开箭头
 * @param content   展开后的内容
 */
@Composable
internal fun CollapsiblePanel(
    accent: Color,
    isRunning: Boolean = false,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) = FurCollapsiblePanel(
    accent = accent,
    containerColor = CardColor(),
    contentColor = TextSecondary(),
    shape = RoundedCornerShape(Radius.MD),
    borderAlpha = 0.3f,
    isRunning = isRunning,
    modifier = modifier,
    defaultExpanded = defaultExpanded,
    header = header,
    content = content
)

@Composable
private fun ToolsGroupRow(
    group: ChatListItem.ToolsGroup,
    onCopy: (ChatMessage) -> Unit,
    onReExecute: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageClick: (String) -> Unit
) {
    CollapsiblePanel(
        accent = ToolColor(),
        isRunning = group.toolResultCount < group.toolCallCount,
        header = {
            Icon(
                Icons.Default.Build,
                contentDescription = null,
                tint = ToolColor(),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                buildString {
                    append(net.xinkong.furagent.shared.i18n.Localization.t("ui.n_tool_calls", group.toolCallCount))
                    if (group.toolResultCount != group.toolCallCount) {
                        append(" · " + net.xinkong.furagent.shared.i18n.Localization.t("ui.n_results", group.toolResultCount))
                    }
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = TextPrimary()
            )
            if (group.durationMs > 0) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "· " + net.xinkong.furagent.shared.i18n.Localization.t("ui.elapsed_colon", formatDuration(group.durationMs)),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted()
                )
            }
        }
    ) {
        // 此前这里对每条消息直接渲染完整卡片（tool_call / tool_result 各一张大卡），
        // 工具返回会像气泡一样“抛”在聊天流里。改为与工作过程一致的配对紧凑渲染：
        // 一次调用一行，结果折成「输出 N 行」，点击才展开详情。
        WorkProcessItemList(
            items = group.items,
            onCopy = onCopy,
            onReExecute = onReExecute,
            onDelete = onDelete,
            onImageClick = onImageClick
        )
    }
}

