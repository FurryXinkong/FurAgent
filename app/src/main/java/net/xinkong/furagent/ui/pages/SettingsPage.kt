package net.xinkong.furagent.ui.pages

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.core.httpClient
import net.xinkong.furagent.core.testModelConnection
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.data.ModelProfile
import net.xinkong.furagent.data.SettingsStore
import net.xinkong.furagent.openUrlSafely
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.update.UpdateChecker
import net.xinkong.furagent.shared.util.ApiUrlResolver
import net.xinkong.furagent.shared.util.ModelDiscovery
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.theme.AppRadius
import okhttp3.Request
import java.util.*

/**
 * 设置页可隐藏的分组列表（P1-15）。
 *
 * key 与桌面端 DesktopSettings.hiddenSettings 对齐。
 * "advanced" 自身不在列表内（否则用户无法恢复隐藏的分组）。
 */
// Store i18n keys, not resolved strings, so language changes are honored.
val HIDDEN_GROUPS: List<Pair<String, String>> = listOf(
    "appearance" to "ui.appearance",
    "files" to "ui.file",
    "model" to "ui.model",
    "agent" to "ui.conversation",
    "security" to "ui.security_confirmation",
    "image" to "ui.image_compression",
    "notification" to "ui.notifications_voice",
    // 该分组现在只剩「写前备份与回档」一个开关，改名「备份」更准确。
    "new_features" to "ui.backup"
)

/**
 * 快捷设置 —— 整屏页面。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg() + 顶部 GlassSheen
 *   - 主色 / 危险色走 MaterialTheme.colorScheme
 * 分组可在「高级」里隐藏
 */
@Composable
fun SettingsPage(
    settings: AppSettings,
    maxTurns: Int,
    themeMode: String,
    onThemeModeChanged: (String) -> Unit,
    onSettingsChanged: (Int, AppSettings) -> Unit,
    onBack: () -> Unit,
    /** 是否检测到新版本，用于在「关于我们」分组标题上点红点 */
    hasUpdate: Boolean = false,
    /** 手动检查更新（忽略缓存） */
    onCheckUpdate: () -> Unit = {},
    /** 一键下载更新包（检测到更新时可用） */
    onDownloadUpdate: () -> Unit = {}
) {
    val context = LocalContext.current
    // 版本号：从 PackageManager 读，读不到就留空
    val appVersion = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
    }
    val prefs = remember { context.getSharedPreferences("FurAgentPrefs", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()

    // 模型自动发现：保存裸 base 后探测 /models，弹窗让用户确认批量添加
    var discovering by remember { mutableStateOf(false) }
    var discoveryResult by remember { mutableStateOf<ModelDiscovery.Result?>(null) }
    var discoverySource by remember { mutableStateOf<ModelProfile?>(null) }
    var turnsInput by remember { mutableStateOf(maxTurns.toString()) }
    var local by remember { mutableStateOf(settings) }
    // 用 local.hiddenSettings 判断分组可见性（quickSave 会更新 local）
    fun isVisible(key: String) = key !in local.hiddenSettings
    var expandedProfileId by remember { mutableStateOf<String?>(null) }
    var editingProfile by remember { mutableStateOf<ModelProfile?>(null) }
    var showAddModel by remember { mutableStateOf(false) }
    var showAddImageModel by remember { mutableStateOf(false) }
    var pendingDeleteProfileId by remember { mutableStateOf<String?>(null) }
    var testingProfileId by remember { mutableStateOf<String?>(null) }
    var testResultText by remember { mutableStateOf<String?>(null) }
    var testResultOk by remember { mutableStateOf(false) }

    LaunchedEffect(settings) {
        if (settings != local) local = settings
    }
    LaunchedEffect(maxTurns) {
        if (turnsInput != maxTurns.toString()) turnsInput = maxTurns.toString()
    }

    fun quickSave(newSettings: AppSettings) {
        local = newSettings
        SettingsStore.save(prefs, newSettings)
        onSettingsChanged(turnsInput.toIntOrNull() ?: maxTurns, newSettings)
    }

    fun flushAndBack() {
        onSettingsChanged(turnsInput.toIntOrNull()?.coerceAtLeast(1) ?: maxTurns, local)
        onBack()
    }

    ApplyBackgroundBlur(true)

    editingProfile?.let { profile ->
        EditModelDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.edit_model"),
            initial = profile,
            onDismiss = { editingProfile = null },
            onConfirm = { updated ->
                quickSave(local.copy(
                    profiles = local.profiles.map { if (it.id == updated.id) updated else it }
                ))
                editingProfile = null
            }
        )
    }
    if (showAddModel) {
        EditModelDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_custom_model"),
            initial = ModelProfile(
                id = UUID.randomUUID().toString(),
                name = "", apiKey = "", baseUrl = "", model = "", isBuiltIn = false
            ),
            onDismiss = { showAddModel = false },
            onConfirm = { newProfile ->
                quickSave(local.copy(
                    profiles = local.profiles + newProfile,
                    currentProfileId = newProfile.id
                ))
                showAddModel = false
                // 只填了裸 base（如 https://api.xiaomimimo.com/v1）时，
                // 自动探测模型列表，弹窗让用户批量添加
                if (ApiUrlResolver.isBareBase(newProfile.baseUrl)) {
                    discovering = true
                    scope.launch {
                        val r = ModelDiscovery.discover(
                            baseUrl = newProfile.baseUrl,
                            protocol = newProfile.protocol,
                            apiKey = newProfile.apiKey
                        ) { url, headers ->
                            val req = Request.Builder().url(url).get().apply {
                                headers.forEach { (k, v) -> addHeader(k, v) }
                            }.build()
                            httpClient.newCall(req).execute().use { resp ->
                                resp.code to resp.body.string()
                            }
                        }
                        discovering = false
                        if (r.ok) {
                            discoveryResult = r
                            discoverySource = newProfile
                        } else {
                            // 探测失败也要告诉用户，否则看起来像「什么都没发生」
                            notifyToast(
                                context,
                                "自动探测失败（${r.error}）。请手动填写模型名称。"
                            )
                        }
                    }
                }
            }
        )
    }
    if (showAddImageModel) {
        EditModelDialog(
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_image_model"),
            initial = ModelProfile(
                id = "image_${UUID.randomUUID()}",
                name = "", apiKey = "", baseUrl = "", model = "",
                isBuiltIn = false, kind = "image"
            ),
            onDismiss = { showAddImageModel = false },
            onConfirm = { newProfile ->
                quickSave(local.copy(
                    profiles = local.profiles + newProfile,
                    imageProfileId = newProfile.id
                ))
                showAddImageModel = false
            }
        )
    }

    // 模型自动发现结果弹窗
    discoveryResult?.let { result ->
        val src = discoverySource
        // 过滤掉语音/嵌入等非对话模型
        val chatModels = result.modelIds.filter { !ModelDiscovery.isNonChatModel(it) }
        AlertDialog(
            onDismissRequest = { discoveryResult = null; discoverySource = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.detected_p_models_p1", chatModels.size)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        "探测地址：${result.probeUrl}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.add_all_these_models_to_the_model_list"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(8.dp))
                    chatModels.forEach { mid ->
                        Text(
                            "· $mid",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (src != null && chatModels.isNotEmpty()) {
                        val provider = ModelDiscovery.hostOf(src.baseUrl)
                        val chatEndpoint = ApiUrlResolver.toChatEndpoint(src.baseUrl, src.protocol)
                        val newProfiles = chatModels.map { mid ->
                            ModelProfile(
                                id = UUID.randomUUID().toString(),
                                name = if (provider.isBlank()) mid else "$provider · $mid",
                                apiKey = src.apiKey,
                                baseUrl = chatEndpoint,
                                model = mid,
                                isBuiltIn = false,
                                protocol = src.protocol
                            )
                        }
                        // 去掉刚才手动加的那个空模型（model 为空或重复）
                        val cleaned = local.profiles.filter { it.id != src.id }
                        quickSave(local.copy(
                            profiles = cleaned + newProfiles,
                            currentProfileId = newProfiles.first().id
                        ))
                    }
                    discoveryResult = null
                    discoverySource = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.add_all")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    discoveryResult = null
                    discoverySource = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    pendingDeleteProfileId?.let { id ->
        val p = local.profiles.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { pendingDeleteProfileId = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_model")) },
            text = { Text("确定删除「${p?.name ?: ""}」？") },
            confirmButton = {
                TextButton(onClick = {
                    if (local.profiles.size <= 1) {
                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.keep_at_least_one_model"))
                    } else {
                        val newProfiles = local.profiles.filter { it.id != id }
                        val newCurrentId = if (id == local.currentProfileId) newProfiles.first().id
                        else local.currentProfileId
                        quickSave(local.copy(
                            profiles = newProfiles,
                            currentProfileId = newCurrentId
                        ))
                        if (expandedProfileId == id) expandedProfileId = null
                    }
                    pendingDeleteProfileId = null
                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteProfileId = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.cancel")) }
            }
        )
    }

    testResultText?.let { msg ->
        AlertDialog(
            onDismissRequest = { testResultText = null },
            shape = RoundedCornerShape(AppRadius.DIALOG),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(if (testResultOk) net.xinkong.furagent.shared.i18n.Localization.t("ui.connection_successful") else net.xinkong.furagent.shared.i18n.Localization.t("ui.connection_failed")) },
            text = {
                Text(
                    if (testResultOk) net.xinkong.furagent.shared.i18n.Localization.t("ui.model_server_is_available") else msg,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(onClick = { testResultText = null }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.close")) }
            }
        )
    }

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.quick_settings"),
                subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.model_conversation_images_notifications_voice"),
                onBack = { flushAndBack() }
            )
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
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
                // ============ 外观 ============
                if (isVisible("appearance")) {
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.appearance")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.theme"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_system"), "system", themeMode, onThemeModeChanged)
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.light"), "light", themeMode, onThemeModeChanged)
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.dark"), "dark", themeMode, onThemeModeChanged)
                            }
                        }
                    }
                }
                // 语言切换：跟随系统 / 中文 / English。切换即时生效并持久化。
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.language"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_system"), "system", local.languageMode) { v ->
                                    net.xinkong.furagent.shared.i18n.Localization.setLanguageMode(
                                        net.xinkong.furagent.shared.i18n.Localization.LanguageMode.from(v)
                                    )
                                    quickSave(local.copy(languageMode = v))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.chinese"), "zh", local.languageMode) { v ->
                                    net.xinkong.furagent.shared.i18n.Localization.setLanguageMode(
                                        net.xinkong.furagent.shared.i18n.Localization.LanguageMode.from(v)
                                    )
                                    quickSave(local.copy(languageMode = v))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.english"), "en", local.languageMode) { v ->
                                    net.xinkong.furagent.shared.i18n.Localization.setLanguageMode(
                                        net.xinkong.furagent.shared.i18n.Localization.LanguageMode.from(v)
                                    )
                                    quickSave(local.copy(languageMode = v))
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.expert_presets"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.injects_role_based_work_conventions_into_the_system_prompt_d"),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.general"), "general", settings.expertPreset) {
                                    onSettingsChanged(maxTurns, settings.copy(expertPreset = it))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.programming"), "coder", settings.expertPreset) {
                                    onSettingsChanged(maxTurns, settings.copy(expertPreset = it))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.writing"), "writer", settings.expertPreset) {
                                    onSettingsChanged(maxTurns, settings.copy(expertPreset = it))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.analysis"), "analyst", settings.expertPreset) {
                                    onSettingsChanged(maxTurns, settings.copy(expertPreset = it))
                                }
                                ThemeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.research"), "researcher", settings.expertPreset) {
                                    onSettingsChanged(maxTurns, settings.copy(expertPreset = it))
                                }
                            }
                        }
                    }
                }
                }  // isVisible("appearance")

                // ============ 文件 ============
                if (isVisible("files")) {
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.file")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.download_directory"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.files_pushed_from_the_pc_and_downloaded_by_ai_land_here_leav"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(10.dp))
                            var dirInput by remember { mutableStateOf(local.pcReceiveDir) }
                            LaunchedEffect(local.pcReceiveDir) {
                                if (dirInput != local.pcReceiveDir) dirInput = local.pcReceiveDir
                            }
                            OutlinedTextField(
                                value = dirInput,
                                onValueChange = { dirInput = it },
                                placeholder = { Text("/sdcard/FurAgent/downloads") },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(AppRadius.SM),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                                )
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    val v = dirInput.trim().ifBlank { "/sdcard/FurAgent/downloads" }
                                    dirInput = v
                                    quickSave(local.copy(pcReceiveDir = v))
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.download_directory_saved"))
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.app")) }
                                TextButton(onClick = {
                                    val v = "/sdcard/FurAgent/downloads"
                                    dirInput = v
                                    quickSave(local.copy(pcReceiveDir = v))
                                }) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.default")) }
                            }
                            Text(
                                "当前：${local.pcReceiveDir}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                }  // isVisible("files")

                // ============ 模型 ============
                if (isVisible("model")) {
                // 按 kind 分组：对话模型 / 文生图模型。
                // 旧实现平铺所有 profile，生图模型混在对话模型里，用户分不清。
                val chatProfiles = local.profiles.filter { it.kind != "image" }
                val imageProfiles = local.profiles.filter { it.kind == "image" }

                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_model")) }
                items(chatProfiles, key = { it.id }) { profile ->
                    ModelProfileCard(
                        profile = profile,
                        isCurrent = profile.id == local.currentProfileId,
                        isImageSelected = false,
                        expanded = expandedProfileId == profile.id,
                        testing = testingProfileId == profile.id,
                        onToggleExpand = {
                            expandedProfileId = if (expandedProfileId == profile.id) null else profile.id
                        },
                        onSetCurrent = { quickSave(local.copy(currentProfileId = profile.id)) },
                        onSetImage = null,
                        onEdit = { editingProfile = profile },
                        onDelete = { pendingDeleteProfileId = profile.id },
                        onTest = {
                            testingProfileId = profile.id
                            scope.launch {
                                // testModelConnection 内部是 httpClient.execute() 阻塞调用，
                                // connectTimeout 30s，在 Main dispatcher 上会卡 UI 30 秒。
                                val err = withContext(Dispatchers.IO) {
                                    testModelConnection(profile)
                                }
                                testingProfileId = null
                                testResultOk = err == null
                                testResultText = err ?: "OK"
                            }
                        }
                    )
                }
                item { AddModelButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_chat_model"), onClick = { showAddModel = true }) }

                // 文生图模型单独一组：卡片上直接「设为生图模型」，不再另设下拉框
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.image_generation_model")) }
                if (imageProfiles.isEmpty()) {
                    item {
                        PocoCard {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.no_image_model_yet_add_one_to_enable_ai_image_generation"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                }
                items(imageProfiles, key = { it.id }) { profile ->
                    ModelProfileCard(
                        profile = profile,
                        isCurrent = false,
                        isImageSelected = profile.id == local.imageProfileId,
                        expanded = expandedProfileId == profile.id,
                        testing = testingProfileId == profile.id,
                        onToggleExpand = {
                            expandedProfileId = if (expandedProfileId == profile.id) null else profile.id
                        },
                        onSetCurrent = { },
                        onSetImage = {
                            // 再点一次已选中的 → 取消选择（不启用生图）
                            val newId = if (local.imageProfileId == profile.id) "" else profile.id
                            quickSave(local.copy(imageProfileId = newId))
                        },
                        onEdit = { editingProfile = profile },
                        onDelete = { pendingDeleteProfileId = profile.id },
                        onTest = {
                            testingProfileId = profile.id
                            scope.launch {
                                val err = withContext(Dispatchers.IO) {
                                    testModelConnection(profile)
                                }
                                testingProfileId = null
                                testResultOk = err == null
                                testResultText = err ?: "OK"
                            }
                        }
                    )
                }
                item { AddModelButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_image_model"), onClick = { showAddImageModel = true }) }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 会话摘要 / 子代理模型选择 ============
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            ModelPickerRow(
                                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_summary_model"),
                                desc = net.xinkong.furagent.shared.i18n.Localization.t("ui.on_first_open_each_day_compress_history_into_a_one_line_tag"),
                                profiles = chatProfiles,
                                selectedId = local.summaryProfileId,
                                emptyLabel = net.xinkong.furagent.shared.i18n.Localization.t("ui.disabled"),
                                onSelect = { quickSave(local.copy(summaryProfileId = it)) }
                            )
                            Spacer(Modifier.height(16.dp))
                            ModelPickerRow(
                                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.context_compaction_model"),
                                desc = net.xinkong.furagent.shared.i18n.Localization.t("ui.model_used_to_compress_older_conversations_into_fact_summari"),
                                profiles = chatProfiles,
                                selectedId = local.compactProfileId,
                                emptyLabel = net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_summary_model"),
                                onSelect = { quickSave(local.copy(compactProfileId = it)) }
                            )
                            Spacer(Modifier.height(16.dp))
                            ModelPickerRow(
                                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.sub_agent_model"),
                                desc = net.xinkong.furagent.shared.i18n.Localization.t("ui.model_used_when_ai_dispatches_sub_agents_run_sub_session"),
                                profiles = chatProfiles,
                                selectedId = local.subAgentProfileId,
                                emptyLabel = net.xinkong.furagent.shared.i18n.Localization.t("ui.follow_main_model"),
                                onSelect = { quickSave(local.copy(subAgentProfileId = it)) }
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                }  // isVisible("model")

                // ============ 对话 ============
                if (isVisible("agent")) {
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation")) }
                // Max context turns stays as an internal fallback for old sessions.
                // Context token limit (below) is the user-facing control.
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.max_tool_call_rounds"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.higher_values_let_ai_complete_more_steps_in_a_row_but_consum"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                var loopsInput by remember {
                                    mutableStateOf(local.maxToolCallLoops.toString())
                                }
                                LaunchedEffect(local.maxToolCallLoops) {
                                    if (loopsInput != local.maxToolCallLoops.toString()) {
                                        loopsInput = local.maxToolCallLoops.toString()
                                    }
                                }
                                OutlinedTextField(
                                    value = loopsInput,
                                    onValueChange = { s ->
                                        loopsInput = s.filter { it.isDigit() }.take(10)
                                        val v = loopsInput.toIntOrNull()
                                        if (v != null && v >= 1) {
                                            quickSave(local.copy(maxToolCallLoops = v))
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(AppRadius.SM),
                                    modifier = Modifier.width(120.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                                    )
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "当前：${local.maxToolCallLoops} 轮",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.context_token_limit_thousands_beyond_this_oldest_tool_proces"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                var budgetInput by remember {
                                    mutableStateOf(local.contextTokenBudgetK.toString())
                                }
                                LaunchedEffect(local.contextTokenBudgetK) {
                                    if (budgetInput != local.contextTokenBudgetK.toString()) {
                                        budgetInput = local.contextTokenBudgetK.toString()
                                    }
                                }
                                OutlinedTextField(
                                    value = budgetInput,
                                    onValueChange = { s ->
                                        budgetInput = s.filter { it.isDigit() }.take(6)
                                        val v = budgetInput.toIntOrNull()
                                        if (v != null) {
                                            quickSave(local.copy(contextTokenBudgetK = v))
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(AppRadius.SM),
                                    modifier = Modifier.width(120.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                                    )
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "当前：${local.contextTokenBudgetK} 千 token",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                }  // isVisible("agent")

                // ============ 安全确认（与桌面端对齐） ============
                if (isVisible("security")) {
                item {
                    PocoCard {
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_deleting_files"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_on_ai_delete"),
                            checked = local.requireConfirmDelete
                        ) { quickSave(local.copy(requireConfirmDelete = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_writing_files"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_on_overwrite_append"),
                            checked = local.requireConfirmWrite
                        ) { quickSave(local.copy(requireConfirmWrite = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_shell_commands"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_on_system_commands"),
                            checked = local.requireConfirmShell
                        ) { quickSave(local.copy(requireConfirmShell = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_python_execution"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_before_running_code_scripts_or_creating_deleting_scri"),
                            checked = local.requireConfirmPython
                        ) { quickSave(local.copy(requireConfirmPython = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_screen_actions"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_on_every_tap_swipe_input_system_key_enabling_interrup"),
                            checked = local.requireConfirmUiAction
                        ) { quickSave(local.copy(requireConfirmUiAction = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_before_remote_calls"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.prompt_when_phone_calls_pc_tools_or_pc_calls_phone_write_exe"),
                            checked = local.requireConfirmRemoteCall
                        ) { quickSave(local.copy(requireConfirmRemoteCall = it)) }
                        PocoDivider(startIndent = 16.dp)
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.include_tool_calls"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.by_default_exports_include_tool_calls_results_turn_off_for_c"),
                            checked = local.exportIncludeToolCalls
                        ) { quickSave(local.copy(exportIncludeToolCalls = it)) }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                }  // isVisible("security")

                // ============ 图片压缩 ============
                if (isVisible("image")) {
                item {
                    PocoCard {
                        PocoSwitchRow(
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_compress_before_sending"),
                            subtitle = net.xinkong.furagent.shared.i18n.Localization.t("ui.downscale_and_lower_jpeg_quality_to_significantly_cut_token"),
                            checked = local.imageCompress
                        ) { quickSave(local.copy(imageCompress = it)) }
                        PocoDivider(startIndent = 16.dp)
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t(
                                    "ui.compression_quality", local.imageCompressQuality
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (local.imageCompress)
                                    MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                            Spacer(Modifier.height(4.dp))
                            GradientSlider(
                                value = local.imageCompressQuality.toFloat(),
                                onValueChange = { v ->
                                    quickSave(local.copy(imageCompressQuality = v.toInt()))
                                },
                                valueRange = 30f..100f,
                                enabled = local.imageCompress
                            )
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.30_blurry_saves_tokens_100_high_quality_but_expensive"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(14.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t(
                                    "ui.max_edge_limit", local.imageCompressMaxDim
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (local.imageCompress)
                                    MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                            Spacer(Modifier.height(4.dp))
                            GradientSlider(
                                value = local.imageCompressMaxDim.toFloat(),
                                onValueChange = { v ->
                                    val aligned = ((v / 64).toInt() * 64).coerceIn(320, 4096)
                                    quickSave(local.copy(imageCompressMaxDim = aligned))
                                },
                                valueRange = 320f..4096f,
                                enabled = local.imageCompress
                            )
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.320_minimal_1280_balanced_4096_original"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                }  // isVisible("image")
                // ============ 通知 ============
                if (isVisible("notification")) {
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.notifications_voice")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp).animateContentSize()) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_call_notification_mode"),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "关闭：不发工具通知。\n" +
                                        "普通：每次工具调用发一条独立通知。\n" +
                                        net.xinkong.furagent.shared.i18n.Localization.t("ui.live_notification_use_an_ongoing_notification_to_show_the_cu"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NotifyModeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.close"), "off", local.notificationMode) {
                                    quickSave(local.copy(notificationMode = it))
                                }
                                NotifyModeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.normal"), "normal", local.notificationMode) {
                                    quickSave(local.copy(notificationMode = it))
                                }
                                NotifyModeOption(net.xinkong.furagent.shared.i18n.Localization.t("ui.live_notification"), "live", local.notificationMode) {
                                    quickSave(local.copy(notificationMode = it))
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.tip_devices_below_android_16_automatically_fall_back_to_a_no"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 语音 ============
                item {
                    PocoCard {
                        PocoSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_read_ai_replies_aloud"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.after_each_ai_reply_read_it_aloud_with_tts_works_in_the_back"),
                            local.autoSpeakReplies
                        ) { quickSave(local.copy(autoSpeakReplies = it)) }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
                }  // isVisible("notification")

                // ============ 新功能 ============
                // 「底部状态栏」「修改文件列表」已移除开关：功能强制常开；
                // 「AI 建议新对话」已废弃（由子代理 run_sub_session 取代）；
                // 「修改历史」入口已移到聊天页底栏。
                if (isVisible("new_features")) {
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.new_feature")) }
                item {
                    PocoCard {
                        PocoSwitchRow(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.pre_write_backup_restore"),
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_archive_before_overwriting_a_file_one_click_restore_fro"),
                            local.fileBackupEnabled
                        ) { quickSave(local.copy(fileBackupEnabled = it)) }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                }  // isVisible("new_features")

                // ============ 关于我们 ============
                // 与桌面端 SettingsPage 的「关于我们」分组结构对齐：
                // 标题（有更新时点红点）→ 产品名 + 版本状态 → 分隔线 → 按钮行
                item {
                    Row(
                        modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            net.xinkong.furagent.shared.i18n.Localization.t("ui.about_us"),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.3.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                        )
                        if (hasUpdate) {
                            Spacer(Modifier.width(6.dp))
                            // 小红点：检测到新版本时提示
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .background(MaterialTheme.colorScheme.error, CircleShape)
                            )
                        }
                    }
                }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                "FurAgent v$appVersion",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (hasUpdate) net.xinkong.furagent.shared.i18n.Localization.t("ui.a_new_version_is_available_tap_the_button_below_to_view") else net.xinkong.furagent.shared.i18n.Localization.t("ui.already_the_latest_version"),
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = if (hasUpdate) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Spacer(Modifier.height(12.dp))
                            // 按钮行：有更新时主按钮直接下安装包
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (hasUpdate) {
                                    Button(
                                        onClick = onDownloadUpdate,
                                        shape = RoundedCornerShape(AppRadius.SM)
                                    ) {
                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.download_update"))
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        openUrlSafely(
                                            context,
                                            UpdateChecker.QQ_GROUP_URL,
                                            net.xinkong.furagent.shared.i18n.Localization.t("ui.qq_group")
                                        )
                                    },
                                    shape = RoundedCornerShape(AppRadius.SM)
                                ) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.qq_group"))
                                }
                                OutlinedButton(
                                    onClick = {
                                        openUrlSafely(
                                            context,
                                            if (hasUpdate) UpdateChecker.RELEASES_URL
                                            else UpdateChecker.PROJECT_URL,
                                            if (hasUpdate) net.xinkong.furagent.shared.i18n.Localization.t("ui.update_page") else "GitHub"
                                        )
                                    },
                                    shape = RoundedCornerShape(AppRadius.SM)
                                ) {
                                    Text(if (hasUpdate) net.xinkong.furagent.shared.i18n.Localization.t("ui.update_page") else "GitHub")
                                }
                                OutlinedButton(
                                    onClick = onCheckUpdate,
                                    shape = RoundedCornerShape(AppRadius.SM)
                                ) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.check_for_updates"))
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }

                // ============ 高级（分组可见性，此分组自身不可隐藏） ============
                item { PocoGroupTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.advanced")) }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.when_checked_the_group_is_hidden_above_this_group_itself_can"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (local.hiddenSettings.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                OutlinedButton(
                                    onClick = {
                                        quickSave(local.copy(hiddenSettings = emptySet()))
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(AppRadius.SM)
                                ) {
                                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.show_all"))
                                }
                            }
                        }
                    }
                }
                HIDDEN_GROUPS.forEach { (key, labelKey) ->
                    item(key = "hidden_group_$key") {
                        PocoCard {
                            PocoSwitchRow(
                                title = net.xinkong.furagent.shared.i18n.Localization.t(labelKey),
                                subtitle = null,
                                checked = key in local.hiddenSettings
                            ) { checked ->
                                val newSet = if (checked) {
                                    local.hiddenSettings + key
                                } else {
                                    local.hiddenSettings - key
                                }
                                quickSave(local.copy(hiddenSettings = newSet))
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(32.dp)) }
            }
        }
    }
}

// 主题选项

@Composable
private fun RowScope.ThemeOption(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    val selected = current == value
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        shape = RoundedCornerShape(AppRadius.SM),
        modifier = Modifier.weight(1f).clickable { onChange(value) }
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                fontSize = 14.sp
            )
        }
    }
}

// 通知模式选项

@Composable
private fun RowScope.NotifyModeOption(
    label: String, value: String, current: String, onChange: (String) -> Unit
) {
    val selected = current == value
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        shape = RoundedCornerShape(AppRadius.SM),
        modifier = Modifier.weight(1f).clickable { onChange(value) }
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                fontSize = 12.sp,
                maxLines = 2
            )
        }
    }
}

// 添加模型按钮

@Composable
private fun AddModelButton(text: String = net.xinkong.furagent.shared.i18n.Localization.t("ui.add_custom_model"), onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.5f, stiffness = 600f),
        label = "addBtnScale"
    )
    Surface(
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
        shape = RoundedCornerShape(AppRadius.MD),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "+",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

// 模型卡片

// UI 统一 用 PocoCard 承载，不再手写 GlassShadow + Surface。
// 选中态用 primary 描边 + primary 半透明底。

@Composable
private fun ModelProfileCard(
    profile: ModelProfile,
    isCurrent: Boolean,
    /** 文生图模型是否被选为当前生图模型（仅 kind=="image" 时有意义）。 */
    isImageSelected: Boolean,
    expanded: Boolean,
    testing: Boolean,
    onToggleExpand: () -> Unit,
    onSetCurrent: () -> Unit,
    /** 设为生图模型； 表示该卡片不提供此操作（对话模型）。 */
    onSetImage: (() -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit
) {
    // 批次 22 UI 收口 用 PocoCard(selectedBorder) 替代「外层 Box 描边 + 内层 PocoCard」双层结构。
    PocoCard(selectedBorder = isCurrent || isImageSelected) {
        Column(
            modifier = Modifier
                .padding(12.dp)
                .animateContentSize(
                    animationSpec = spring(
                        dampingRatio = 0.75f,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { onToggleExpand() },
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = isCurrent || isImageSelected,
                    onClick = {
                        // 对话模型 → 设为当前对话模型；生图模型 → 切换生图选中状态
                        if (onSetImage != null) onSetImage() else onSetCurrent()
                    },
                    enabled = true,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = MaterialTheme.colorScheme.primary
                    )
                )
                Spacer(Modifier.width(4.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            profile.name.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.unnamed") },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (profile.kind == "image") {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.18f),
                                shape = RoundedCornerShape(AppRadius.TINY)
                            ) {
                                Text(
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.image_generation"),
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        when {
                            profile.apiKey.isBlank() -> net.xinkong.furagent.shared.i18n.Localization.t("ui.no_api_key_configured")
                            isCurrent -> net.xinkong.furagent.shared.i18n.Localization.t("ui.currently_in_use")
                            isImageSelected -> net.xinkong.furagent.shared.i18n.Localization.t("ui.current_image_model")
                            else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.configured")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (profile.apiKey.isBlank()) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 180f else 0f,
                    animationSpec = spring(dampingRatio = 0.7f, stiffness = 400f),
                    label = "profileArrow"
                )
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .graphicsLayer { rotationZ = rotation }
                )
            }
            if (expanded) {
                Spacer(Modifier.height(12.dp))
                InfoRow("API Key", maskKey(profile.apiKey))
                Spacer(Modifier.height(6.dp))
                InfoRow("Base URL", profile.baseUrl.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("common.not_set") })
                Spacer(Modifier.height(6.dp))
                InfoRow("Model", profile.model.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("common.not_set") })
                Spacer(Modifier.height(6.dp))
                InfoRow(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.disable_deep_thinking"),
                    if (profile.supportsDisableThinking) net.xinkong.furagent.shared.i18n.Localization.t("ui.supported") else net.xinkong.furagent.shared.i18n.Localization.t("ui.not_supported")
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onEdit,
                        shape = RoundedCornerShape(AppRadius.SM),
                        modifier = Modifier.weight(1f)
                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.edit")) }
                    OutlinedButton(
                        onClick = onDelete,
                        shape = RoundedCornerShape(AppRadius.SM),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.weight(1f)
                    ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("common.delete")) }
                }
            }
        }
    }
}

/**
 * 模型选择行：左侧标题 + 说明，右侧下拉按钮。
 *
 * 会话摘要模型 / 子代理模型共用这个组件，避免两段几乎一样的代码。
 * [emptyLabel] 是「不选」时的显示文案（如「不启用」「跟随主模型」）。
 */
@Composable
private fun ModelPickerRow(
    title: String,
    desc: String,
    profiles: List<ModelProfile>,
    selectedId: String,
    emptyLabel: String,
    onSelect: (String) -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val selectedName = profiles.firstOrNull { it.id == selectedId }?.name
        ?: emptyLabel
    Column {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(4.dp))
        Text(
            desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))
        Box {
            OutlinedButton(
                onClick = { menuOpen = true },
                shape = RoundedCornerShape(AppRadius.SM)
            ) {
                Text(selectedName)
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null)
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false }
            ) {
                DropdownMenuItem(
                    text = { Text(emptyLabel) },
                    onClick = {
                        menuOpen = false
                        onSelect("")
                    }
                )
                profiles.forEach { p ->
                    DropdownMenuItem(
                        text = { Text(p.name.ifBlank { net.xinkong.furagent.shared.i18n.Localization.t("ui.unnamed") }) },
                        onClick = {
                            menuOpen = false
                            onSelect(p.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun maskKey(key: String): String {
    if (key.isBlank()) return net.xinkong.furagent.shared.i18n.Localization.t("common.not_set")
    if (key.length <= 8) return ".".repeat(key.length)
    return key.take(4) + ".".repeat((key.length - 8).coerceAtMost(20)) + key.takeLast(4)
}

// 修改历史 + 一键回档（已移到聊天页 MainActivity 底栏）
