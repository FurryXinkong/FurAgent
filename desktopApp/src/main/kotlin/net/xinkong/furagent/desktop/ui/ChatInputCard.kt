package net.xinkong.furagent.desktop.ui
import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.ui.CompactDropdownMenu
import net.xinkong.furagent.shared.ui.CompactDropdownMenuItem

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.desktop.system.NativeFilePicker
import net.xinkong.furagent.desktop.system.VoiceRecorder
import net.xinkong.furagent.shared.media.CloudMediaClient
import net.xinkong.furagent.shared.media.CloudMediaConfigStore
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.Shadow
import net.xinkong.furagent.shared.ContextUsageStore
import net.xinkong.furagent.shared.ThinkingLevel
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.ContextUsageChip
import net.xinkong.furagent.shared.ui.ContextUsagePanelContent
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File

/**
 * 聊天输入卡片（从 ChatPage.kt 拆分）。
 *
 * 包含 ChatInputCard / ChipSurface / ThinkingToggleChip / ModelQuickSelector / AttachmentThumb。
 */

@Composable
fun ChatInputCard(
    inputText: String,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    isLoading: Boolean,
    onQueue: () -> Unit = {},
    queuedCount: Int = 0,
    enabled: Boolean,
    readOnlyHint: String? = null,
    attachments: List<PendingAttachment>,
    onAttachmentsChange: (List<PendingAttachment>) -> Unit,
    onImageClick: (String) -> Unit,
    modelName: String,
    thinkingLevel: ThinkingLevel,
    supportsThinking: Boolean,
    chatProfiles: List<Pair<String, String>>,
    currentProfileId: String,
    onThinkingLevelChange: (ThinkingLevel) -> Unit,
    onSelectProfile: (String) -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var ctxPanelOpen by remember { mutableStateOf(false) }
    // 压缩比例必须走 Compose state：DesktopSettingsHolder 是普通 @Volatile 变量，
    // 只写它不会触发重组，滑块要等别的状态（如预算）变化才刷新。
    var compactRatio by remember { mutableStateOf(DesktopSettingsHolder.current.compactRatioPercent) }
    val ctxUsage by ContextUsageStore.state.collectAsState()
    var lastError by remember { mutableStateOf<String?>(null) }

    var fieldValue by remember {
        mutableStateOf(
            TextFieldValue(inputText, TextRange(inputText.length))
        )
    }
    LaunchedEffect(inputText) {
        // Guard: don't overwrite while IME composition is active,
        // which would forcibly end the composition (pinyin flattened to plain text).
        if (fieldValue.text != inputText && fieldValue.composition == null) {
            fieldValue = TextFieldValue(inputText, TextRange(inputText.length))
        }
    }

    val currentAttachments by rememberUpdatedState(attachments)
    val currentOnAttachmentsChange by rememberUpdatedState(onAttachmentsChange)

    // 文件拖拽：窗口层收到的文件走与 Ctrl+V 相同的 PendingAttachment 流水线。
    LaunchedEffect(Unit) {
        FileDropBus.files.collect { files ->
            val added = files.map { f ->
                val ext = f.extension.lowercase()
                PendingAttachment(f.absolutePath, f.name, ext in IMAGE_EXTS)
            }
            if (added.isNotEmpty()) {
                currentOnAttachmentsChange(currentAttachments + added)
                net.xinkong.furagent.desktop.system.DesktopLogger.info("INPUT", "拖入 ${added.size} 个文件")
            }
        }
    }

    DisposableEffect(Unit) {
        val dispatcher = object : java.awt.KeyEventDispatcher {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                // 耗时探针：这个 dispatcher 挂在 AWT 全局，每次按键都在 EDT 上跑。
                // 用户反馈「打字时整个 JVM 卡死」，如果单次 dispatch 耗时异常，
                // 说明卡在按键路径上（剪贴板/IME/EDT 阻塞），记日志便于定位。
                val t0 = System.nanoTime()
                try {
                    return dispatchKeyEventInner(e)
                } finally {
                    val costMs = (System.nanoTime() - t0) / 1_000_000
                    if (costMs >= 200) {
                        net.xinkong.furagent.desktop.system.DesktopLogger.warn(
                            "INPUT",
                            "按键处理耗时 ${costMs}ms（key=${e.keyCode} id=${e.id}）"
                        )
                    }
                }
            }

            private fun dispatchKeyEventInner(e: KeyEvent): Boolean {
                if (!ChatFocusTracker.chatPageVisible) return false
                // 编辑已发送消息时，行内编辑框优先接收图片，图不会掉进底部主输入框。
                val inlinePaste = net.xinkong.furagent.shared.ui.InlineEditorPasteTarget.focused
                if (e.id == KeyEvent.KEY_PRESSED &&
                    e.keyCode == KeyEvent.VK_V &&
                    (e.modifiersEx and InputEvent.CTRL_DOWN_MASK) != 0
                ) {
                    // 先查文件列表：文件管理器里 Ctrl+C 一个文件（APK/PDF/任意类型）后粘贴。
                    // 之前只读 imageFlavor，导致复制的文件完全读不到。
                    val files = SafeClipboard.getFiles()
                    if (files.isNotEmpty()) {
                        try {
                            val added = files.mapNotNull { path ->
                                val f = File(path)
                                if (!f.exists()) return@mapNotNull null
                                val ext = f.extension.lowercase()
                                PendingAttachment(f.absolutePath, f.name, ext in IMAGE_EXTS)
                            }
                            if (added.isEmpty()) return false
                            if (inlinePaste != null) {
                                added.filter { it.isImage }.forEach { inlinePaste(it.path) }
                                return true
                            }
                            currentOnAttachmentsChange(currentAttachments + added)
                            return true
                        } catch (ex: Exception) {
                            lastError = "粘贴文件失败：${ex.message}"
                            return false
                        }
                    }
                    // 再查图片（截图/画图复制的图片）
                    val img = SafeClipboard.getImage() ?: return false
                    try {
                        val w = img.getWidth(null)
                        val h = img.getHeight(null)
                        if (w <= 0 || h <= 0) return false
                        val tmp = File.createTempFile("paste_", ".png")
                        val buffered = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                        val g = buffered.createGraphics()
                        g.drawImage(img, 0, 0, null)
                        g.dispose()
                        javax.imageio.ImageIO.write(buffered, "png", tmp)
                        if (inlinePaste != null) {
                            inlinePaste(tmp.absolutePath)
                        } else {
                            currentOnAttachmentsChange(
                                currentAttachments + PendingAttachment(tmp.absolutePath, tmp.name, true)
                            )
                        }
                        return true
                    } catch (ex: Exception) {
                        lastError = "粘贴失败：${ex.message}"
                        return false
                    }
                }
                return false
            }
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher)
        onDispose {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher)
        }
    }

    fun pickImages() {
        val files = NativeFilePicker.pickFiles(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_image"),
            extensions = listOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        )
        if (files.isEmpty()) return
        onAttachmentsChange(attachments + files.map {
            PendingAttachment(path = it.absolutePath, name = it.name, isImage = true)
        })
    }

    fun pickFiles() {
        val files = NativeFilePicker.pickFiles(title = net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_file"))
        if (files.isEmpty()) return
        onAttachmentsChange(attachments + files.map {
            val ext = it.extension.lowercase()
            PendingAttachment(path = it.absolutePath, name = it.name, isImage = ext in IMAGE_EXTS)
        })
    }

    val shadowColor = glassShadowColor()
    Box(
        Modifier
            .fillMaxWidth()
            .shadow(
                elevation = Shadow.XL,
                shape = RoundedCornerShape(Radius.LG),
                clip = false,
                ambientColor = shadowColor,
                spotColor = shadowColor
            )
    ) {
        Surface(
            color = CardColor(),
            shape = RoundedCornerShape(Radius.LG),
            border = BorderStroke(
                1.dp,
                if (focused) AccentColor().copy(alpha = 0.65f)
                else BorderColor()
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {

                AnimatedVisibility(
                    visible = attachments.isNotEmpty(),
                    enter = fadeIn(furSpec(Motion.NORMAL_MS)) +
                            expandVertically(
                                animationSpec = furSpec(Motion.NORMAL_MS),
                                expandFrom = Alignment.Top
                            ),
                    exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                            shrinkVertically(
                                animationSpec = furSpec(Motion.NORMAL_MS),
                                shrinkTowards = Alignment.Top
                            )
                ) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        attachments.forEach { att ->
                            AnimatedVisibility(
                                visible = true,
                                enter = fadeIn(furSpec(Motion.QUICK_MS)) +
                                        expandVertically(furSpec(Motion.NORMAL_MS)) +
                                        expandHorizontally(furSpec(Motion.NORMAL_MS)),
                                exit = fadeOut(furSpec(Motion.QUICK_MS)) +
                                        shrinkVertically(furSpec(Motion.QUICK_MS)) +
                                        shrinkHorizontally(furSpec(Motion.QUICK_MS))
                            ) {
                                AttachmentThumb(
                                    att = att,
                                    onClick = { if (att.isImage) onImageClick(att.path) },
                                    onRemove = { onAttachmentsChange(attachments - att) }
                                )
                            }
                        }
                    }
                }

                BasicTextField(
                    value = fieldValue,
                    onValueChange = { newValue ->
                        fieldValue = newValue
                        if (enabled) onInputChange(newValue.text)
                    },
                    enabled = enabled,
                    textStyle = TextStyle(color = TextPrimary(), fontSize = 15.sp, lineHeight = 24.sp),
                    cursorBrush = SolidColor(AccentColor()),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp, max = 200.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            event.type == KeyEventType.KeyDown && event.key == Key.Enter && if (event.isShiftPressed) {
                                false
                            } else {
                                if (isLoading) {
                                    if (fieldValue.text.isNotBlank() || attachments.isNotEmpty()) onQueue()
                                } else if (fieldValue.text.isNotBlank() || attachments.isNotEmpty()) {
                                    onSend()
                                }
                                true
                            }
                        },
                    maxLines = 10,
                    decorationBox = { inner ->
                        Box {
                            if (fieldValue.text.isEmpty()) {
                                Text(
                                    if (enabled) net.xinkong.furagent.shared.i18n.Localization.t("input.placeholder_desktop")
                                    else readOnlyHint ?: net.xinkong.furagent.shared.i18n.Localization.t("input.no_key"),
                                    fontSize = 15.sp, color = TextMuted()
                                )
                            }
                            inner()
                        }
                    }
                )

                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 模型胶囊：点开弹面板（模型选择 + 推理强度滑块）
                    ModelSettingsButton(
                        modelName = modelName,
                        profiles = chatProfiles,
                        currentProfileId = currentProfileId,
                        onSelectProfile = onSelectProfile,
                        thinkingLevel = thinkingLevel,
                        supportsThinking = supportsThinking,
                        onThinkingLevelChange = onThinkingLevelChange
                    )

                    Spacer(Modifier.weight(1f))

                    // 上下文用量：放在添加附件按钮左边。
                    ContextUsageChip(
                        ratio = ctxUsage.ratio,
                        compactRatio = net.xinkong.furagent.shared.CompactionPolicy.normalize(compactRatio),
                        expanded = ctxPanelOpen,
                        onToggle = { ctxPanelOpen = !ctxPanelOpen },
                        onDismiss = { ctxPanelOpen = false },
                        panel = {
                            ContextUsagePanelContent(
                                usage = ctxUsage,
                                budgetK = ctxUsage.budgetK,
                                onBudgetChange = { k ->
                                    val s = DesktopSettingsHolder.current.copy(contextTokenBudgetK = k)
                                    DesktopSettingsHolder.current = s
                                    s.save()
                                    // 用 setBudgetK 记住用户设定：Agent 每轮 report 用旧
                                    // settings 快照的 budgetK，会覆盖这里直接 report 的值。
                                    ContextUsageStore.setBudgetK(k)
                                },
                                compactRatioPercent = compactRatio,
                                onCompactRatioChange = { p ->
                                    compactRatio = p
                                    val s = DesktopSettingsHolder.current.copy(compactRatioPercent = p)
                                    DesktopSettingsHolder.current = s
                                    s.save()
                                },
                                onCompactNow = {
                                    // 当场压缩：面板内显示 loading，完成后摘要条常驻聊天区。
                                    // 不再弹 3 秒就消失、什么也没干的 Toast。
                                    ContextUsageStore.startCompact()
                                },
                                onDismiss = { ctxPanelOpen = false }
                            )
                        }
                    )
                    Spacer(Modifier.width(8.dp))

                    Box {
                        HoverTip(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_attachment")) {
                            IconActionButton(
                                Icons.Default.Add,
                                onClick = { menuOpen = true },
                                contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.more"),
                                tint = TextSecondary()
                            )
                        }
                        CompactDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            containerColor = CardColor()
                        ) {
                            CompactDropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.Image, null, tint = TextSecondary(), modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(10.dp))
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_image"), fontSize = 13.sp, color = TextPrimary())
                                    }
                                },
                                onClick = { menuOpen = false; pickImages() }
                            )
                            CompactDropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null, tint = TextSecondary(), modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(10.dp))
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.choose_file"), fontSize = 13.sp, color = TextPrimary())
                                    }
                                },
                                onClick = { menuOpen = false; pickFiles() }
                            )
                        }
                    }

                    // 语音输入：点一下开始录音，再点一下转文字（走云端 ASR，复用 cloud_media 配置）。
                    var recognizing by remember { mutableStateOf(false) }
                    val voiceScope = rememberCoroutineScope()
                    HoverTip(net.xinkong.furagent.shared.i18n.Localization.t("ui.voice_input")) {
                        IconActionButton(
                            if (recognizing) Icons.Default.Stop else Icons.Default.Mic,
                            onClick = {
                                if (recognizing) {
                                    recognizing = false
                                    voiceScope.launch(Dispatchers.IO) {
                                        val wav = VoiceRecorder.stop()
                                        if (wav == null || wav.length() == 0L) {
                                            ToastBus.warn(net.xinkong.furagent.shared.i18n.Localization.t("voice.no_speech"))
                                            return@launch
                                        }
                                        val cfg = CloudMediaConfigStore.load(DesktopPaths.dataDir())
                                        val r = try {
                                            CloudMediaClient.asr(cfg, wav)
                                        } finally {
                                            wav.delete()
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (r.ok && r.text.isNotBlank()) {
                                                val merged = listOf(fieldValue.text, r.text).filter { it.isNotBlank() }.joinToString(" ")
                                                fieldValue = TextFieldValue(merged)
                                                onInputChange(merged)
                                            } else {
                                                ToastBus.error(r.message)
                                            }
                                        }
                                    }
                                } else {
                                    if (VoiceRecorder.start()) recognizing = true
                                    else ToastBus.error(net.xinkong.furagent.shared.i18n.Localization.t("voice.recognition_unavailable"))
                                }
                            },
                            contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.voice_input"),
                            tint = if (recognizing) ErrorColor() else TextSecondary()
                        )
                    }
                    Spacer(Modifier.width(4.dp))

                    if (isLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (queuedCount > 0) {
                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.queue_p_p1", queuedCount), fontSize = 11.sp, color = AccentColor())
                                Spacer(Modifier.width(6.dp))
                            }
                            val canQueue = fieldValue.text.isNotBlank() || attachments.isNotEmpty()
                            if (canQueue) {
                                Box(
                                    Modifier.size(36.dp).clip(CircleShape).background(AccentColor())
                                        .clickable {
                                            onQueue()
                                            onInputChange("")
                                            fieldValue = TextFieldValue("")
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.Send, net.xinkong.furagent.shared.i18n.Localization.t("ui.add_to_queue"), tint = OnAccent(), modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            Box(
                                Modifier.size(36.dp).clip(CircleShape).background(ErrorColor())
                                    .clickable(onClick = onStop),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Stop, net.xinkong.furagent.shared.i18n.Localization.t("ui.stop"), tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                    } else {
                        val canSend = (fieldValue.text.isNotBlank() || attachments.isNotEmpty()) && enabled
                        // 渐变淡入：从「不可发」到「可发」时不会硬切
                        val sendGradAlpha by androidx.compose.animation.core.animateFloatAsState(
                            targetValue = if (canSend) 1f else 0f,
                            animationSpec = furSpec(Motion.NORMAL_MS),
                            label = "sendButtonGradient"
                        )
                        Box(
                            Modifier.size(36.dp).clip(CircleShape)
                                .background(SolidColor(CardStrongColor()))
                                .background(FluidGradient.diagonal(alpha = sendGradAlpha))
                                .clickable(enabled = canSend) { onSend() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send, net.xinkong.furagent.shared.i18n.Localization.t("ui.send"),
                                tint = if (canSend) OnAccent() else TextMuted(),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                lastError?.let { msg ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(msg, fontSize = 11.sp, color = ErrorColor(), modifier = Modifier.weight(1f))
                        Text("×", fontSize = 14.sp, color = TextSecondary(),
                            modifier = Modifier.clickable { lastError = null })
                    }
                }

            }
        }
    }
}

// ── 输入区小控件 ────────────────────────────────────────

@Composable
private fun ChipSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    accent: Color = AccentColor(),
    content: @Composable RowScope.() -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Surface(
        color = when {
            active -> AccentSoft()
            hovered -> CardHoverColor()
            else -> Color.Transparent
        },
        shape = RoundedCornerShape(Radius.SM),
        border = BorderStroke(
            1.dp,
            when {
                active -> accent.copy(alpha = 0.45f)
                hovered -> BorderColor()
                else -> BorderSubtle()
            }
        ),
        modifier = modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

// ── 附件缩略图 ──────────────────────────────────────────

@Composable
private fun AttachmentThumb(
    att: PendingAttachment,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    Box(
        Modifier
            .size(64.dp)
            .clip(RoundedCornerShape(Radius.SM))
            .background(CardStrongColor())
            .border(1.dp, BorderColor(), RoundedCornerShape(Radius.SM))
    ) {
        if (att.isImage) {
            val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, att.path) {
                value = withContext(Dispatchers.IO) {
                    try {
                        val img = javax.imageio.ImageIO.read(File(att.path))
                            ?: return@withContext null
                        val maxDim = 128
                        val scale = minOf(
                            maxDim.toFloat() / img.width,
                            maxDim.toFloat() / img.height,
                            1f
                        )
                        val w = (img.width * scale).toInt().coerceAtLeast(1)
                        val h = (img.height * scale).toInt().coerceAtLeast(1)
                        val buffered = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB)
                        val g = buffered.createGraphics()
                        g.drawImage(img, 0, 0, w, h, null)
                        g.dispose()
                        buffered.toComposeImageBitmap()
                    } catch (_: Exception) { null }
                }
            }
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = att.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clickable(onClick = onClick)
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Image, null, tint = TextMuted(), modifier = Modifier.size(22.dp))
                }
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null, tint = TextSecondary(), modifier = Modifier.size(22.dp))
                    Spacer(Modifier.height(2.dp))
                    Text(att.name.take(6), fontSize = 8.sp, color = TextMuted(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(2.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Close, net.xinkong.furagent.shared.i18n.Localization.t("ui.remove"), tint = Color.White, modifier = Modifier.size(12.dp))
        }
    }
}