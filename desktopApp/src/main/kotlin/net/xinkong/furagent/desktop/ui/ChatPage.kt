@file:OptIn(
    ExperimentalFoundationApi::class
)

package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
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
import androidx.compose.ui.graphics.graphicsLayer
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
import net.xinkong.furagent.desktop.data.DesktopMessage
import net.xinkong.furagent.desktop.system.DesktopSpeechHelper
import net.xinkong.furagent.desktop.ui.theme.Radius
import net.xinkong.furagent.desktop.ui.theme.Shadow
import net.xinkong.furagent.shared.ThinkingLevel
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.TaskProgressBanner
import net.xinkong.furagent.shared.util.*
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
    messages: List<DesktopMessage>,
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
    onInputChange: (String) -> Unit,
    onSend: (List<PendingAttachment>) -> Unit,
    onStop: () -> Unit,
    onQueue: (List<PendingAttachment>) -> Unit = {},
    queuedCount: Int = 0,
    /** 生成中已入队、即时显示但尚未被回复的用户消息（不写历史，仅展示） */
    pendingUserMessages: List<String> = emptyList(),
    onOpenSettings: () -> Unit,
    onOpenHistory: () -> Unit = {},
    onCopyMessage: (DesktopMessage) -> Unit = {},
    onRegenerateMessage: (DesktopMessage) -> Unit = {},
    onEditAndRegenerate: (DesktopMessage) -> Unit = {},
    onReExecuteTool: (DesktopMessage) -> Unit = {},
    onDeleteMessage: (DesktopMessage) -> Unit = {},
    onRetryError: (() -> Unit)? = null
) {
    var attachments by remember { mutableStateOf<List<PendingAttachment>>(emptyList()) }
    var bottomReservedPx by remember { mutableIntStateOf(140) }
    var viewingImage by remember { mutableStateOf<String?>(null) }
    // 子代理只读 子会话（sub_ 开头）是 AI 派发的任务上下文，用户只能看不能发
    val isSubSession = sessionId?.startsWith("sub_") == true

    val speechState by DesktopSpeechHelper.state.collectAsState()

    DisposableEffect(Unit) {
        ChatFocusTracker.chatPageVisible = true
        onDispose { ChatFocusTracker.chatPageVisible = false }
    }

    Box(Modifier.fillMaxSize()) {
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
            onReExecuteTool = onReExecuteTool,
            onDeleteMessage = onDeleteMessage,
            onImageClick = { viewingImage = it },
            bottomReservedPx = bottomReservedPx,
            scrollToMessageId = scrollToMessageId,
            onScrollToMessageHandled = onScrollToMessageHandled,
            onRetryError = onRetryError,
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
                        // TokenStatusBar 已移除：输入框工具行的 ContextUsageChip 显示的是
                        // 准确用量，这里再放一条预估开销（0 轮 · ~0 tok）纯属重复且误导。
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = speechState.speaking || speechState.error != null,
            enter = fadeIn(tween(180)) + slideInVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                initialOffsetY = { -it }
            ),
            exit = fadeOut(tween(140)) + slideOutVertically(
                animationSpec = tween(200, easing = FastOutSlowInEasing),
                targetOffsetY = { -it }
            ),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 32.dp, vertical = 8.dp)
        ) {
            SpeechProgressBar(
                state = speechState,
                onStop = { DesktopSpeechHelper.stop() },
                onClearError = { DesktopSpeechHelper.clearError() }
            )
        }
    }

    viewingImage?.let { path ->
        ImageViewerDialog(path = path, onDismiss = { viewingImage = null })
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
                                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.close"),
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
    messages: List<DesktopMessage>,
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
    onCopyMessage: (DesktopMessage) -> Unit,
    onRegenerateMessage: (DesktopMessage) -> Unit,
    onEditAndRegenerate: (DesktopMessage) -> Unit,
    onReExecuteTool: (DesktopMessage) -> Unit,
    onDeleteMessage: (DesktopMessage) -> Unit,
    onImageClick: (String) -> Unit,
    bottomReservedPx: Int,
    scrollToMessageId: String?,
    onScrollToMessageHandled: () -> Unit,
    onRetryError: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    key(sessionId) {
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val density = LocalDensity.current

        val bottomPadding = with(density) { (bottomReservedPx + 16).toDp() }

        val chatItems = remember(messages) { buildChatItems(messages) }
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
                pendingUserMessages.size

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
        var programmaticScroll by remember { mutableStateOf(false) }

        // 检测用户主动上滑：滚动进行中且还能往下滚 → 用户上滑了
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
                .collect { (scrolling, canForward) ->
                    if (programmaticScroll) return@collect
                    if (scrolling && canForward) {
                        // 正在滚动且还能往下滚 → 用户主动上滑，锁定不自动滚
                        userScrolledUp = true
                    } else if (!canForward) {
                        // 已经到底 → 解锁
                        userScrolledUp = false
                    }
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
                    programmaticScroll = true
                    try { jumpToBottom() } finally { programmaticScroll = false }
                }
            } else {
                lastItemCount = chatItems.size
            }
        }

        // 流式/思考内容变化时自动滚动（snapshotFlow 替代 LaunchedEffect 频繁 key 重启）
        LaunchedEffect(Unit) {
            snapshotFlow { totalCount to streamingText.length }
                .collect { (count, _) ->
                    val last = messages.lastOrNull()
                    val shouldFollow = !userScrolledUp || last?.role == "user"
                    if (shouldFollow && count > 0) {
                        programmaticScroll = true
                        try {
                            listState.scrollToItem(count - 1)
                            listState.scrollBy(100_000f)
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                        } finally {
                            programmaticScroll = false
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
                    onOpenHistory = onOpenHistory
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
                            net.xinkong.furagent.shared.util.SubSessionInfo.collectFromTexts(
                                messages.filter { it.type == "tool_result" }.map { it.content }
                            )
                        }
                        val progress by net.xinkong.furagent.desktop.tools.DesktopTools.SubSessionProgress.state.collectAsState()
                        val members = teamSubs.map { sub ->
                            val agent = progress.agents.firstOrNull { it.id == sub.id }
                            val lastResult = progress.results[sub.id]
                            val running = progress.running && agent != null
                            net.xinkong.furagent.shared.ui.TeamMember(
                                id = sub.id,
                                name = sub.title,
                                detail = if (running) {
                                    (agent.snippet.ifBlank { agent.phase })
                                } else {
                                    (lastResult?.summary ?: sub.summary).take(60)
                                },
                                status = when {
                                    running -> net.xinkong.furagent.shared.ui.MemberStatus.RUNNING
                                    lastResult?.status == "failed" ->
                                        net.xinkong.furagent.shared.ui.MemberStatus.FAILED
                                    else -> net.xinkong.furagent.shared.ui.MemberStatus.DONE
                                }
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
                            fadeInSpec = tween(220, easing = FastOutSlowInEasing),
                            placementSpec = tween(260, easing = FastOutSlowInEasing),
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
                                        onReExecute = onReExecuteTool,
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
                        ModifiedFilesCard(modifiedFiles)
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
                                enter = fadeIn(tween(180)) +
                                        slideInVertically(
                                            animationSpec = tween(220, easing = FastOutSlowInEasing),
                                            initialOffsetY = { it / 4 }
                                        ),
                                exit = fadeOut(tween(140))
                            ) {
                                ThinkingBubble(thinking)
                            }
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
                                DesktopMessage(role = "assistant", content = streamingText, type = "text"),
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
                                DesktopMessage(role = "user", content = pending, type = "text"),
                                onImageClick = onImageClick
                            )
                        }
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
                enter = fadeIn(tween(180)) +
                        slideInVertically(
                            animationSpec = tween(240, easing = FastOutSlowInEasing),
                            initialOffsetY = { it / 2 }
                        ) +
                        expandVertically(tween(240)),
                exit = fadeOut(tween(140)) +
                        shrinkVertically(tween(180)) +
                        slideOutVertically(
                            animationSpec = tween(200, easing = FastOutSlowInEasing),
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
    /** 默认展开，且任务结束不自动收起（工作过程用；工具组保持默认折叠）。 */
    defaultExpanded: Boolean = false,
    header: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    var expanded by remember { mutableStateOf(isRunning || defaultExpanded) }
    var userToggled by remember { mutableStateOf(false) }
    LaunchedEffect(isRunning) {
        if (!isRunning && !userToggled && !defaultExpanded) expanded = false
    }

    Column(modifier.fillMaxWidth()) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.MD),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.3f)),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.MD))
                .clickable {
                    expanded = !expanded
                    userToggled = true
                }
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                header()
                Spacer(Modifier.weight(1f))
                // 运行中的动态提示，让新手一眼看出「还在执行」而不是卡住
                if (isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = accent
                    )
                    Spacer(Modifier.width(8.dp))
                }
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 180f else 0f,
                    animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                    label = "collapsibleArrow"
                )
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

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top
            ) + fadeIn(tween(180)),
            exit = shrinkVertically(
                animationSpec = tween(200, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top
            ) + fadeOut(tween(140))
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                content()
            }
        }
    }
}

@Composable
private fun ToolsGroupRow(
    group: ChatListItem.ToolsGroup,
    onCopy: (DesktopMessage) -> Unit,
    onReExecute: (DesktopMessage) -> Unit,
    onDelete: (DesktopMessage) -> Unit,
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

