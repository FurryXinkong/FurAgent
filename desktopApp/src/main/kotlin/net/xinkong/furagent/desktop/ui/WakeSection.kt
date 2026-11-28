package net.xinkong.furagent.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopSessionStore
import net.xinkong.furagent.desktop.wake.WakeEngine
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.ui.Spacing
import net.xinkong.furagent.shared.wake.WakeSchedule
import net.xinkong.furagent.shared.wake.WakeStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主动唤醒面板（桌面端）。
 *
 * 设计原则：
 *  - JSON 是唯一事实来源：这里的每个控件都直接读写 WakeSchedule，改完立刻写盘并让引擎重载。
 *    同一份配置既能在这里点，也能让 AI 用 `wake` 工具改，还能直接编辑文件。
 *  - UI 一律走项目统一组件：GlassCard / GlassSwitchRow / GlassChip / GlassTextField /
 *    SectionLabel / HintText，语言一律走 Localization.t()，不在本文件里另起一套。
 *  - 层级配置按依赖关系显示：上层关掉后，下层那些不再生效的设置直接隐藏，不摆着误导人。
 */
@Composable
fun WakeSectionContent(currentSessionId: String = "", profiles: List<Pair<String, String>> = emptyList()) {
    val scope = rememberCoroutineScope()
    var ui by remember { mutableStateOf<WakeEngine.UiState?>(null) }
    var sessions by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var showSessionPicker by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            ui = withContext(Dispatchers.IO) { WakeEngine.uiState() }
            delay(2000)
        }
    }

    LaunchedEffect(showSessionPicker) {
        if (showSessionPicker) {
            sessions = withContext(Dispatchers.IO) {
                DesktopSessionStore.list().take(40).map { it.id to it.title }
            }
        }
    }

    fun commit(next: WakeSchedule) {
        scope.launch {
            withContext(Dispatchers.IO) { WakeEngine.save(next) }
            ui = withContext(Dispatchers.IO) { WakeEngine.uiState() }
        }
    }

    val st = ui ?: return
    val s = st.schedule
    fun t(key: String, vararg args: Any?): String = Localization.t(key, *args)

    ScrollableLazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Spacing.PAGE_H, vertical = Spacing.PAGE_V),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ===== 状态 =====
        item(key = "wake_status") {
            WakeCard(
                title = t("ui.wake.status"),
                subtitle = if (s.isAmbient()) t("ui.wake.status_ambient") else t("ui.wake.status_standby")
            ) {
                Text(
                    st.stateText,
                    fontSize = 13.sp,
                    color = if (s.isAmbient()) AccentColor() else TextSecondary(),
                    fontWeight = FontWeight.Medium
                )
                if (st.nextChangeAt > 0) {
                    Spacer(Modifier.height(4.dp))
                    HintText(t("ui.wake.next_change", clockText(st.nextChangeAt), leftText(st.nextChangeAt)))
                }
                if (st.lastSleepSeconds > 0) {
                    HintText(t("ui.wake.last_sleep", WakeSchedule.humanSeconds(st.lastSleepSeconds)))
                }
                HintText(t("ui.wake.spoken", st.speaksLastHour, st.speaksLastDay, s.budget.perHour, s.budget.perDay))
                if (st.lastEvent.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(st.lastEvent, fontSize = 11.sp, color = TextMuted(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { WakeEngine.wakeNow() }, enabled = s.isAmbient()) {
                        Text(t("ui.wake.wake_now"), fontSize = 11.sp)
                    }
                    TextButton(onClick = { WakeEngine.sleepNow() }, enabled = s.isAmbient()) {
                        Text(t("ui.wake.sleep_now"), fontSize = 11.sp)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    java.awt.Desktop.getDesktop()
                                        .open(WakeStore.fileOf(net.xinkong.furagent.desktop.data.DesktopPaths.dataDir()).parentFile)
                                }
                            }
                        }
                    }) { Text(t("ui.wake.open_config"), fontSize = 11.sp) }
                }
            }
        }

        // ===== 模式：这个总开关决定下面哪些分组有意义 =====
        item(key = "wake_mode") {
            WakeCard(title = t("ui.wake.mode_card")) {
                GlassSwitchRow(
                    title = t("ui.wake.enable"),
                    subtitle = t("ui.wake.enable_desc"),
                    checked = s.enabled
                ) { on -> commit(s.copy(enabled = on, mode = if (on) "ambient" else "active")) }
            }
        }

        // ===== 主对话 =====
        item(key = "wake_primary") {
            WakeCard(
                title = t("ui.wake.primary"),
                subtitle = t("ui.wake.primary_desc")
            ) {
                if (s.hasPrimary()) {
                    Text(
                        (st.primaryTitle.ifBlank { s.primarySessionId }) + "  ·  " + s.primarySessionId.take(8),
                        fontSize = 12.sp, color = TextPrimary(), fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Text(t("ui.wake.primary_unbound"), fontSize = 12.sp, color = ErrorColor())
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (currentSessionId.isNotBlank()) {
                        TextButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { WakeEngine.bindSession(currentSessionId) }
                                ui = withContext(Dispatchers.IO) { WakeEngine.uiState() }
                            }
                        }) { Text(t("ui.wake.primary_use_current"), fontSize = 11.sp) }
                    }
                    TextButton(onClick = { showSessionPicker = !showSessionPicker }) {
                        Text(t("ui.wake.primary_pick"), fontSize = 11.sp)
                    }
                    if (s.hasPrimary()) {
                        TextButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { WakeEngine.unbindSession() }
                                ui = withContext(Dispatchers.IO) { WakeEngine.uiState() }
                            }
                        }) { Text(t("ui.wake.primary_unbind"), fontSize = 11.sp, color = ErrorColor()) }
                    }
                }
                AnimatedVisibility(showSessionPicker) {
                    Column {
                        Spacer(Modifier.height(6.dp))
                        sessions.forEach { (id, title) ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        showSessionPicker = false
                                        scope.launch {
                                            withContext(Dispatchers.IO) { WakeEngine.bindSession(id) }
                                            ui = withContext(Dispatchers.IO) { WakeEngine.uiState() }
                                        }
                                    }
                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (id == s.primarySessionId) "✓ $title" else title,
                                    fontSize = 12.sp,
                                    color = if (id == s.primarySessionId) AccentColor() else TextPrimary(),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }

        // ===== 怎么发消息 =====
        item(key = "wake_voice") {
            WakeCard(
                title = t("ui.wake.delivery"),
                subtitle = t("ui.wake.delivery_desc")
            ) {
                NumberRow {
                    WakeNumber(t("ui.wake.burst"), s.rhythm.burst, t("ui.wake.unit_msg"), 1..5,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(rhythm = s.rhythm.copy(burst = it)))
                    }
                    WakeNumber(t("ui.wake.burst_gap"), s.rhythm.burstGapSeconds, t("ui.wake.unit_sec"), 0..60,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(rhythm = s.rhythm.copy(burstGapSeconds = it)))
                    }
                }
                Spacer(Modifier.height(8.dp))
                NumberRow {
                    WakeNumber(t("ui.wake.max_chars"), s.report.maxChars, t("ui.wake.unit_char"), 20..2000,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(report = s.report.copy(maxChars = it)))
                    }
                    WakeNumber(t("ui.wake.reply_delay"), s.rhythm.replyDelaySeconds, t("ui.wake.unit_sec"), 0..300,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(rhythm = s.rhythm.copy(replyDelaySeconds = it)))
                    }
                }
            }
        }

        // ===== 节奏：selfSchedule 打开后，睡眠区间全部由模型自己写 NEXT_WAKE 决定，隐藏 =====
        item(key = "wake_rhythm") {
            WakeCard(
                title = t("ui.wake.rhythm"),
                subtitle = t("ui.wake.rhythm_desc")
            ) {
                GlassSwitchRow(
                    title = t("ui.wake.self_schedule"),
                    subtitle = t("ui.wake.self_schedule_desc"),
                    checked = s.sleep.selfSchedule
                ) { on -> commit(s.copy(sleep = s.sleep.copy(selfSchedule = on))) }

                AnimatedVisibility(!s.sleep.selfSchedule) {
                    Column {
                        HintText(t("ui.wake.self_schedule_fallback"))
                        Spacer(Modifier.height(8.dp))
                        NumberRow {
                            WakeNumber(t("ui.wake.sleep_min"), s.sleep.minSeconds, t("ui.wake.unit_sec"), 5..86400,
                                hint = WakeSchedule.humanSeconds(s.sleep.minSeconds),
    modifier = Modifier.weight(1f)) {
                                commit(s.copy(sleep = s.sleep.copy(minSeconds = it)))
                            }
                            WakeNumber(t("ui.wake.sleep_max"), s.sleep.maxSeconds, t("ui.wake.unit_sec"), 5..172800,
                                hint = WakeSchedule.humanSeconds(s.sleep.maxSeconds),
    modifier = Modifier.weight(1f)) {
                                commit(s.copy(sleep = s.sleep.copy(maxSeconds = it)))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        // 睡眠时长始终按区间随机；偏好分布常驻展示。
                        AnimatedVisibility(true) {
                            Column {
                                Spacer(Modifier.height(4.dp))
                                ChipChoice(
                                    label = t("ui.wake.bias"),
                                    options = listOf(
                                        "uniform" to t("ui.wake.bias_uniform"),
                                        "short" to t("ui.wake.bias_short"),
                                        "long" to t("ui.wake.bias_long")
                                    ),
                                    selected = s.sleep.prefer
                                ) { p -> commit(s.copy(sleep = s.sleep.copy(prefer = p))) }
                            }
                        }
                    }
                }

                // 醒着多久后再睡，与 selfSchedule 无关，始终显示
                Spacer(Modifier.height(8.dp))
                NumberRow {
                    WakeNumber(t("ui.wake.awake_min"), s.awake.minSeconds, t("ui.wake.unit_sec"), 5..43200,
                        hint = WakeSchedule.humanSeconds(s.awake.minSeconds),
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(awake = s.awake.copy(minSeconds = it)))
                    }
                    WakeNumber(t("ui.wake.awake_max"), s.awake.maxSeconds, t("ui.wake.unit_sec"), 5..86400,
                        hint = WakeSchedule.humanSeconds(s.awake.maxSeconds),
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(awake = s.awake.copy(maxSeconds = it)))
                    }
                }
                Spacer(Modifier.height(8.dp))
                WakeNumber(t("ui.wake.cooldown"), s.awake.cooldownSeconds, t("ui.wake.unit_sec"), 0..86400,
                    hint = WakeSchedule.humanSeconds(s.awake.cooldownSeconds)) {
                    commit(s.copy(awake = s.awake.copy(cooldownSeconds = it)))
                }
            }
        }

        // ===== 静默规则 =====
        item(key = "wake_quiet") {
            WakeCard(title = t("ui.wake.quiet")) {
                GlassSwitchRow(
                    title = t("ui.wake.skip_typing"),
                    subtitle = t("ui.wake.skip_typing_desc"),
                    checked = s.guard.skipWhenTyping
                ) { on -> commit(s.copy(guard = s.guard.copy(skipWhenTyping = on))) }
                if (s.guard.skipWhenTyping) {
                    WakeNumber(
                        t("ui.wake.typing_sleep_seconds"), s.guard.typingSleepSeconds,
                        t("ui.wake.unit_sec"), 0..3600,
                        hint = if (s.guard.typingSleepSeconds == 0) t("ui.wake.typing_sleep_default")
                               else WakeSchedule.humanSeconds(s.guard.typingSleepSeconds)
                    ) { commit(s.copy(guard = s.guard.copy(typingSleepSeconds = it))) }
                }
                GlassSwitchRow(
                    title = t("ui.wake.skip_fullscreen"),
                    subtitle = t("ui.wake.skip_fullscreen_desc"),
                    checked = s.guard.skipWhenFullscreen
                ) { on -> commit(s.copy(guard = s.guard.copy(skipWhenFullscreen = on))) }
                Spacer(Modifier.height(12.dp))
                WakeWindows(t("ui.wake.active_hours"), s.windows) { commit(s.copy(windows = it)) }
                Spacer(Modifier.height(12.dp))
                WakeWindows(t("ui.wake.quiet_hours"), s.quietHours) { commit(s.copy(quietHours = it)) }
                Spacer(Modifier.height(12.dp))
                NumberRow {
                    WakeNumber(t("ui.wake.per_hour"), s.budget.perHour, t("ui.wake.unit_times"), 0..600,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(budget = s.budget.copy(perHour = it)))
                    }
                    WakeNumber(t("ui.wake.per_day"), s.budget.perDay, t("ui.wake.unit_times"), 0..2000,
    modifier = Modifier.weight(1f)) {
                        commit(s.copy(budget = s.budget.copy(perDay = it)))
                    }
                }
            }
        }

        // ===== 它能看到什么 =====
        item(key = "wake_signals") {
            WakeCard(
                title = t("ui.wake.signals"),
                subtitle = t("ui.wake.signals_desc")
            ) {
                GlassSwitchRow(title = t("ui.wake.sig_window"), checked = s.signals.window) { on ->
                    commit(s.copy(signals = s.signals.copy(window = on)))
                }
                GlassSwitchRow(
                    title = t("ui.wake.sig_idle"),
                    subtitle = t("ui.wake.sig_idle_desc"),
                    checked = s.signals.idle
                ) { on -> commit(s.copy(signals = s.signals.copy(idle = on))) }
                GlassSwitchRow(
                    title = t("ui.wake.sig_screen"),
                    subtitle = t("ui.wake.sig_screen_desc"),
                    checked = s.signals.screenText
                ) { on -> commit(s.copy(signals = s.signals.copy(screenText = on))) }
                // 窗口标题不读时，窗口黑名单无从匹配，隐藏
                AnimatedVisibility(s.signals.window) {
                    Column {
                        Spacer(Modifier.height(12.dp))
                        HintText(t("ui.wake.blocklist"))
                        Spacer(Modifier.height(5.dp))
                        GlassTextField(
                            value = s.signals.windowBlocklist.joinToString(", "),
                            onValueChange = { raw ->
                                commit(s.copy(signals = s.signals.copy(windowBlocklist = splitList(raw))))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "1Password, KeePass",
                            singleLine = true
                        )
                    }
                }
            }
        }

        // ===== 睡觉与记忆 =====
        item(key = "wake_memory") {
            WakeCard(title = t("ui.wake.memory")) {
                GlassSwitchRow(
                    title = t("ui.wake.follow_idle"),
                    checked = s.sleep.followUserIdle
                ) { on -> commit(s.copy(sleep = s.sleep.copy(followUserIdle = on))) }
                AnimatedVisibility(s.sleep.followUserIdle) {
                    Column {
                        Spacer(Modifier.height(8.dp))
                        NumberRow {
                            WakeNumber(t("ui.wake.idle_threshold"), s.sleep.idleSeconds, t("ui.wake.unit_sec"), 5..172800,
                                hint = WakeSchedule.humanSeconds(s.sleep.idleSeconds),
    modifier = Modifier.weight(1f)) {
                                commit(s.copy(sleep = s.sleep.copy(idleSeconds = it)))
                            }
                            WakeNumber(t("ui.wake.wake_after_return"), s.sleep.wakeAfterReturnSeconds, t("ui.wake.unit_sec"), 0..86400,
                                hint = WakeSchedule.humanSeconds(s.sleep.wakeAfterReturnSeconds),
    modifier = Modifier.weight(1f)) {
                                commit(s.copy(sleep = s.sleep.copy(wakeAfterReturnSeconds = it)))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                GlassSwitchRow(
                    title = t("ui.wake.wake_on_message"),
                    subtitle = t("ui.wake.recommended"),
                    checked = s.sleep.wakeOnMessage
                ) { on -> commit(s.copy(sleep = s.sleep.copy(wakeOnMessage = on))) }
                Spacer(Modifier.height(8.dp))
                WakeNumber(t("ui.wake.avoid_repeat"), s.memory.avoidRepeatHours, t("ui.wake.unit_hour"), 1..720) {
                    commit(s.copy(memory = s.memory.copy(avoidRepeatHours = it)))
                }
            }
        }

        // ===== 输出与模型 =====
        item(key = "wake_output") {
            WakeCard(title = t("ui.wake.output")) {
                GlassSwitchRow(
                    title = t("ui.wake.tts"),
                    checked = s.report.tts
                ) { on -> commit(s.copy(report = s.report.copy(tts = on))) }
            }
        }
    }
}

// ===== 统一组件封装：所有小件只做「布局编排」，样式一律来自 Glass.kt / DesignTokens =====

@Composable
private fun WakeCard(
    title: String,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    GlassCard(padding = PaddingValues(Spacing.CARD_PADDING)) {
        Column(Modifier.fillMaxWidth()) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = TextPrimary())
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                HintText(subtitle)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/** 一行两个数字输入：等宽分配，窄窗口不溢出。 */
@Composable
private fun NumberRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun WakeNumber(
    label: String,
    value: Int,
    suffix: String = "",
    range: IntRange,
    hint: String? = null,
    modifier: Modifier = Modifier,
    onChange: (Int) -> Unit
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Column(modifier) {
        HintText(label)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlassTextField(
                value = text,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(6)
                    text = digits
                    digits.toIntOrNull()?.let { if (it in range) onChange(it) }
                },
                modifier = Modifier.widthIn(min = 68.dp, max = 140.dp),
                singleLine = true
            )
            if (suffix.isNotBlank()) {
                Spacer(Modifier.width(5.dp))
                Text(suffix, fontSize = 10.sp, color = TextMuted())
            }
        }
        if (!hint.isNullOrBlank()) HintText(hint)
    }
}

/** 单选 chip 组：用项目统一的 GlassChip，不自己画圆角方块。 */
@Composable
private fun ChipChoice(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        HintText(label)
        Spacer(Modifier.height(5.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        ) {
            options.forEach { (value, text) ->
                GlassChip(text = text, selected = value == selected) { onSelect(value) }
            }
        }
    }
}

@Composable
private fun WakeWindows(
    label: String,
    windows: List<WakeSchedule.QuietWindow>,
    onChange: (List<WakeSchedule.QuietWindow>) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 12.sp, color = TextPrimary())
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onChange(windows + WakeSchedule.QuietWindow("09:00", "18:00")) }) {
            Text(Localization.t("ui.wake.add"), fontSize = 11.sp)
        }
    }
    if (windows.isEmpty()) {
        HintText(Localization.t("common.not_set"))
        return
    }
    windows.forEachIndexed { index, w ->
        Row(
            Modifier.fillMaxWidth().padding(vertical = 3.dp).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TimeField(w.from) { v ->
                onChange(windows.toMutableList().also { it[index] = it[index].copy(from = v) })
            }
            Text(" — ", fontSize = 11.sp, color = TextMuted())
            TimeField(w.to) { v ->
                onChange(windows.toMutableList().also { it[index] = it[index].copy(to = v) })
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                onChange(windows.toMutableList().also { it.removeAt(index) })
            }) {
                Text(Localization.t("ui.wake.remove"), fontSize = 11.sp, color = ErrorColor())
            }
        }
    }
}

@Composable
private fun TimeField(value: String, onCommit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    GlassTextField(
        value = text,
        onValueChange = { raw ->
            text = raw.take(5)
            if (Regex("^\\d{1,2}:\\d{2}$").matches(text)) onCommit(text)
        },
        modifier = Modifier.width(72.dp),
        placeholder = "HH:MM",
        singleLine = true
    )
}

private fun splitList(raw: String): List<String> =
    raw.split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }

private fun clockText(ms: Long): String =
    net.xinkong.furagent.shared.util.DateFormats.formatTime(ms)

private fun leftText(ms: Long): String {
    val seconds = ((ms - System.currentTimeMillis()) / 1000L).coerceAtLeast(0)
    return WakeSchedule.humanSeconds(seconds.toInt())
}
