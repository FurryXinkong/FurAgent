package net.xinkong.furagent.ui.pages
import net.xinkong.furagent.shared.ui.FurSectionTitle
import net.xinkong.furagent.shared.ui.FurDivider
import net.xinkong.furagent.shared.i18n.Localization

import net.xinkong.furagent.ui.PocoPageScaffold
import net.xinkong.furagent.ui.Button
import net.xinkong.furagent.ui.OutlinedButton

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.system.*
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.shared.ui.Radius

/**
 * 增强组件页。
 *
 * 解决一个具体的体验断点：FurAgent 的完整能力依赖 Shizuku 与 Termux，
 * 但过去用户只能在提示里看到一个 URL，得自己去搜、去判断该装哪个版本、
 * 装完还要回来猜「还差哪一步」。
 *
 * 这里把三件事摊开：
 *  1. **装什么** —— 官方渠道（含最新发行页）一键跳转；
 *  2. **还差什么** —— 逐项状态（未安装 / 未授权 / 配置未开 / 就绪）；
 *  3. **怎么补** —— 对应按钮，包括 Termux 那行必须由用户亲手粘贴的配置命令。
 *
 * 关于「不打包、不转分发」：见 [EnhancementCatalog.DISTRIBUTION_NOTICE]。
 * 本页所有下载动作都是 `ACTION_VIEW` 跳到官方页面，App 内没有任何 APK 载荷。
 */
@Composable
fun EnhancementsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshKey by remember { mutableIntStateOf(0) }

    // 从浏览器/应用商店回来时状态可能已经变了，ON_RESUME 重新检测
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                TermuxBridge.invalidateProbe()
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ── Shizuku 状态
    val shizukuAvailable = remember(refreshKey) { ShizukuHelper.isAvailable() }
    val shizukuGranted = remember(refreshKey) { ShizukuHelper.hasPermission() }
    val shizukuInstalled = remember(refreshKey) { isPackageInstalled(context, "moe.shizuku.privileged.api") }

    // ── Termux 状态
    val termuxInstalled = remember(refreshKey) { TermuxBridge.isInstalled(context) }
    val termuxGranted = remember(refreshKey) { TermuxBridge.hasPermission(context) }
    val termuxVersion = remember(refreshKey) { TermuxBridge.versionName(context) }
    var termuxProbing by remember { mutableStateOf(false) }
    var termuxExternalAllowed by remember { mutableStateOf<Boolean?>(null) }
    var termuxDetail by remember { mutableStateOf("") }

    LaunchedEffect(refreshKey, termuxInstalled, termuxGranted) {
        if (!termuxInstalled || !termuxGranted) {
            termuxExternalAllowed = null
            termuxDetail = ""
            return@LaunchedEffect
        }
        termuxProbing = true
        try {
            val st = TermuxBridge.probe(context)
            termuxExternalAllowed = st.externalAppsAllowed
            termuxDetail = st.detail
        } catch (e: Exception) {
            if (e is CancellationException) {
                ensureActive()
            }
            termuxExternalAllowed = null
            termuxDetail = e.message ?: ""
        } finally {
            termuxProbing = false
        }
    }

    val termuxPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifyToast(context, if (granted) net.xinkong.furagent.shared.i18n.Localization.t("ui.termux_run_permission_granted") else net.xinkong.furagent.shared.i18n.Localization.t("ui.not_authorized"))
        TermuxBridge.invalidateProbe()
        refreshKey++
    }

    ApplyBackgroundBlur(true)

    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.enhancements"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.optional_components_install_as_needed"),
                onBack = onBack
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // ── 分发方式声明（合规，必须显眼）
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.about_download_sources"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                EnhancementCatalog.DISTRIBUTION_NOTICE,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // ── Shizuku
                item { FurSectionTitle("Shizuku") }
                item {
                    ComponentCard(
                        component = EnhancementCatalog.SHIZUKU,
                        statusText = when {
                            shizukuGranted -> net.xinkong.furagent.shared.i18n.Localization.t("ui.authorized_ready_to_use")
                            shizukuAvailable -> net.xinkong.furagent.shared.i18n.Localization.t("ui.service_running_awaiting_authorization")
                            shizukuInstalled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.installed_but_service_not_started")
                            else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_installed")
                        },
                        statusOk = shizukuGranted,
                        statusWarn = shizukuInstalled && !shizukuAvailable,
                        extraActions = {
                            if (shizukuAvailable && !shizukuGranted) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val ok = ShizukuHelper.requestPermission()
                                            refreshKey++
                                            notifyToast(context, if (ok) net.xinkong.furagent.shared.i18n.Localization.t("ui.authorized") else net.xinkong.furagent.shared.i18n.Localization.t("ui.authorization_incomplete"))
                                        }
                                    },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.authorize_furagent")) }
                            }
                            if (shizukuInstalled && !shizukuAvailable) {
                                OutlinedButton(
                                    onClick = { launchPackage(context, "moe.shizuku.privileged.api") },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_shizuku_launcher")) }
                            }
                        }
                    )
                }

                // ── Termux
                item { FurSectionTitle("Termux") }
                item {
                    ComponentCard(
                        component = EnhancementCatalog.TERMUX,
                        statusText = when {
                            !termuxInstalled -> net.xinkong.furagent.shared.i18n.Localization.t("ui.not_installed")
                            !termuxGranted -> net.xinkong.furagent.shared.i18n.Localization.t("ui.installed_run_permission_not_granted")
                            termuxProbing -> net.xinkong.furagent.shared.i18n.Localization.t("ui.installed_detecting_environment")
                            termuxExternalAllowed == true -> net.xinkong.furagent.shared.i18n.Localization.t("ui.ready_commands_can_be_executed")
                            termuxExternalAllowed == false -> net.xinkong.furagent.shared.i18n.Localization.t("ui.installed_still_need_to_enable_external_calls_inside_termux")
                            else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.installed")
                        },
                        versionText = if (termuxInstalled) termuxVersion else "",
                        versionUnsupported = termuxInstalled &&
                                termuxVersion.isNotBlank() && !TermuxBridge.versionAtLeast(termuxVersion, 0.109),
                        statusOk = termuxExternalAllowed == true,
                        statusWarn = termuxInstalled && termuxExternalAllowed != true,
                        extraActions = {
                            if (termuxInstalled && !termuxGranted) {
                                Button(
                                    onClick = {
                                        // 自定义权限同样走系统运行时授权流程；
                                        // Termux 未安装时该请求会被系统直接拒绝，所以先判安装。
                                        termuxPermLauncher.launch(TermuxBridge.PERMISSION_RUN_COMMAND)
                                    },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.grant_run_permission")) }
                            }
                            if (termuxInstalled && termuxGranted && termuxExternalAllowed != true) {
                                Button(
                                    onClick = {
                                        copyToClipboard(context, TermuxBridge.setupCommand(context))
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.command_copied_paste_into_termux_and_press_enter"))
                                    },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_launch_command")) }
                                OutlinedButton(
                                    onClick = {
                                        if (!TermuxBridge.launchTermux(context)) {
                                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_open_termux_please_open_it_manually"))
                                        }
                                    },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_termux")) }
                            }
                            if (termuxInstalled && termuxGranted) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            TermuxBridge.invalidateProbe()
                                            termuxProbing = true
                                            val st = TermuxBridge.probe(context, force = true)
                                            termuxExternalAllowed = st.externalAppsAllowed
                                            termuxDetail = st.detail
                                            termuxProbing = false
                                            notifyToast(
                                                context,
                                                if (termuxExternalAllowed == true) net.xinkong.furagent.shared.i18n.Localization.t("ui.termux_ready")
                                                else if (st.detail.isNotBlank()) net.xinkong.furagent.shared.i18n.Localization.t("ui.still_not_ready_see_reasons_below")
                                                else net.xinkong.furagent.shared.i18n.Localization.t("ui.still_not_ready_check_whether_the_enable_command_was_run")
                                            )
                                        }
                                    },
                                    shape = RoundedCornerShape(Radius.SM)
                                ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.re_check")) }
                            }
                        }
                    )
                }

                // ── Termux 配置命令（只在需要时露出）
                if (termuxInstalled && termuxGranted && termuxExternalAllowed != true) {
                    item {
                        PocoCard {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.why_you_must_do_this_step_manually"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t(
                                        "ui.termux_setup_command_intro", TermuxHttp.PORT
                                    ) +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.afterwards_furagent_connects_to_it_directly_to_run_commands") +
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.intent_based_termux_launch_is_avoided_because_android_12_blo") +
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.foreground_services_so_commands_never_run_and_results_never") +
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.neither_furagent_nor_shizuku_can_start_a_process_under_termu"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(10.dp))
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(Radius.SM),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        TermuxBridge.setupCommand(context),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                                Spacer(Modifier.height(10.dp))
                                TextButton(
                                    onClick = {
                                        copyToClipboard(context, TermuxBridge.setupCommand(context))
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_command"))
                                }
                                Spacer(Modifier.height(4.dp))
                                // 只执行命令往往不够：这个开关是 Termux 进程启动时读进内存的，
                                // termux-reload-settings 多数版本只重载样式。不把这一步写出来，
                                // 用户会得到「明明配了却还是不行」的结果。
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.after_running_swipe_termux_from_recent_tasks_or_force_stop_a") +
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.this_switch_is_read_at_termux_process_startup_just_running_a"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                                )
                                if (termuxDetail.isNotBlank()) {
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.last_detection_result"),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Surface(
                                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                                        shape = RoundedCornerShape(Radius.SM),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            termuxDetail,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontSize = 11.sp,
                                            modifier = Modifier.padding(12.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ── 协议与来源
                item { FurSectionTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.license_and_sources")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            EnhancementCatalog.all.forEachIndexed { index, c ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            c.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            c.license,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            if (!EnhancementCatalog.open(context, c.repoUrl)) {
                                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_open_link"))
                                            }
                                        }
                                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.source_repository")) }
                                }
                                if (index != EnhancementCatalog.all.lastIndex) {
                                    FurDivider(modifier = Modifier.padding(vertical = 6.dp))
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.the_above_components_are_independent_projects_copyrighted_by") +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.furagent_is_not_affiliated_with_them_and_only_interoperates"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun ComponentCard(
    component: EnhancementCatalog.Component,
    statusText: String,
    statusOk: Boolean,
    statusWarn: Boolean,
    versionText: String = "",
    versionUnsupported: Boolean = false,
    extraActions: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    PocoCard {
        Column(modifier = Modifier.padding(16.dp)) {
            // 标题 + 状态
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (component.id == "termux") Icons.Default.Terminal else Icons.Default.Extension,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    component.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    // 与同类卡片标题一致显式走主题色，避免继承的 LocalContentColor
                    // 被外层 Surface 覆盖成近黑（深色主题下会看不清）。
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                StatusChip(statusText, statusOk, statusWarn)
            }

            Spacer(Modifier.height(10.dp))
            Text(
                component.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 版本号要显式露出来：RUN_COMMAND 需要 Termux >= 0.109，
            // 而 Google Play 版停在 0.101。不显示版本号，用户永远发现不了
            // 「装了却怎么配都不生效」的根因在这里。
            if (versionText.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    if (versionUnsupported) Localization.t(
                        "ui.version_below_required_cannot_connect", versionText
                    ) else Localization.t("ui.version_label", versionText),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (versionUnsupported) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
            if (versionUnsupported) {
                Spacer(Modifier.height(6.dp))
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.this_version_does_not_include_the_run_command_interface_inst") +
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.the_termux_on_google_play_is_unmaintained_use_the_official_c"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f)
                )
            }

            if (!statusOk) {
                Spacer(Modifier.height(6.dp))
                Text(
                    component.missingImpact,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }

            // 下载渠道
            Spacer(Modifier.height(12.dp))
            component.channels.forEach { ch ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                ch.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            if (ch.recommended) {
                                Spacer(Modifier.width(6.dp))
                                Surface(
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.recommended"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                        if (ch.note.isNotBlank()) {
                            Text(
                                ch.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            if (!EnhancementCatalog.open(context, ch.url)) {
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_app_can_open_this_link"))
                            }
                        }
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.fetch"))
                    }
                }
            }

            // 状态相关动作
            val hasActions = statusWarn || !statusOk
            if (hasActions) {
                Spacer(Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) { extraActions() }
            }

            // 注意事项：组件已就绪（statusOk）时不再用红色警告块刷屏。
            // Shizuku 已授权 / Termux 已就绪后还弹「装好后要启动服务」，
            // 用户读到的是与现状矛盾的噪音；真正需要行动时才显示。
            if (!statusOk && component.caution.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    shape = RoundedCornerShape(Radius.SM),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(modifier = Modifier.padding(10.dp)) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            component.caution,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(text: String, ok: Boolean, warn: Boolean) {
    val color = when {
        ok -> SuccessColor()
        // 待授权/待配置是「提醒」不是「错误」：红色只留给真正的失败。
        warn -> WarningColor()
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

// 辅助

private fun isPackageInstalled(context: Context, pkg: String): Boolean = try {
    context.packageManager.getPackageInfo(pkg, 0)
    true
} catch (_: Exception) {
    false
}

private fun launchPackage(context: Context, pkg: String): Boolean = try {
    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
    if (intent == null) {
        false
    } else {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }
} catch (_: Exception) {
    false
}

private fun copyToClipboard(context: Context, text: String) {
    AndroidClipboard.copy(context, text)
}
