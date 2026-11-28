package net.xinkong.furagent.ui.pages
import net.xinkong.furagent.ui.OutlinedButton

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.data.SessionStore
import net.xinkong.furagent.service.TaskExecutionService
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.wake.WakeSchedule
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.ApplyBackgroundBlur
import net.xinkong.furagent.ui.GlassSheen
import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.PocoPageTopBar
import net.xinkong.furagent.ui.PocoSwitchRow
import net.xinkong.furagent.ui.SegmentedChoiceRow
import net.xinkong.furagent.ui.WakeNumber
import net.xinkong.furagent.ui.WakePanel
import net.xinkong.furagent.ui.WakeText
import net.xinkong.furagent.ui.WakeWindows
import net.xinkong.furagent.ui.splitWakeList
import net.xinkong.furagent.wake.AndroidWake
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 3 秒轮询的状态快照：后台读取，主线程只做赋值。 */
private data class WakeReloadSnapshot(
    val schedule: WakeSchedule,
    val nextWakeAt: Long,
    val speakHour: Int,
    val speakDay: Int,
    val primaryTitle: String
)

/**
 * 主动唤醒设置（手机端）—— 与桌面「功能 → 主动唤醒」读写同一份配置结构。
 *
 * 分组与桌面一致：状态、模式、主对话、消息节奏、静默规则、可观测信号。
 * 技术参数（UI 树节点、打字判定窗口、记忆缓存条数）不出现 —— 那些数字用户无从判断。
 *
 * 手机上的能力边界写在界面里：
 *  - 没有「键鼠空闲 / 正在打字 / 全屏」，这些判定只在桌面生效
 *  - 不读屏幕内容，只采时间、电量、充电状态、屏幕亮灭
 *  - 到点只说一次就继续睡
 */
@Composable
fun WakePage(
    onBack: () -> Unit,
    currentSessionId: String = "",
    /** 嵌入「功能」页时不再画自己的 topBar，由宿主提供。 */
    embedded: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var schedule by remember { mutableStateOf(AndroidWake.schedule(context)) }
    var nextWakeAt by remember { mutableLongStateOf(AndroidWake.nextWakeAt(context)) }
    var speakHour by remember { mutableIntStateOf(AndroidWake.speaksLastHour(context)) }
    var speakDay by remember { mutableIntStateOf(AndroidWake.speaksLastDay(context)) }
    var primaryTitle by remember { mutableStateOf("") }
    var showPicker by remember { mutableStateOf(false) }
    var sessions by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    suspend fun reloadSnapshot(): WakeReloadSnapshot = withContext(Dispatchers.IO) {
        val s = AndroidWake.schedule(context)
        val title = if (s.hasPrimary()) {
            runCatching { SessionStore.load(context, s.primarySessionId)?.title }.getOrNull().orEmpty()
        } else ""
        WakeReloadSnapshot(
            schedule = s,
            nextWakeAt = AndroidWake.nextWakeAt(context),
            speakHour = AndroidWake.speaksLastHour(context),
            speakDay = AndroidWake.speaksLastDay(context),
            primaryTitle = title
        )
    }

    fun applySnapshot(s: WakeReloadSnapshot) {
        schedule = s.schedule
        nextWakeAt = s.nextWakeAt
        speakHour = s.speakHour
        speakDay = s.speakDay
        primaryTitle = s.primaryTitle
    }

    /** UI 按钮/列表点击：后台读取后回主线程更新状态。 */
    fun reload() {
        scope.launch { applySnapshot(reloadSnapshot()) }
    }

    fun update(next: WakeSchedule) {
        schedule = AndroidWake.save(context, next)
        nextWakeAt = AndroidWake.nextWakeAt(context)
    }

    LaunchedEffect(Unit) {
        while (true) {
            applySnapshot(reloadSnapshot())
            delay(3000)
        }
    }

    LaunchedEffect(showPicker) {
        if (showPicker) {
            sessions = withContext(Dispatchers.IO) {
                SessionStore.listHistory(context).take(40).map { it.id to it.title }
            }
        }
    }

    // 嵌入功能页时宿主已申请窗口模糊：这里若再申请，离开本 tab 时
    // onDispose 会把宿主那次也一起关掉（同一 window，后写覆盖）。
    ApplyBackgroundBlur(!embedded)

    // 与设置页等所有功能页同构：PocoPageScaffold 统一背景与 insets，
    // 内容区自己画 GlassSheen（顶部高光）。嵌入时宿主已有标题栏，这里不重复画。
    PocoPageScaffold(
        topBar = {
            if (!embedded) {
                PocoPageTopBar(
                    title = net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.panel"),
                    subtitle = if (schedule.isAmbient()) net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.ambient_desc") else net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.standby_desc"),
                    onBack = onBack
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
            // ===== 状态 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.status")) {
                    Text(
                        if (!schedule.isAmbient()) net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.standby_short")
                        else if (nextWakeAt > 0) net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.status_sleeping", clock(nextWakeAt), leftText(nextWakeAt))
                        else net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.enabled_waiting"),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.spoken", speakHour, speakDay, schedule.budget.perHour, schedule.budget.perDay),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), 
                            onClick = {
                                if (!schedule.hasPrimary()) {
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.bind_primary_first"))
                                } else {
                                    TaskExecutionService.start(context, Intent().apply { putExtra("action", "wake") })
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.triggered_once"))
                                }
                            },
                            enabled = schedule.isAmbient()
                        ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.wake_now"), fontSize = 12.sp) }
                        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                            AndroidWake.cancel(context)
                            nextWakeAt = 0
                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.alarm_cancelled"))
                        }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.cancel_alarm"), fontSize = 12.sp) }
                    }
                }
            }

            // ===== 模式 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.mode_card")) {
                    PocoSwitchRow(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.enable_passive"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.passive_desc"),
                        schedule.enabled
                    ) { on ->
                        update(schedule.copy(enabled = on, mode = if (on) "ambient" else "active"))
                    }
                }
            }

            // ===== 主对话 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.primary")) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.primary_reason"),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    if (schedule.hasPrimary()) {
                        Text(primaryTitle.ifBlank { schedule.primarySessionId }, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    } else {
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.unbound"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (currentSessionId.isNotBlank()) {
                            OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = {
                                AndroidWake.bind(context, currentSessionId)
                                reload()
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.primary_set"))
                            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.use_current"), fontSize = 12.sp) }
                        }
                        OutlinedButton(shape = androidx.compose.foundation.shape.RoundedCornerShape(net.xinkong.furagent.shared.ui.FurUi.ControlRadius), onClick = { showPicker = !showPicker }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.pick_from_list"), fontSize = 12.sp) }
                        if (schedule.hasPrimary()) {
                            TextButton(onClick = {
                                AndroidWake.unbind(context)
                                reload()
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.primary_cleared"))
                            }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.unbind"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                        }
                    }
                    if (showPicker) {
                        sessions.forEach { (id, title) ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(Radius.SM))
                                    .clickable {
                                        showPicker = false
                                        AndroidWake.bind(context, id)
                                        reload()
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (id == schedule.primarySessionId) "✓ $title" else title,
                                    fontSize = 12.sp,
                                    color = if (id == schedule.primarySessionId) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            // ===== 一条消息怎么发 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.delivery")) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.burst_count"), schedule.rhythm.burst, 1..5) {
                            update(schedule.copy(rhythm = schedule.rhythm.copy(burst = it)))
                        }
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.burst_gap"), schedule.rhythm.burstGapSeconds, 0..60) {
                            update(schedule.copy(rhythm = schedule.rhythm.copy(burstGapSeconds = it)))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.max_chars"), schedule.report.maxChars, 20..2000) {
                            update(schedule.copy(report = schedule.report.copy(maxChars = it)))
                        }
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.reply_delay"), schedule.rhythm.replyDelaySeconds, 0..300) {
                            update(schedule.copy(rhythm = schedule.rhythm.copy(replyDelaySeconds = it)))
                        }
                    }
                }
            }

            // ===== 节奏 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.rhythm")) {
                    PocoSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.self_return"), net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.self_return_desc"), schedule.sleep.selfSchedule) { on ->
                        update(schedule.copy(sleep = schedule.sleep.copy(selfSchedule = on)))
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.seconds_hint"),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.sleep_min"), schedule.sleep.minSeconds, 5..86400) {
                            update(schedule.copy(sleep = schedule.sleep.copy(minSeconds = it)))
                        }
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.sleep_max"), schedule.sleep.maxSeconds, 5..172800) {
                            update(schedule.copy(sleep = schedule.sleep.copy(maxSeconds = it)))
                        }
                    }
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.range", WakeSchedule.humanSeconds(schedule.sleep.minSeconds), WakeSchedule.humanSeconds(schedule.sleep.maxSeconds)),
                        fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.awake_min"), schedule.awake.minSeconds, 5..43200) {
                            update(schedule.copy(awake = schedule.awake.copy(minSeconds = it)))
                        }
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.awake_max"), schedule.awake.maxSeconds, 5..86400) {
                            update(schedule.copy(awake = schedule.awake.copy(maxSeconds = it)))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Spacer(Modifier.height(6.dp))
                    SegmentedChoiceRow(
                        options = listOf(
                            "uniform" to net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.even"),
                            "short" to net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.short"),
                            "long" to net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.long")
                        ),
                        selected = schedule.sleep.prefer,
                        onPick = { p -> update(schedule.copy(sleep = schedule.sleep.copy(prefer = p))) }
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth()) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.cooldown"), schedule.awake.cooldownSeconds, 0..86400) {
                            update(schedule.copy(awake = schedule.awake.copy(cooldownSeconds = it)))
                        }
                    }
                }
            }

            // ===== 静默规则 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.quiet")) {
                    PocoSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.wake_on_message"), net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.recommended"), schedule.sleep.wakeOnMessage) { on ->
                        update(schedule.copy(sleep = schedule.sleep.copy(wakeOnMessage = on)))
                    }
                    Spacer(Modifier.height(10.dp))
                    WakeWindows(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.active_hours"), schedule.windows) { update(schedule.copy(windows = it)) }
                    Spacer(Modifier.height(10.dp))
                    WakeWindows(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.quiet_hours"), schedule.quietHours) { update(schedule.copy(quietHours = it)) }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.per_hour"), schedule.budget.perHour, 0..600) {
                            update(schedule.copy(budget = schedule.budget.copy(perHour = it)))
                        }
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.per_day"), schedule.budget.perDay, 0..2000) {
                            update(schedule.copy(budget = schedule.budget.copy(perDay = it)))
                        }
                    }
                }
            }

            // ===== 能看见什么 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.signals")) {
                    PocoSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.sig_window"), null, schedule.signals.window) { on ->
                        update(schedule.copy(signals = schedule.signals.copy(window = on)))
                    }
                    PocoSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.sig_screen"), net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.screen_hint"), schedule.signals.screenText) { on ->
                        update(schedule.copy(signals = schedule.signals.copy(screenText = on)))
                    }
                    Spacer(Modifier.height(10.dp))
                    WakeText(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.quiet_keywords"), schedule.signals.windowBlocklist.joinToString(", ")) { v ->
                        update(schedule.copy(signals = schedule.signals.copy(windowBlocklist = splitWakeList(v))))
                    }
                }
            }

            // ===== 睡觉与记忆 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.memory")) {
                    // 「你发消息就醒」已在「静默规则」分组出现过，这里不再重复。
                    Row(Modifier.fillMaxWidth()) {
                        WakeNumber(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.avoid_repeat"), schedule.memory.avoidRepeatHours, 1..720) {
                            update(schedule.copy(memory = schedule.memory.copy(avoidRepeatHours = it)))
                        }
                    }
                }
            }

            // ===== 输出 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.output")) {
                    PocoSwitchRow(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.tts"), net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.tts_desc"), schedule.report.tts) { on ->
                        update(schedule.copy(report = schedule.report.copy(tts = on)))
                    }
                }
            }

            // ===== 边界说明 =====
            item {
                WakePanel(net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.phone_notes")) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.note1") +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.note2") +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.note3") +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.wake.ph.note4"),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 17.sp
                    )
                }
            }
            }
        }
    }
}

// ===== 小件 =====

// 表单零件（面板 / 数字框 / 文本 / 时间段 / 时间输入）已收口到公共组件：
// net.xinkong.furagent.ui.WakeFormFields —— 不再在页面里写私有 Composable。

private fun clock(ms: Long): String =
    net.xinkong.furagent.shared.util.DateFormats.formatTime(ms)

private fun leftText(ms: Long): String {
    val seconds = ((ms - System.currentTimeMillis()) / 1000L).coerceAtLeast(0)
    return WakeSchedule.humanSeconds(seconds.toInt())
}
