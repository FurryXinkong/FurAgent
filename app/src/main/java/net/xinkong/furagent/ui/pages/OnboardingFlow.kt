package net.xinkong.furagent.ui.pages

import net.xinkong.furagent.system.ExternalLinks
import net.xinkong.furagent.ui.Button

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.system.MediaSessionListenerService
import net.xinkong.furagent.system.ScreenAccessibilityService
import net.xinkong.furagent.system.ShizukuHelper
import net.xinkong.furagent.system.notifyToastLong
import net.xinkong.furagent.shared.ui.Radius
import kotlin.time.Duration.Companion.milliseconds

// 权限引导

private enum class StepType { RUNTIME, SETTINGS }

private data class OnboardingStep(
    val key: String,
    val title: String,
    val description: String,
    val icon: ImageVector,
    val type: StepType,
    val grantedCheck: () -> Boolean,
    val runtimePermission: String? = null,
    val openSettings: ((Context) -> Unit)? = null,
    val skipHint: String = "",
)

private fun buildSteps(context: Context): List<OnboardingStep> {
    val steps = mutableListOf<OnboardingStep>()

    // 1. 通知（应用内申请，API 33+）
    if (Build.VERSION.SDK_INT >= 33) {
        steps.add(
            OnboardingStep(
                key = "notification",
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_permission"),
                description = net.xinkong.furagent.shared.i18n.Localization.t("ui.notifications_on_schedule_triggers_and_when_ai_finishes_a_ta"),
                icon = Icons.Default.Notifications,
                type = StepType.RUNTIME,
                runtimePermission = Manifest.permission.POST_NOTIFICATIONS,
                grantedCheck = {
                    ContextCompat.checkSelfPermission(
                        context, Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                },
                skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_change_notification_permission_system_settings_apps_furag"),
            )
        )
    }

    // F1+F8 新增 Android 17（API 37）本地网络保护：
    // 访问局域网（连接电脑、WOL 唤醒、本地 HTTP 文件服务）都需要该权限。
    if (net.xinkong.furagent.system.LocalNetworkPermission.isRequired()) {
        steps.add(
            OnboardingStep(
                key = "local_network",
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.local_network_permission"),
                description = net.xinkong.furagent.shared.i18n.Localization.t("ui.android_17_requires_this_for_lan_access_pc_connection_remote"),
                icon = Icons.Default.Wifi,
                type = StepType.RUNTIME,
                runtimePermission = net.xinkong.furagent.system.LocalNetworkPermission.PERMISSION,
                grantedCheck = {
                    net.xinkong.furagent.system.LocalNetworkPermission.isGranted(context)
                },
                skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_local_network_access_system_settings_apps_furagent"),
            )
        )
    }

    // 2. 定位（应用内申请）
    steps.add(
        OnboardingStep(
            key = "location",
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.location_permission"),
            description = net.xinkong.furagent.shared.i18n.Localization.t("ui.the_get_location_tool_needs_location_permission_to_read_your"),
            icon = Icons.Default.LocationOn,
            type = StepType.RUNTIME,
            runtimePermission = Manifest.permission.ACCESS_FINE_LOCATION,
            grantedCheck = {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.ACCESS_COARSE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED
            },
            skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_change_location_permission_system_settings_apps_furagent"),
        )
    )

    // 3. 悬浮窗（跳设置）
    steps.add(
        OnboardingStep(
            key = "overlay",
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.overlay_permission"),
            description = net.xinkong.furagent.shared.i18n.Localization.t("ui.enables_the_floating_bubble_summon_chat_anytime_and_backgrou"),
            icon = Icons.Default.BubbleChart,
            type = StepType.SETTINGS,
            grantedCheck = { Settings.canDrawOverlays(context) },
            openSettings = { ctx ->
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        "package:${ctx.packageName}".toUri()
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                } catch (e: Exception) {
                    AgentLogger.log("SYS", "打开悬浮窗权限设置失败：${e.message}")
                }
            },
            skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_overlay_permission_system_settings_apps_furagent_d"),
        )
    )

    // 4. 文件访问（minSdk 31 起该步骤恒成立）
    run {
        steps.add(
            OnboardingStep(
                key = "file_access",
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.file_access_permission"),
                description = net.xinkong.furagent.shared.i18n.Localization.t("ui.let_ai_read_write_files_under_sdcard_screenshots_downloads_g"),
                icon = Icons.Default.Folder,
                type = StepType.SETTINGS,
                grantedCheck = {
                    try { android.os.Environment.isExternalStorageManager() }
                    catch (_: Exception) { false }
                },
                openSettings = { ctx ->
                    try {
                        val appIntent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            "package:${ctx.packageName}".toUri()
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            ctx.startActivity(appIntent)
                        } catch (_: Exception) {
                            val fallback = Intent(
                                Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(fallback)
                        }
                    } catch (e: Exception) {
                        AgentLogger.log("SYS", "打开文件访问权限设置失败：${e.message}")
                    }
                },
                skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_file_access_system_settings_apps_furagent_all_file"),
            )
        )
    }

    // 5. 通知使用权（跳设置）
    steps.add(
        OnboardingStep(
            key = "notification_listener",
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_access"),
            description = net.xinkong.furagent.shared.i18n.Localization.t("ui.read_currently_playing_music_podcasts_and_system_notificatio"),
            icon = Icons.Default.NotificationsActive,
            type = StepType.SETTINGS,
            grantedCheck = {
                try {
                    val flat = Settings.Secure.getString(
                        context.contentResolver, "enabled_notification_listeners"
                    )
                    if (flat.isNullOrBlank()) {
                        false
                    } else {
                        val component = ComponentName(
                            context, MediaSessionListenerService::class.java
                        )
                        flat.split(":").any {
                            try { ComponentName.unflattenFromString(it) == component }
                            catch (_: Exception) { false }
                        }
                    }
                } catch (_: Exception) { false }
            },
            openSettings = { ctx ->
                try {
                    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                } catch (e: Exception) {
                    AgentLogger.log("SYS", "打开通知使用权设置失败：${e.message}")
                }
            },
            skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_notification_access_system_settings_notifications"),
        )
    )

    // 6. 无障碍（跳设置）
    steps.add(
        OnboardingStep(
            key = "accessibility",
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.screen_control_accessibility"),
            description = net.xinkong.furagent.shared.i18n.Localization.t("ui.let_ai_read_and_operate_screen_ui_elements_directly_without"),
            icon = Icons.Default.TouchApp,
            type = StepType.SETTINGS,
            grantedCheck = { ScreenAccessibilityService.isEnabledInSettings(context) },
            openSettings = { ctx ->
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                } catch (e: Exception) {
                    AgentLogger.log("SYS", "打开无障碍设置失败：${e.message}")
                }
            },
            skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_screen_control_system_settings_accessibility_insta"),
        )
    )

    // 7. 精确闹钟（minSdk 31 起该步骤恒成立）
    run {
        steps.add(
            OnboardingStep(
                key = "exact_alarm",
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.exact_alarm"),
                description = net.xinkong.furagent.shared.i18n.Localization.t("ui.let_scheduled_tasks_fire_exactly_on_time_otherwise_the_syste"),
                icon = Icons.Default.Schedule,
                type = StepType.SETTINGS,
                grantedCheck = {
                    try {
                        val am = context.getSystemService(Context.ALARM_SERVICE)
                                as android.app.AlarmManager
                        am.canScheduleExactAlarms()
                    } catch (_: Exception) { false }
                },
                openSettings = { ctx ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            "package:${ctx.packageName}".toUri()
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ctx.startActivity(intent)
                    } catch (e: Exception) {
                        AgentLogger.log("SYS", "打开精确闹钟设置失败：${e.message}")
                    }
                },
                skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.to_enable_exact_alarms_system_settings_apps_furagent_alarms"),
            )
        )
    }

    // 8. Shizuku（可选项）
    steps.add(
        OnboardingStep(
            key = "shizuku",
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.shizuku_optional"),
            description = net.xinkong.furagent.shared.i18n.Localization.t("ui.provides_adb_level_permissions_shell_commands_background_lau"),
            icon = Icons.Default.Terminal,
            type = StepType.SETTINGS,
            grantedCheck = { ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission() },
            openSettings = { ctx ->
                val available = ShizukuHelper.isAvailable()
                if (!available) {
                    val launch = ctx.packageManager
                        .getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try { ctx.startActivity(launch) } catch (_: Exception) { }
                    } else {
                        try {
                            val market = Intent(
                                Intent.ACTION_VIEW,
                                "market://details?id=moe.shizuku.privileged.api".toUri()
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(market)
                        } catch (_: Exception) {
                            try {
                                // 官方最新发行页：比官网首页少一跳，且能拿到最新 APK。
                                // 本应用不打包、不转分发，只跳官方渠道。
                                val web = Intent(
                                    Intent.ACTION_VIEW,
                                    ExternalLinks.SHIZUKU_RELEASES.toUri()
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(web)
                            } catch (_: Exception) { }
                        }
                    }
                }
            },
            skipHint = net.xinkong.furagent.shared.i18n.Localization.t("ui.install_and_authorization_entries_are_under_settings_advance"),
        )
    )

    return steps
}

/**
 * 权限引导流程。逐个弹 Dialog，授权后自动前进，可"稍后再说"跳过。
 * 全部走完（或全部跳过）后回调 [onFinished]。
 */
@Composable
fun OnboardingPermissionsFlow(onFinished: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val steps = remember { buildSteps(context) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var refreshKey by remember { mutableIntStateOf(0) }

    // 从系统设置页返回时刷新授权状态
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshKey++
    }

    // 全部走完 → 结束
    if (currentIndex >= steps.size) {
        LaunchedEffect(Unit) { onFinished() }
        return
    }

    val step = steps[currentIndex]
    val granted = remember(refreshKey, currentIndex) { step.grantedCheck() }

    // 已授权 → 自动前进
    LaunchedEffect(granted, currentIndex) {
        if (granted) {
            delay(180.milliseconds)
            currentIndex++
        }
    }

    Dialog(
        onDismissRequest = { /* 禁止点外/返回键关闭 */ },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            dismissOnBackPress = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(Radius.DIALOG),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                ),
                shadowElevation = 20.dp,
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxWidth(0.9f)
                    .padding(horizontal = 16.dp)
            ) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "${currentIndex + 1} / ${steps.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    // 体验优化 进度条
                    LinearProgressIndicator(
                        progress = { (currentIndex + 1).toFloat() / steps.size.toFloat() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                    Spacer(Modifier.height(16.dp))

                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            step.icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                    Spacer(Modifier.height(16.dp))

                    Text(
                        step.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        step.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 20.sp
                    )

                    Spacer(Modifier.height(24.dp))

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            onClick = {
                                if (step.skipHint.isNotBlank()) {
                                    notifyToastLong(context, step.skipHint)
                                }
                                currentIndex++
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.maybe_later"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = {
                                when (step.type) {
                                    StepType.RUNTIME -> {
                                        val perm = step.runtimePermission
                                        if (perm != null) runtimeLauncher.launch(perm)
                                    }
                                    StepType.SETTINGS -> {
                                        step.openSettings?.invoke(context)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(Radius.SM)
                        ) {
                            Text(
                                when (step.type) {
                                    StepType.RUNTIME -> net.xinkong.furagent.shared.i18n.Localization.t("ui.authorize_now")
                                    StepType.SETTINGS -> net.xinkong.furagent.shared.i18n.Localization.t("ui.go_to_settings")
                                },
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

// 功能导览（一页）

@Composable
fun OnboardingGuideDialog(onFinished: () -> Unit) {
    Dialog(
        onDismissRequest = onFinished,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(Radius.DIALOG),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                ),
                shadowElevation = 20.dp,
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth(0.92f)
                    .padding(horizontal = 16.dp)
            ) {
                Column(
                    Modifier
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.welcome_to_furagent"),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Black,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.this_shows_you_where_each_feature_is_one_look_and_you_will_r"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(20.dp))

                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.open_the_sidebar"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_the_furagent_title_at_top_left_or_swipe_right_from_the_l")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.long_term_memory"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_long_term_memory_everything_ai_remembers_about_you_n")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.scheduled_tasks"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_schedules_supports_second_level_daily_cron_condition")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_mcp_servers_connect_third_party_tools_to_give_ai_mor")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.advanced_settings_permissions"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_advanced_settings_permissions_change_any_system_perm")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.logs_conversation_list"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.top_right_of_the_main_screen_terminal_icon_for_logs_list_ico")
                    )
                    GuideItem(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.floating_assistant"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_enable_floating_assistant_the_bubble_summons_chat_an")
                    )

                    Spacer(Modifier.height(20.dp))

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(
                            onClick = onFinished,
                            shape = RoundedCornerShape(Radius.SM)
                        ) {
                            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.get_started"), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideItem(title: String, desc: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            Modifier
                .padding(top = 8.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.fillMaxWidth()) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )
        }
    }
}