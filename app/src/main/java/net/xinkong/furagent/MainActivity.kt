@file:OptIn(FlowPreview::class)
package net.xinkong.furagent

import net.xinkong.furagent.shared.ui.furSpec
import net.xinkong.furagent.data.appPrefs

import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.data.SessionMeta
import net.xinkong.furagent.shared.data.Session
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.ui.GlassDragHandle

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.xinkong.furagent.bridge.AndroidHttpFileServer
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.AgentRunner
import net.xinkong.furagent.core.ConfirmationBroker
import net.xinkong.furagent.core.SessionSummarizer
import net.xinkong.furagent.core.mcp.McpManager
import net.xinkong.furagent.data.*
import net.xinkong.furagent.service.FloatingService
import net.xinkong.furagent.shared.ContextUsageStore
import net.xinkong.furagent.shared.data.deleteMessagePair
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.ContextUsageChip
import net.xinkong.furagent.shared.ui.ContextUsagePanelContent
import net.xinkong.furagent.shared.ui.TaskProgressBanner
import net.xinkong.furagent.shared.ui.LocalReducedMotion
import net.xinkong.furagent.shared.ui.Motion
import net.xinkong.furagent.shared.update.UpdateChecker
import net.xinkong.furagent.shared.update.UpdateInfo
import net.xinkong.furagent.shared.util.ChatListItem
import net.xinkong.furagent.shared.util.SessionAnalytics
import net.xinkong.furagent.shared.util.buildChatItems
import net.xinkong.furagent.system.*
import net.xinkong.furagent.tools.SDCARD_PATH
import net.xinkong.furagent.tools.ToolRegistry
import net.xinkong.furagent.tools.ToolRegistry.SubSessionProgress
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.pages.*
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.ui.theme.FurAgentTheme
import org.json.JSONObject
import java.io.File
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "MainActivity"

/**
 * 整屏 Page 列表。点击后盖在聊天界面之上，系统返回键或左上角返回按钮可关闭。
 */
enum class AppPage {
    MEMORY,
    DIARY,
    KNOWLEDGE,
    FEATURES,
    SETTINGS,
    ADVANCED_SETTINGS,
    LOG,
    PERMISSIONS,
    ENHANCEMENTS,
    SESSIONS,
    SCHEDULES,
    PC_HUB,
    ENV_STORE,
    WEBVIEW,
    HISTORY
}

/** 修改文件按扩展名分发：这些走内置文本阅读器（其余未知扩展交给系统打开）。 */
private val TEXT_FILE_EXTS = setOf(
    "txt", "md", "kt", "java", "js", "jsx", "ts", "tsx", "json", "xml", "yaml", "yml",
    "toml", "ini", "conf", "cfg", "log", "csv", "tsv", "sql", "sh", "bash", "zsh",
    "css", "scss", "gradle", "properties", "pro", "env", "gitignore", "lua", "c", "h",
    "cpp", "hpp", "go", "rs", "rb", "php", "vue", "bat", "ps1", "dockerfile"
)

class MainActivity : ComponentActivity() {


    private val themeState = mutableStateOf("system")

    private val shizukuReceivedListener = rikka.shizuku.Shizuku.OnBinderReceivedListener {
        AgentLogger.log("SYS", "Shizuku 已连接")
    }
    private val shizukuDeadListener = rikka.shizuku.Shizuku.OnBinderDeadListener {
        AgentLogger.log("SYS", "Shizuku 已断开")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AgentLogger.init(applicationContext)
        // 设备根密钥先于任何凭据读写初始化
        net.xinkong.furagent.security.AndroidDeviceKey.install(applicationContext)
        McpManager.init(applicationContext)
        // 注入 Context 给 shared 模块的 WebView 渲染器（网页抓取用）
        net.xinkong.furagent.shared.util.AndroidContextHolder.init(applicationContext)
        // i18n：shared 的 composeResources 不会打进 APK，改用 app assets 里的语言包
        net.xinkong.furagent.shared.i18n.Localization.setResourceReader { path ->
            try { applicationContext.assets.open(path).use { it.readBytes() } }
            catch (e: Exception) { null }
        }

        net.xinkong.furagent.shared.tools.ToolLogger.setHook { tag, msg ->
            AgentLogger.log(tag, msg)
        }

        // 自定义脚本 安装安卓端脚本运行时（Chaquopy 内嵌 CPython）
        try {
            net.xinkong.furagent.shared.skill.SkillStore.install(
                net.xinkong.furagent.tools.AndroidSkillRuntime(applicationContext)
            )
            // ensureExample 会调 Python 解析脚本，首次启动 Chaquopy 要解压运行时，
            // 放主线程会卡顿甚至 ANR。改到后台线程异步执行。
            Thread {
                try {
                    net.xinkong.furagent.shared.skill.SkillStore.ensureExample()
                } catch (e: Throwable) {
                    AgentLogger.log("Skill", "创建示例脚本失败：${e.describe}")
                }
            }.start()
        } catch (e: Throwable) {
            AgentLogger.log("Skill", "初始化脚本运行时失败：${e.describe}")
        }

        // 启动项：按用户配置执行内置脚本 / 命令 / 外部脚本（异步，不阻塞 UI）
        try {
            net.xinkong.furagent.startup.AndroidStartupRunner.init(applicationContext)
            net.xinkong.furagent.startup.AndroidStartupRunner.onAppStart()
        } catch (e: Throwable) {
            AgentLogger.log("Startup", "启动项执行失败：${e.describe}")
        }

        setupGlobalCrashHandler()
        enableEdgeToEdge()
        val prefs = appPrefs()
        themeState.value = prefs.getString("theme_mode", "system") ?: "system"

        TokenStats.init(applicationContext)
        SpeechHelper.init(applicationContext)
        NotificationSyncSettings.init(applicationContext)

        try {
            val settings = SettingsStore.load(prefs)
            AndroidHttpFileServer.setReceiveDir(settings.pcReceiveDir)
            AndroidHttpFileServer.setFileReceivedCallback { path ->
                try {
                    val file = File(path)
                    // 带 PendingIntent 打开文件，点击通知直接打开
                    NotificationHelper.showFileReceivedNotification(
                        applicationContext, file
                    )
                } catch (e: Exception) {
                    AgentLogger.log(
                        "BRIDGE",
                        "接收文件通知失败（$path）：${e.describe}"
                    )
                }
            }
            // HTTP 文件服务现在随 BridgeService 生命周期；这里只确保已启动（幂等），
            // 页面退出但服务存活时文件推送不会中断。
            val hp = AndroidHttpFileServer.ensureStarted()
            AgentLogger.log("BRIDGE", "本地 HTTP 文件服务端口：$hp")
        } catch (e: Exception) {
            AgentLogger.log("ERR", "启动本地 HTTP 服务失败：${e.message}")
        }

        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(shizukuReceivedListener)
            rikka.shizuku.Shizuku.addBinderDeadListener(shizukuDeadListener)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "注册 Shizuku 监听器失败：${e.describe}"
            )
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2001)
                } catch (e: Exception) {
                    AgentLogger.log(
                        "SYS",
                        "请求通知权限失败：${e.describe}"
                    )
                }
            }
        }

        // Android 17（API 37）本地网络保护：在建立桥接连接之前申请。
        // 低版本（< 37）恒视为已授权，不会弹窗。
        if (LocalNetworkPermission.isRequired() && !LocalNetworkPermission.isGranted(this)) {
            LocalNetworkPermission.ensure(this)
        }

        // 冷启动时从文件管理器“分享”文件进来：先接住 intent，Composable 组合后再消费。
        if (SharedFileBus.isShareIntent(intent)) {
            val uris = SharedFileBus.urisFrom(intent)
            if (uris.isNotEmpty()) {
                lifecycleScope.launch {
                    SharedFileBus.receive(applicationContext, uris)
                }
            }
        }

        setContent {
            FurAgentTheme(themeMode = themeState.value) {
                GlassBackground {
                    FurAgentMainScreen(
                        onThemeModeChanged = { newMode ->
                            themeState.value = newMode
                            prefs.edit { putString("theme_mode", newMode) }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            FloatingService.setBallVisible(false)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "设置悬浮球可见性失败（onResume）：${e.describe}"
            )
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            // 会话文件写盘节流 500ms，退到后台时请求立即落盘。
            // 不能用 flushPending（内部 latch.await(3s) 会阻塞主线程，ANR 风险）；
            // requestFlush 只投递任务到后台 HandlerThread，不等待完成。
            SessionStore.requestFlush(applicationContext)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "flushPending 失败（onPause）：${e.describe}"
            )
        }
        try {
            if (FloatingService.isRunning) FloatingService.setBallVisible(true)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "设置悬浮球可见性失败（onPause）：${e.describe}"
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (SharedFileBus.isShareIntent(intent)) {
            val uris = SharedFileBus.urisFrom(intent)
            if (uris.isNotEmpty()) {
                lifecycleScope.launch {
                    SharedFileBus.receive(applicationContext, uris)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            SpeechHelper.shutdown()
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "关闭 TTS 失败：${e.describe}"
            )
        }
        try {
            SpeechRecognitionHelper.destroy()
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "关闭语音识别失败：${e.describe}"
            )
        }
        // 这些是进程级长生命周期资源，不能在 Activity 销毁时关闭：
        //  - HTTP 文件服务由 BridgeService 生命周期管理，页面退出但服务还在时关闭会导致文件推送失败；
        //  - MCP 只断开连接，保留单例 scope，后台 Agent 轮次仍需调用 MCP 工具；
        //  - 会话写盘线程随进程存活，提前 quit 会丢掉队列里 pending 的写入。
        try {
            McpManager.stopAll()
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "停止 MCP 连接失败：${e.describe}"
            )
        }
        try {
            rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuReceivedListener)
            rikka.shizuku.Shizuku.removeBinderDeadListener(shizukuDeadListener)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "移除 Shizuku 监听器失败：${e.describe}"
            )
        }
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        // 麦克风权限：授权成功后置标志，由 Composable 侧 LaunchedEffect 感知并重试。
        // 这里不能直接调 startVoiceInput()——那是 Composable 内的局部函数，作用域不可达。
        if (requestCode == 3001) {
            val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            AgentLogger.log("SYS", "RECORD_AUDIO 授权结果：$granted")
            SpeechRecognitionHelper.permissionGranted = granted
            if (!granted) {
                notifyToast(this, net.xinkong.furagent.shared.i18n.Localization.t("voice.permission_needed"))
            }
            return
        }

        // POST_NOTIFICATIONS 的请求码是 2001（见 onCreate），
        // 旧实现只处理了本地网络（2002），漏掉通知权限的授权结果。
        if (requestCode == 2001) {
            val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            AgentLogger.log("SYS", "POST_NOTIFICATIONS 授权结果：$granted")
            if (!granted) {
                notifyToast(this, net.xinkong.furagent.shared.i18n.Localization.t("ui.notification_permission_not_granted_reminders_and_live_notif"))
            }
            return
        }

        if (requestCode == LocalNetworkPermission.REQUEST_CODE) {
            val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            AgentLogger.log("SYS", "ACCESS_LOCAL_NETWORK 授权结果：$granted")
            if (granted) {
                // 授权后立即重连桥接，避免等下一次退避重试
                try {
                    val prefs = appPrefs()
                    val s = SettingsStore.load(prefs)
                    if (s.pcBridgeEnabled && s.pcBridgeHost.isNotBlank()) {
                        net.xinkong.furagent.service.BridgeService.start(this)
                    }
                } catch (e: Exception) {
                    AgentLogger.log(
                        "SYS",
                        "授权后重连桥接失败：${e.describe}"
                    )
                }
            } else {
                notifyToast(this, net.xinkong.furagent.shared.i18n.Localization.t("ui.local_network_permission_not_granted_cannot_connect_to_pc_or"))
            }
        }
    }

    private fun setupGlobalCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stackTrace = Log.getStackTraceString(throwable)
                CrashStore.save(this, stackTrace)
                AgentLogger.log("CRASH", stackTrace)
            } catch (e: Exception) {
                try {
                    Log.e(TAG, "崩溃处理器记录失败：${e.describe}")
                } catch (_: Throwable) { }
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}

// 图片压缩
private object ImageCompressor {
    suspend fun compress(src: File, quality: Int, maxDim: Int = 1280): File? =
        withContext(Dispatchers.IO) {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(src.absolutePath, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return@withContext null

                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
                    sample *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeFile(src.absolutePath, decodeOpts)
                    ?: return@withContext null

                // 临时文件落点统一 /sdcard/FurAgent/temp/，不污染用户图片目录。
                // 此处 ImageCompressor 是文件级 object、无 Context 参数，故直接用常量路径。
                val tmpDir = File(SDCARD_PATH, "FurAgent/temp").apply { if (!exists()) mkdirs() }
                val baseName = src.nameWithoutExtension.ifBlank { "img" }
                val dst = File(tmpDir, "furagent_cmp_${System.currentTimeMillis()}_$baseName.jpg")
                dst.outputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 100), out)
                }
                bmp.recycle()
                if (dst.exists() && dst.length() > 0) dst else null
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "压缩图片失败（${src.absolutePath}）：${e.describe}"
                )
                null
            }
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FurAgentMainScreen(onThemeModeChanged: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.appPrefs() }
    val listState = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val sendMutex = remember { Mutex() }
    // 生成中排队的用户输入：会话id + 内容 + 图片路径。当前回复生成完再逐条发送，
    // 用户在 AI 回复途中补充的话不被丢弃，且能改变后续生成方向。
    // 带会话 id：即时显示只显示当前会话的排队消息，切会话不串台。
    var queuedInputs by remember { mutableStateOf<List<Triple<String, String, List<String>>>>(emptyList()) }

    val density = LocalDensity.current
    // 底部留白 = 输入框实测高度 + 8dp 余量（键盘由外层 imePadding 统一处理）
    var inputBarHeightPx by remember { mutableIntStateOf(0) }
    val inputBarHeightDp = with(density) { inputBarHeightPx.toDp() }

    val agentSnapshot by AgentRunner.snapshot.debounce(32.milliseconds).collectAsState(initial = AgentRunner.snapshot.value)

    var currentSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    // 子会话不渲染输入框，不能沿用上个会话残留的实测高度，否则底部多出一大块空白。
    val isSubSessionNow = currentSessionId?.startsWith("sub_") == true
    val dynamicBottomPadding = if (isSubSessionNow) 12.dp else inputBarHeightDp + 8.dp
    var chatHistory by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    var sessionList by remember { mutableStateOf<List<SessionMeta>>(emptyList()) }
    /** 新建会话时暂存的分组归属：空会话不落盘，等首次 persist 时写入。 */
    var pendingNewGroupId by remember { mutableStateOf("") }
    var userInput by rememberSaveable { mutableStateOf("") }
    // 会话隔离 输入框草稿按会话保存：切走存盘、切回恢复
    val draftPrefs = remember {
        context.getSharedPreferences("session_drafts", Context.MODE_PRIVATE)
    }
    fun readDraft(id: String): String = draftPrefs.getString("d_$id", "") ?: ""
    fun writeDraft(id: String, text: String) {
        draftPrefs.edit().putString("d_$id", text).apply()
    }

    // 草稿归属者：知道当前 userInput 属于哪个会话
    var draftOwner by remember { mutableStateOf(currentSessionId) }
    // 会话切换：旧会话的输入存回它自己，再取新会话的草稿。
    // 监听 currentSessionId 而非改每个调用点，新增切换入口也不会漏。
    LaunchedEffect(currentSessionId) {
        val prev = draftOwner
        if (prev == currentSessionId) return@LaunchedEffect
        prev?.let { writeDraft(it, userInput) }
        draftOwner = currentSessionId
        userInput = currentSessionId?.let { readDraft(it) } ?: ""
    }
    // 输入后防抖落盘：直接杀进程也不丢草稿
    LaunchedEffect(userInput, currentSessionId) {
        delay(400.milliseconds)
        // 只写回「自己的」会话，避免切换瞬间串味
        if (draftOwner == currentSessionId) {
            currentSessionId?.let { writeDraft(it, userInput) }
        }
    }
    var isSwitchingSession by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    val isLoading = agentSnapshot.isRunning && agentSnapshot.sessionId == currentSessionId
    val streamingText = if (agentSnapshot.sessionId == currentSessionId) agentSnapshot.streaming else ""
    val currentReasoning = if (agentSnapshot.sessionId == currentSessionId) agentSnapshot.reasoning else ""
    val currentThinking = if (agentSnapshot.sessionId == currentSessionId) agentSnapshot.thinking else ""
    // 错误状态 API 错误（如「HTTP 429 · 用量配额已用尽」），渲染成状态小气泡
    val currentError = if (agentSnapshot.sessionId == currentSessionId) agentSnapshot.error else ""

    // 整屏 Page 导航
    // 短交互（更多功能面板、关于）保留 boolean。
    var currentPage by rememberSaveable { mutableStateOf<AppPage?>(null) }
    // 检查更新结果。 = 还没查完 / 查失败，此时不显示红点也不改按钮文案。
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var showMorePanel by rememberSaveable { mutableStateOf(false) }
    var showCtxPanel by rememberSaveable { mutableStateOf(false) }
    val ctxUsage by ContextUsageStore.state.collectAsState()
    // 会话专用提示词弹窗
    var showSessionPrompt by remember { mutableStateOf(false) }


    var maxTurns by remember { mutableIntStateOf(prefs.getInt("max_turns", 20)) }

    // 启动时静默检查更新：后台 IO 线程跑，失败不打扰用户。
    // 结果只用来点亮设置页红点、改「关于我们」里的 GitHub 按钮文案。
    LaunchedEffect(Unit) {
        val ver = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
        if (ver.isNotBlank()) {
            UpdateChecker.check(ver, UpdateChecker.Platform.ANDROID).onSuccess { updateInfo = it }
        }
    }
    // 会话摘要：启动时异步跑一次（不阻塞 UI）。
    // 未配置摘要模型时内部直接返回；脏标记保证只有新消息的会话才会重新摘要。
    LaunchedEffect(Unit) {
        SessionSummarizer.runOnStartup(context, SettingsStore.load(prefs))
    }
    // 临时文件清理：启动时异步跑一次（默认保留 7 天）。
    // 截图按聊天引用豁免——消息还在就留，会话删了没人引用才清。
    LaunchedEffect(Unit) {
        // 清理会扫描全部会话正文，整段移出 UI 线程。
        withContext(Dispatchers.IO) {
            net.xinkong.furagent.tools.AndroidTempCleaner.cleanupOnStartup(context)
        }
    }
    var crashInfo by remember { mutableStateOf(CrashStore.load(context)) }
    var selectedMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    // 聊天页右上角「云端能力」入口（ASR/TTS/OCR 配置弹窗）
    var showCloudMedia by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(SettingsStore.load(prefs)) }
    var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "system") ?: "system") }

    // AI 通过 settings 工具改了 SharedPreferences 后刷新本页 state 与运行时副本，
    // 否则用户看到的还是旧值、后续对话也可能用旧设置。
    LaunchedEffect(Unit) {
        net.xinkong.furagent.core.SettingsRefreshBus.events.collect {
            settings = SettingsStore.load(prefs)
            maxTurns = prefs.getInt("max_turns", 20)
            try {
                AndroidHttpFileServer.setReceiveDir(settings.pcReceiveDir)
            } catch (_: Exception) { }
        }
    }
    // 与桌面端一致：后台同步 / AI 工具改了会话、记忆等数据后重读 UI state。
    // 以前只有磁盘变了、Compose state 没更新，用户以为同步没生效。
    LaunchedEffect(Unit) {
        net.xinkong.furagent.core.UiRefreshBus.events.collect { event ->
            when (event) {
                is net.xinkong.furagent.core.UiRefreshBus.RefreshEvent.Sessions -> {
                    sessionList = SessionStore.listHistory(context)
                    if (event.sessionId != null && event.sessionId == currentSessionId) {
                        SessionStore.load(context, event.sessionId)?.let { loaded ->
                            chatHistory = loaded.messages
                        }
                    }
                }
                net.xinkong.furagent.core.UiRefreshBus.RefreshEvent.Settings -> {
                    settings = SettingsStore.load(prefs)
                }
                else -> Unit // Memory/Diary/Knowledge 页面各自在进入时重新读取
            }
        }
    }
    var exportSessionId by remember { mutableStateOf<String?>(null) }
    var confirmRemember by remember { mutableStateOf(false) }
    var pendingImportJson by remember { mutableStateOf<String?>(null) }
    var pendingOverwriteJson by remember { mutableStateOf<String?>(null) }
    var pendingDeleteSessionId by remember { mutableStateOf<String?>(null) }
    var currentSessionCreatedAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var pendingPickedImages by remember { mutableStateOf<List<String>>(emptyList()) }
    var viewingImage by remember { mutableStateOf<String?>(null) }

    // 子会话出口 系统返回键：有 Page 就关 Page，在子会话里优先回母会话。
    // 编辑页优先级最高：asPage=true 的弹窗现在是真实页面，返回键先关它。
    val inSubSessionForBack = currentSessionId?.startsWith("sub_") == true
    BackHandler(enabled = net.xinkong.furagent.ui.EditorPageBus.current != null ||
            currentPage != null || inSubSessionForBack) {
        if (net.xinkong.furagent.ui.EditorPageBus.current != null) {
            net.xinkong.furagent.ui.EditorPageBus.close()
        } else if (currentPage != null) {
            currentPage = null
        } else {
            val back = SubSessionNavigator.originId
            if (back != null) {
                SubSessionNavigator.open?.invoke(back)
            } else {
                // 来路不明（进程重建 / 从子代理列表直进）：回最近一个主会话
                val main = sessionList.firstOrNull { !it.id.startsWith("sub_") }
                if (main != null) {
                    currentSessionId = main.id
                    chatHistory = SessionStore.load(context, main.id)?.messages ?: emptyList()
                    currentSessionCreatedAt = main.createdAt
                }
            }
        }
    }

    var autoChatMode by rememberSaveable { mutableStateOf(false) }
    var voiceTriggerCounter by remember { mutableIntStateOf(0) }
    var voiceFailStreak by remember { mutableIntStateOf(0) }
    var lastIsSpeaking by remember { mutableStateOf(false) }
    var ttsErrorShown by remember { mutableStateOf(false) }
    // 内嵌识别不可用时降级到系统界面，避免每轮重复提示
    var voiceFallbackToSystem by remember { mutableStateOf(false) }
    // 权限对话框结果（Activity 字段）→ Composable 状态，授权成功后重试本次语音输入
    var voicePermissionRetryState by remember { mutableStateOf(false) }

    var floatingOn by remember { mutableStateOf(FloatingService.isRunning) }

    val currentProfileValue = remember(settings.currentProfileId, settings.profiles) {
        settings.currentProfile()
    }
    val speechState by SpeechHelper.state.collectAsState()
    val isSpeaking = speechState.speaking

    // 同步权限回调结果（Activity 方法写全局标志 → Composable 轮询消费）
    LaunchedEffect(Unit) {
        while (true) {
            if (SpeechRecognitionHelper.permissionGranted && !voicePermissionRetryState) {
                SpeechRecognitionHelper.permissionGranted = false
                voicePermissionRetryState = true
            }
            delay(150.milliseconds)
        }
    }

    val chatItems = remember(chatHistory) { buildChatItems(chatHistory) }
    // 压缩进度：与「本轮执行异常已中断」同款灰色小胶囊，压缩全程显示。
    val compacting by ContextUsageStore.compacting.collectAsState()
    // 任务完成结果卡的数据源（remember 必须在 Composable 上下文，不能放 LazyListScope）
    val modifiedFiles = remember(chatHistory) { SessionAnalytics.collectModifiedFiles(chatHistory) }
    // 文件预览状态：修改文件卡片点击 → 按类型分发（html→内置浏览器 / 文本→阅读器 / py→执行器）
    // webViewerUrl 用 saveable：currentPage 是 rememberSaveable，旋转/进程恢复后
    // 若只有 URL 丢失，WEBVIEW 页会以空地址恢复成一张白屏
    var webViewerUrl by rememberSaveable { mutableStateOf("") }
    var fileTextPath by remember { mutableStateOf<String?>(null) }
    var filePyPath by remember { mutableStateOf<String?>(null) }
    fun openModifiedFile(path: String) {
        val ext = path.substringAfterLast('.', "").lowercase()
        when (ext) {
            "html", "htm" -> {
                webViewerUrl = path
                currentPage = AppPage.WEBVIEW
            }
            "py" -> filePyPath = path
            in TEXT_FILE_EXTS -> fileTextPath = path
            else -> openLocalFileOnAndroid(context, path)
        }
    }
    // 定时任务 AI 结果回流
    // TaskExecutionService 执行完 run_agent 后发广播，这里收到就把消息注入当前会话。
    // 旧代码只 sendBroadcast 没人接，导致「AI 在后台回了话，但打开 App 看不到」。
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val sid = intent?.getStringExtra("session_id").orEmpty()
                if (sid.isBlank()) return
                // 刷新侧栏会话列表（标题/时间/条数可能变了）
                sessionList = SessionStore.list(context)
                // 当前正开着这个会话：重新读盘注入，避免与后台写入竞争
                if (sid == currentSessionId) {
                    val loaded = SessionStore.load(context, sid)
                    if (loaded != null) {
                        chatHistory = loaded.messages
                        currentSessionCreatedAt = loaded.createdAt
                    }
                }
            }
        }
        val filter = android.content.IntentFilter(
            net.xinkong.furagent.service.TaskExecutionService.ACTION_SCHEDULED_AGENT_RESULT
        )
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { try { context.unregisterReceiver(receiver) } catch (_: Exception) { } }
    }

    // 子会话完成 → 主对话注入「子代理完成」通知（结果摘要回流）
    LaunchedEffect(Unit) {
        SubSessionProgress.events.collect { e ->
            // 对齐桌面端 originId 为空（桥接/悬浮窗发起、母会话已关）时
            // 以前直接丢弃，子代理结果彻底蒸发，主会话什么也收不到。
            // 现在回落到最近一个主会话，至少能看到结果。
            val target = e.originId.ifBlank {
                SessionStore.list(context).firstOrNull { it.parentId == null }?.id ?: ""
            }
            if (target.isBlank()) return@collect
            val decisionBlock = if (e.decisionRequests.isEmpty()) "" else
                "\n\n【子代理请求决策】以下问题由后台子代理升级给你（未打扰用户），请结合上下文决定并回复用户：\n" +
                        e.decisionRequests.joinToString("\n---\n")
            val notice = ChatMessage(
                role = "system",
                content = "【子代理完成】「${e.title}」（${e.subId}）已完成，共 ${e.msgCount} 条消息。\n" +
                        "结果摘要：\n${e.summary}$decisionBlock",
                type = "text",
                timestamp = System.currentTimeMillis()
            )
            if (currentSessionId == target) {
                // 子会话完成通知合并。
                // 如果主任务此刻正在跑（流式输出），不要直接改 chatHistory，
                // 避免和 AgentRunner 的 onHistoryChanged 发生覆盖冲突。
                if (isLoading) {
                    withContext(Dispatchers.IO) {
                        val s = SessionStore.load(context, target) ?: return@withContext
                        SessionStore.save(
                            context,
                            s.copy(
                                messages = s.messages + notice,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                } else {
                    chatHistory = chatHistory + notice
                    val title = sessionList.find { it.id == target }?.title ?: "对话"
                    val targetSession = withContext(Dispatchers.IO) { SessionStore.load(context, target) }
                    withContext(Dispatchers.IO) {
                        SessionStore.save(
                            context,
                            Session(
                                id = target,
                                title = title,
                                createdAt = currentSessionCreatedAt,
                                updatedAt = System.currentTimeMillis(),
                                messages = chatHistory,
                                parentId = targetSession?.parentId
                            )
                        )
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    val s = SessionStore.load(context, e.originId) ?: return@withContext
                    SessionStore.save(
                        context,
                        s.copy(
                            messages = s.messages + notice,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
    }

    // 子会话卡片/列表点击 → 无打断切入；进入子会话前记住来路，顶部「返回」可切回
    SubSessionNavigator.open = { id ->
        val enteringSub = id.startsWith("sub_")
        if (enteringSub && currentSessionId?.startsWith("sub_") != true) {
            SubSessionNavigator.originId = currentSessionId
        } else if (!enteringSub && currentSessionId?.startsWith("sub_") == true) {
            SubSessionNavigator.originId = null
        }
        isSwitchingSession = true
        ConfirmationBroker.clearSession()
        currentSessionId = id
        net.xinkong.furagent.shared.ContextUsageStore.resetForSession(id)
        net.xinkong.furagent.shared.ContextTraceStore.resetForSession(id)
        // 与 switchToSession 一致：让出一帧让占位符真正显示，读盘移到 IO。
        scope.launch {
            delay(16.milliseconds)
            val loaded = withContext(Dispatchers.IO) { SessionStore.load(context, id) }
            chatHistory = loaded?.messages ?: emptyList()
            currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
            isSwitchingSession = false
        }
    }

    // 首次运行引导
    // 两个独立标记，可分别跳过：权限引导 / 功能导览。
    var onboardingStage by remember {
        val permDone = prefs.getBoolean("onboarding_permissions_done", false)
        val guideDone = prefs.getBoolean("onboarding_guide_done", false)
        mutableStateOf(
            when {
                !permDone -> "permissions"
                !guideDone -> "guide"
                else -> "done"
            }
        )
    }

    LaunchedEffect(currentSessionId) {
        if (currentSessionId != null) {
            prefs.edit { putString("current_session_id", currentSessionId) }
            // 同步给 UI 层，供 History 页面过滤
            ToolRegistry.CurrentTaskSession.id = currentSessionId!!
        }
    }

    LaunchedEffect(agentSnapshot.sessionId, agentSnapshot.history) {
        if (agentSnapshot.sessionId.isNotBlank() &&
            agentSnapshot.sessionId == currentSessionId &&
            agentSnapshot.history.isNotEmpty()
        ) {
            chatHistory = agentSnapshot.history
        }
    }

    fun persist() {
        val id = currentSessionId ?: return
        // 空会话守卫：删光消息/重试回滚后 chatHistory 可能为空，
        // 此时若继续 save 会造出一条"新会话"空壳污染历史列表。
        val existing = SessionStore.load(context, id)
        if (!net.xinkong.furagent.shared.util.SessionHygiene.shouldPersist(chatHistory.size)) {
            if (existing != null) {
                // 已落盘的会话被清空：删掉记录，避免留下空壳
                SessionStore.delete(context, id)
                sessionList = sessionList.filterNot { it.id == id }
            }
            return
        }
        // 子会话标题保护 子会话标题带「↳ 」前缀，是子代理列表的识别依据。
        // 以前这里无条件 generateTitle，一 persist 就把前缀抹掉，
        // 子会话于是混进主会话列表、又不在子代理列表里
        //（看起来就像“子代理把原会话覆盖了”，而且找不到回去的入口）。
        // load 不限于子会话：主会话也可能被用户手动重命名过
        val title = when {
            existing?.titleLocked == true -> existing.title       // 用户手动重命名，保留
            existing?.title?.startsWith("↳") == true -> existing.title
            id.startsWith("sub_") -> "↳ " + SessionStore.generateTitle(chatHistory)
            else -> SessionStore.generateTitle(chatHistory)
        }
        val now = System.currentTimeMillis()
        SessionStore.save(
            context,
            Session(
                id = id, title = title,
                createdAt = currentSessionCreatedAt,
                updatedAt = now,
                messages = chatHistory,
                parentId = existing?.parentId,
                titleLocked = existing?.titleLocked,
                // 首次落盘时写入新建会话选定的分组；已有会话保留磁盘原值。
                groupId = existing?.groupId ?: pendingNewGroupId
            )
        )
        pendingNewGroupId = ""
        // 增量更新：避免每次 persist 都读磁盘重建列表
        val idx = sessionList.indexOfFirst { it.id == id }
        sessionList = if (idx >= 0) {
            sessionList.toMutableList().apply {
                // parentId 兜底：persist 重造 SessionMeta 时不能丢 parentId，
            // 否则子会话在主列表 filter { it.parentId == null } 也拦不住，会混进主列表。
            set(idx, SessionMeta(id, title, currentSessionCreatedAt, now, chatHistory.size, existing?.parentId))
            }
        } else {
            // 新会话首次保存，fallback 到完整读取
            // 过滤子会话，避免子代理混入主列表
            SessionStore.listHistory(context)
        }
    }

    // 立即压缩执行器：压缩只产出「请求视图摘要」写入上下文追踪，
    // UI 聊天记录一条不动、也不插入任何摘要卡；进度和结果都用灰色胶囊表达。
    // 放在这里（persist 之后）是因为 Kotlin 局部函数/状态不能前向引用。
    DisposableEffect(Unit) {
        ContextUsageStore.registerCompactExecutor {
            val sid = currentSessionId ?: return@registerCompactExecutor false
            // 现场重新加载 settings：闭包里捕获的是首次组合时的快照，
            // 用户后来重填的 API Key 不会反映进去（磁盘对、内存旧）。
            val liveSettings = net.xinkong.furagent.data.SettingsStore.load(prefs)
            val outcome = net.xinkong.furagent.core.compactNow(liveSettings, chatHistory, sid)
            val result = outcome.result
            // 成功与失败都用 system_note 常驻聊天记录；失败按真实原因写，不再一律说"内容不足"。
            val note = if (result != null) {
                net.xinkong.furagent.shared.i18n.Localization.t(
                    "ui.compaction_done", result.savedChars
                )
            } else {
                val key = when (outcome.failure) {
                    net.xinkong.furagent.shared.util.ManualCompactFailure.NO_PROFILE,
                    net.xinkong.furagent.shared.util.ManualCompactFailure.NO_KEY -> "ui.compact_no_key"
                    net.xinkong.furagent.shared.util.ManualCompactFailure.LLM_FAILED ->
                        if (outcome.detail.isNullOrBlank()) "ui.compact_failed" else "ui.compact_failed_detail"
                    else -> "ui.compact_too_short"
                }
                if (key == "ui.compact_failed_detail") {
                    net.xinkong.furagent.shared.i18n.Localization.t(key, outcome.detail.orEmpty())
                } else {
                    net.xinkong.furagent.shared.i18n.Localization.t(key)
                }
            }
            // 生成中不与 AgentRunner 的历史回写抢同一份列表，进度胶囊已经足够。
            if (currentSessionId == sid && !isLoading) {
                withContext(Dispatchers.Main) {
                    val last = chatHistory.lastOrNull()
                    // 连续失败只保留一条：文案相同就不重复追加；note 永久保留。
                    val withNote = if (last?.type == "system_note" && last.content == note) {
                        chatHistory
                    } else {
                        chatHistory + ChatMessage(
                            role = "system",
                            type = "system_note",
                            content = note,
                            timestamp = System.currentTimeMillis()
                        )
                    }
                    chatHistory = withNote
                    persist()
                }
            }
            result != null
        }
        onDispose {}
    }

    fun interruptAgent() {
        // 与桌面端 stopSession 对齐：无条件落盘已产生的完整历史。
        // 旧实现只在 streamingText 非空时 persist——AI 正在跑工具（还没吐字）时点停止，
        // 本轮 tool_call/tool_result 既不落盘又被后续清理，聊天记录里什么都看不到。
        if (streamingText.isNotBlank()) {
            chatHistory = chatHistory + ChatMessage(
                role = "assistant", content = streamingText, interrupted = true
            )
        }
        persist()
        // 级联取消该会话派生的所有子代理：它们跑在独立 subSessionScope，
        // 只 cancel 主 job 杀不到，停止后仍会后台跑并注入"完成"通知唤醒主对话。
        currentSessionId?.let { sid ->
            try { ToolRegistry.cancelSubSessionsByParent(context, sid) } catch (_: Throwable) { }
        }
        // 清空排队消息：用户点停止后不该再被补发。
        queuedInputs = queuedInputs.filterNot { it.first == currentSessionId }
        AgentRunner.cancel(context)
    }

    fun stopAgent() {
        val wasStreaming = streamingText.isNotBlank()
        interruptAgent()
        if (wasStreaming) {
            chatHistory = chatHistory + ChatMessage(
                role = "system", content = "已停止生成", type = "system_note"
            )
            persist()
        }
    }

    fun startNewSession(groupId: String = "") {
        if (isLoading) interruptAgent()
        // 新会话必须清空「本次会话不再提醒」白名单，否则上个会话的授权跨会话泄漏。
        // 子会话入口 SubSessionNavigator.open 已有此调用，普通新建/切换此前遗漏。
        ConfirmationBroker.clearSession()
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        // 空会话不落盘：只建内存态，等首条消息 persist() 时才写盘。
        // 旧实现在这里 save 一条空 Session，导致历史列表堆满"新会话"。
        currentSessionId = id
        currentSessionCreatedAt = now
        chatHistory = emptyList()
        pendingNewGroupId = groupId
        sessionList = SessionStore.listHistory(context)
        net.xinkong.furagent.shared.ContextUsageStore.resetForSession(id)
        net.xinkong.furagent.shared.ContextTraceStore.resetForSession(id)
    }

    fun switchToSession(id: String) {
        if (isLoading) interruptAgent()
        ConfirmationBroker.clearSession()
        isSwitchingSession = true
        currentSessionId = id
        net.xinkong.furagent.shared.ContextUsageStore.resetForSession(id)
        net.xinkong.furagent.shared.ContextTraceStore.resetForSession(id)
        // 旧实现是 true → 同步读盘 → false，全在同一个点击回调里，
        // 中间没有一帧，Compose 永远看不到 true，切换占位符是死代码；
        // 而且长会话读盘在主线程会卡住动画。改成让出一帧 + IO 线程读盘，
        // 占位符真正生效，滚动也不会被同步 IO 打断。
        scope.launch {
            delay(16.milliseconds)
            val loaded = withContext(Dispatchers.IO) { SessionStore.load(context, id) }
            chatHistory = loaded?.messages ?: emptyList()
            currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
            isSwitchingSession = false
        }
    }

    fun duplicateSession(id: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SessionStore.duplicate(context, id)
            }
            if (result != null) {
                sessionList = SessionStore.listHistory(context)
                notifyToast(context, "已复制会话「${result.title}」")
            } else {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copy_failed_conversation_does_not_exist"))
            }
        }
    }

    val sessionImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val inputStream = context.contentResolver.openInputStream(uri)
                val text = inputStream?.bufferedReader()?.use { it.readText() }
                if (text.isNullOrBlank()) {
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_to_read_file"))
                    return@launch
                }
                // 按内容判断格式，不依赖 SAF 的 MIME / lastPathSegment：
                // content:// uri 的 lastPathSegment 常是 document/1234 这类无后缀值，
                // getType() 对 .md 也常返回 text/plain，旧逻辑会把真 Markdown 存成 .json
                // 再按 JSON 解析，直接抛异常（表现为「导入失败 / 软件不认」）。
                val trimmedHead = text.trimStart()
                val looksJson = trimmedHead.startsWith("{") || trimmedHead.startsWith("[")
                val ext = if (looksJson) "json" else "md"
                val tmp = File(context.cacheDir, "import_session_${System.currentTimeMillis()}.$ext")
                tmp.writeText(text, Charsets.UTF_8)
                val result = withContext(Dispatchers.IO) {
                    SessionStore.importSingleSession(context, tmp)
                }
                tmp.delete()
                if (result.success) {
                    sessionList = SessionStore.listHistory(context)
                    result.sessionId?.let { switchToSession(it) }
                    notifyToast(context, "已导入：${result.sessionTitle}（${result.messageCount} 条消息）")
                } else {
                    notifyToast(context, "导入失败：${result.error ?: "未知错误"}")
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                AgentLogger.log("ERR", "导入会话失败：${e.describe}")
                notifyToast(context, "导入失败：${e.message}")
            }
        }
    }

    fun importSingleSessionFromFile() {
        try {
            // 放开 MIME，允许选 .md / .json
            sessionImportLauncher.launch("*/*")
        } catch (e: Exception) {
            notifyToast(context, "打开文件选择器失败：${e.message}")
        }
    }

    fun doImport(json: String, replaceExisting: Boolean) {
        try {
            // 识别新格式：v3 全量包走 importFull；旧包走兼容逻辑。
            val root = JSONObject(json)
            if (net.xinkong.furagent.shared.backup.FullBackup.isFullBackup(root)) {
                val strategy = if (replaceExisting)
                    net.xinkong.furagent.shared.backup.FullBackup.Strategy.OVERWRITE
                    else net.xinkong.furagent.shared.backup.FullBackup.Strategy.MERGE
                val tmp = File(context.cacheDir, "full_import_${System.currentTimeMillis()}.json")
                tmp.writeText(json)
                val result = SessionStore.importFull(context, tmp, strategy)
                tmp.delete()
                if (!result.ok) {
                    notifyToast(context, "导入失败：${result.error ?: "未知错误"}")
                    return
                }
                sessionList = SessionStore.listHistory(context)
                settings = SettingsStore.load(prefs)
                themeMode = prefs.getString("theme_mode", "system") ?: "system"
                onThemeModeChanged(themeMode)
                if (sessionList.none { it.id == currentSessionId }) {
                    val first = sessionList.firstOrNull()
                    if (first != null) {
                        currentSessionId = first.id
                        val loaded = SessionStore.load(context, first.id)
                        chatHistory = loaded?.messages ?: emptyList()
                        currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
                    } else startNewSession()
                }
                notifyToast(context, "全量导入完成：${result.sessions} 会话 · ${result.memory} 记忆 · ${result.files} 配置文件${if (result.backupDir.isNotBlank()) " · 已备份原数据" else ""}")
                return
            }

            val tmp = File(context.cacheDir, "import_temp_${System.currentTimeMillis()}.json")
            tmp.writeText(json)
            val importResult = SessionStore.importAll(context, prefs, tmp, replaceExisting)
            tmp.delete()

            if (!importResult.success) {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.invalid_file_format_missing_required_fields"))
                return
            }
            notifyToast(
                context,
                "导入成功：${importResult.sessionCount} 个会话，${importResult.memoryCount} 条记忆"
            )

            sessionList = SessionStore.listHistory(context)
            importResult.restoredSettings?.let { restored ->
                settings = restored
                maxTurns = prefs.getInt("max_turns", 20)
                themeMode = prefs.getString("theme_mode", "system") ?: "system"
                onThemeModeChanged(themeMode)
                try {
                    AndroidHttpFileServer.setReceiveDir(restored.pcReceiveDir)
                } catch (e: Exception) {
                    AgentLogger.log(
                        "BRIDGE",
                        "导入后更新接收目录失败：${e.describe}"
                    )
                }
            }
            if (sessionList.none { it.id == currentSessionId }) {
                val first = sessionList.firstOrNull()
                if (first != null) {
                    currentSessionId = first.id
                    val loaded = SessionStore.load(context, first.id)
                    chatHistory = loaded?.messages ?: emptyList()
                    currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
                } else startNewSession()
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "导入备份失败：${e.describe}"
            )
            notifyToast(context, "导入失败：${e.message}")
        } finally {
            pendingImportJson = null
        }
    }

    fun autoSpeakForce(text: String) {
        // 统一走 shared/util/SpeechCleaner，与桌面端完全同源
        val clean = net.xinkong.furagent.shared.util.SpeechCleaner.cleanForSpeech(text)
        if (clean.isBlank()) {
            scope.launch {
                delay(500.milliseconds)
                if (autoChatMode && !AgentRunner.isRunning()) voiceTriggerCounter++
            }
            return
        }
        val ok = SpeechHelper.speakSmart(clean, maxChars = 500)
        if (!ok) {
            if (!ttsErrorShown) {
                ttsErrorShown = true
                notifyToast(context, SpeechHelper.state.value.error ?: "TTS 不可用，已退出免提模式")
            }
            autoChatMode = false
        }
    }

    /**
     * 启动 Agent。
     *
     * @return true 表示成功启动；false 表示已有任务在运行（调用方可能需要回滚自己的状态）
     */
    fun startAgent(
        initialHistory: List<ChatMessage>,
        continuationPrefix: String = "",
    ): Boolean {
        val profile = currentProfileValue ?: return false
        val sid = currentSessionId ?: return false
        // 会话专用提示词：每轮发送前实时读盘，编辑后下一轮即生效
        val sessionPrompt = SessionStore.load(context, sid)?.systemPrompt ?: ""
        val started = AgentRunner.start(
            context = context,
            sessionId = sid,
            profile = profile,
            initialHistory = initialHistory,
            maxTurns = maxTurns,
            prefs = prefs,
            settings = settings,
            sessionPrompt = sessionPrompt,
            continuationPrefix = continuationPrefix,
            takeQueuedUserMessage = {
                // queuedInputs 是 Compose State，必须在主线程读写。
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    val first = queuedInputs.firstOrNull { it.first == sid }
                    if (first != null) queuedInputs = queuedInputs - first
                    first?.let { it.second to it.third }
                }
            },
            onFinish = { finalHistory ->
                chatHistory = finalHistory
                persist()
                // 最终结果弹窗：只取最后一条 assistant 文本，工作过程不弹。
                if (settings.notifyFinalReply) {
                    val lastReply = finalHistory.lastOrNull {
                        it.role == "assistant" && it.type == "text"
                    }?.content.orEmpty()
                    if (lastReply.isNotBlank()) {
                        net.xinkong.furagent.system.NotificationHelper.showGeneric(
                            context, "AI 已回复", lastReply.take(200)
                        )
                    }
                }
                // 排队消息已在工具循环之间注入，这里不再另起一轮：
                // 旧实现要等整轮（可能几十轮工具循环）跑完才发，既慢又重复计费。
                if (autoChatMode) {
                    val last = finalHistory.lastOrNull {
                        it.role == "assistant" && it.type == "text"
                    }
                    if (last != null && last.content.isNotBlank()) {
                        autoSpeakForce(last.content)
                    } else {
                        scope.launch {
                            delay(500.milliseconds)
                            if (autoChatMode && !AgentRunner.isRunning()) voiceTriggerCounter++
                        }
                    }
                }
            }
        )
        if (!started) notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.an_ai_task_is_running_stop_it_first"))
        return started
    }

    /**
     * 从被中断的半句话继续生成。
     *
     * 把中断消息从历史中摘掉，把它的正文作为 prefill 注入模型；
     * 模型接着写完后仍写回同一条消息（保留原 id），UI 上就像没中断过。
     */
    fun continueFrom(message: ChatMessage) {
        val target = net.xinkong.furagent.shared.data.MessageContinuation
            .findTarget(listOf(message)) ?: return
        if (isLoading) return
        val base = chatHistory
        if (base.none { it.id == message.id }) return
        // 摘掉中断正文但保留尾部 system_note（永久历史），用共享函数保证双端一致。
        val truncated = net.xinkong.furagent.shared.data.MessageContinuation
            .historyForContinuation(base, target)
        chatHistory = truncated
        persist()
        startAgent(truncated, continuationPrefix = target.prefix)
    }

    fun sendMessageInternal(text: String, images: List<String> = emptyList()) {
        if (text.isBlank() && images.isEmpty()) return
        if (currentProfileValue == null || currentProfileValue.apiKey.isBlank()) {
            currentPage = AppPage.SETTINGS
            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.configure_an_api_key_for_the_model_first"))
            return
        }

        scope.launch {
            sendMutex.withLock {
                if (AgentRunner.isRunning()) {
                    val qSid = currentSessionId ?: ""
                    queuedInputs = queuedInputs + Triple(qSid, text, images)
                    notifyToast(context, "已加入队列（第 ${queuedInputs.count { it.first == qSid }} 条），当前回复完成后自动发送")
                    return@withLock
                }

                val finalImages = if (settings.imageCompress) {
                    val compressed = mutableListOf<String>()
                    for (path in images) {
                        val src = File(path)
                        if (!src.exists()) continue
                        val dst = ImageCompressor.compress(
                            src,
                            quality = settings.imageCompressQuality,
                            maxDim = settings.imageCompressMaxDim
                        )
                        if (dst != null) compressed.add(dst.absolutePath)
                        else compressed.add(path)
                    }
                    compressed
                } else images

                val userMsg = ChatMessage(role = "user", content = text, imagePaths = finalImages)
                val withUser = chatHistory + userMsg
                chatHistory = withUser
                // 用户主动发消息时无需在此重置上滑锁定：
                // userScrolledUp 是聊天页 Composable 内的局部 remember 状态，本函数作用域访问不到；
                // 且自动滚动逻辑里 shouldFollow = !userScrolledUp || last?.role == "user"，
                // 最后一条是 user 消息时本就会强制跟随滚动，功能上无需额外重置。
                persist()

                // startAgent 可能因并发冲突返回 false，此时 user message 已进 chatHistory，
                // 用户会看到"自己发了一条消息但 AI 不回复"。失败时回滚，让消息不会凭空消失。
                if (!startAgent(withUser)) {
                    chatHistory = chatHistory.dropLast(1)
                    persist()
                    return@withLock
                }

                userInput = ""
                // 清理临时缓存文件。选图后用户没发送就退出的场景，cacheDir/picked_* 会一直堆积。
                // 发出去的图片已由 ImageCompressor 压到 /sdcard/FurAgent/temp/
                // （TempCleaner 负责清理），这里清的是 cacheDir 原始副本。
                pendingPickedImages.forEach { path ->
                    try { File(path).delete() } catch (_: Exception) { }
                }
                pendingPickedImages = emptyList()
                keyboardController?.hide()
                focusManager.clearFocus()
            }
        }
    }

    fun reExecuteToolCall(msg: ChatMessage) {
        scope.launch {
            val firstLine = msg.content.substringBefore('\n').trim()
            val argsPart = msg.content.substringAfter('\n', "").trim()
            if (firstLine.isBlank()) {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_parse_tool_call"))
                return@launch
            }
            if (firstLine == "工具搜索" || firstLine == "tool_search") {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_search_does_not_support_re_run"))
                return@launch
            }
            if (firstLine == "再执行" || firstLine == "reexecute") {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.reexecute_is_called_automatically_by_ai_manual_re_run_from_m"))
                return@launch
            }
            if (firstLine == "加载工具" || firstLine == "tool_load") {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.loaded_tools_do_not_support_re_run"))
                return@launch
            }
            if (firstLine == "ask_user" || firstLine == "询问用户") {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.ask_user_does_not_support_re_run"))
                return@launch
            }
            val toolName = ToolRegistry.findToolNameByDisplay(firstLine)
            if (toolName == null) {
                notifyToast(context, "找不到工具：$firstLine")
                return@launch
            }
            val args = try {
                if (argsPart.isBlank()) JSONObject() else JSONObject(argsPart)
            } catch (e: Exception) {
                notifyToast(context, "参数解析失败：${e.message}")
                return@launch
            }
            // User-triggered re-run: execute silently, no system_note / tool_result rows.
            try {
                val result = withContext(Dispatchers.IO) {
                    ToolRegistry.execute(toolName, args, context, settings)
                }
                // 与桌面端一致：工具返回失败文本时也要报失败，不能无条件报「已完成」。
                if (net.xinkong.furagent.shared.util.isToolFailure(result)) {
                    notifyToast(
                        context,
                        net.xinkong.furagent.shared.i18n.Localization.t(
                            "ui.tool_rerun_failed", result.take(200)
                        )
                    )
                } else {
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_rerun_done", firstLine))
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                AgentLogger.log(
                    "ERR",
                    "再次执行工具 $toolName 失败：${e.describe}"
                )
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.tool_rerun_failed", e.message ?: ""))
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val paths = mutableListOf<String>()
        uris.forEach { uri ->
            try {
                val ext = context.contentResolver.getType(uri)?.substringAfter("/") ?: "jpg"
                val dst = File(
                    context.cacheDir,
                    "picked_${System.currentTimeMillis()}_${paths.size}.$ext"
                )
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { output -> input.copyTo(output) }
                }
                if (dst.exists()) paths.add(dst.absolutePath)
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "复制图片到缓存失败（$uri）：${e.describe}"
                )
            }
        }
        pendingPickedImages = pendingPickedImages + paths
    }

    val systemSpeechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cancelled = result.resultCode != android.app.Activity.RESULT_OK
        val data = result.data
        val text = data?.getStringArrayListExtra(
            android.speech.RecognizerIntent.EXTRA_RESULTS
        )?.firstOrNull()

        if (cancelled || text.isNullOrBlank()) {
            if (autoChatMode) {
                voiceFailStreak++
                if (voiceFailStreak >= 3) {
                    autoChatMode = false
                    voiceFailStreak = 0
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_speech_recognized_3_times_in_a_row_exited_hands_free_mode"))
                } else {
                    scope.launch {
                        delay(1200.milliseconds)
                        if (autoChatMode && !isLoading) voiceTriggerCounter++
                    }
                }
            }
            return@rememberLauncherForActivityResult
        }
        voiceFailStreak = 0
        if (autoChatMode) {
            sendMessageInternal(text)
        } else {
            userInput = text
        }
    }

    fun startSystemVoiceInput() {
        try {
            val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT,
                    net.xinkong.furagent.shared.i18n.Localization.t("voice.tap_to_speak"))
            }
            systemSpeechLauncher.launch(intent)
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "启动系统语音识别失败：${e.describe}"
            )
            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("voice.recognition_unavailable"))
        }
    }

    /** 识别失败统一处理：可重试 / 要权限 / 降级系统界面。 */
    fun onVoiceFailure(f: SpeechRecognitionHelper.Failure) {
        when (f) {
            SpeechRecognitionHelper.Failure.BUSY -> Unit
            SpeechRecognitionHelper.Failure.PERMISSION_DENIED,
            SpeechRecognitionHelper.Failure.UNAVAILABLE,
            SpeechRecognitionHelper.Failure.UNKNOWN -> {
                // 内嵌识别能力性失败（国内 ROM 常见）：降级回原本稳定的系统语音界面
                voiceFallbackToSystem = true
                startSystemVoiceInput()
            }
            else -> {
                if (autoChatMode) {
                    voiceFailStreak++
                    if (voiceFailStreak >= 3) {
                        autoChatMode = false
                        voiceFailStreak = 0
                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_speech_recognized_3_times_in_a_row_exited_hands_free_mode"))
                    } else {
                        scope.launch {
                            delay(1200.milliseconds)
                            if (autoChatMode && !isLoading) voiceTriggerCounter++
                        }
                    }
                } else {
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("voice.no_speech"))
                }
            }
        }
    }

    /** 首选内嵌识别；无权限申请、不支持降级系统界面。 */
    fun startVoiceInput() {
        if (voiceFallbackToSystem) {
            startSystemVoiceInput()
            return
        }
        if (!SpeechRecognitionHelper.hasPermission(context)) {
            (context as? android.app.Activity)?.requestPermissions(
                arrayOf(android.Manifest.permission.RECORD_AUDIO), 3001
            )
            return
        }
        if (!SpeechRecognitionHelper.isAvailable(context)) {
            voiceFallbackToSystem = true
            startSystemVoiceInput()
            return
        }
        val started = SpeechRecognitionHelper.start(
            context = context,
            onResult = { raw ->
                val text = raw.trim()
                if (text.isBlank()) {
                    onVoiceFailure(SpeechRecognitionHelper.Failure.NO_SPEECH)
                } else {
                    voiceFailStreak = 0
                    if (autoChatMode) sendMessageInternal(text) else userInput = text
                }
            },
            onFailure = { f -> onVoiceFailure(f) }
        )
        if (!started) onVoiceFailure(SpeechRecognitionHelper.Failure.UNAVAILABLE)
    }

    LaunchedEffect(voiceTriggerCounter) {
        if (voiceTriggerCounter > 0 && autoChatMode && !isLoading) {
            startVoiceInput()
        }
    }

    // 权限授予后重试刚才被中断的语音输入
    LaunchedEffect(voicePermissionRetryState) {
        if (voicePermissionRetryState) {
            voicePermissionRetryState = false
            startVoiceInput()
        }
    }

    // 消费“分享到 FurAgent”的文件：文本/路径填进输入框，图片进附件队列。
    // 直接读 SharedFileBus.pending（mutableStateOf 的 getter，读取即订阅重组）。
    // 填而不直接发，让用户能看一眼、补一句再发。
    val shareToken = SharedFileBus.pending?.token
    var shareToPcTarget by remember { mutableStateOf<SharedFileBus.PendingShare?>(null) }
    LaunchedEffect(shareToken) {
        val share = SharedFileBus.pending ?: return@LaunchedEffect
        SharedFileBus.consume()
        // 分享进来的文件只走"发送到电脑"弹窗，不再填输入框发给 AI。
        // 发给 AI 的入口收敛到"更多功能 → 发送文件"。
        if (share.files.isNotEmpty()) {
            shareToPcTarget = share
        }
    }
    shareToPcTarget?.let { share ->
        ShareToPcDialog(
            share = share,
            onDismiss = { shareToPcTarget = null }
        )
    }

    LaunchedEffect(isSpeaking) {
        if (lastIsSpeaking && !isSpeaking) {
            if (autoChatMode && !isLoading) {
                delay(400.milliseconds)
                if (autoChatMode) voiceTriggerCounter++
            }
        }
        lastIsSpeaking = isSpeaking
    }

    LaunchedEffect(autoChatMode) {
        if (!autoChatMode) {
            voiceTriggerCounter = 0
            voiceFailStreak = 0
        } else {
            voiceFailStreak = 0
            if (!isLoading) {
                delay(300.milliseconds)
                voiceTriggerCounter++
            }
        }
    }

    LaunchedEffect(Unit) {
        try {
            FloatingService.setBallVisible(false)
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "初始化悬浮球可见性失败：${e.describe}"
            )
        }

        // 首次运行不再跳 PERMISSIONS 页，改由 onboarding overlay 处理。

        val runningSessionId = if (AgentRunner.isRunning()) {
            agentSnapshot.sessionId.takeIf { it.isNotBlank() }
        } else null

        val list = SessionStore.list(context)
        // 子会话识别 改按 parentId 判定，不再靠标题前缀：
        // 以前标题被 persist 重算后子会话就混进主列表。
        // 空会话（旧版本留下的空壳）不参与"当前会话"候选，避免冷启动落到空白页
        val mainList = list.filter {
            net.xinkong.furagent.shared.util.SessionHygiene.isMainHistoryVisible(it.messageCount, it.parentId)
        }
        sessionList = mainList

        val target = when {
            // 运行中的会话/用户上次停留的会话若还在（含子会话），保持原状
            runningSessionId != null && list.any { it.id == runningSessionId } -> runningSessionId
            // 上次停留的会话若是空壳（旧版本遗留），不当作恢复目标，否则冷启动落到空白页
            currentSessionId != null && list.any {
                it.id == currentSessionId && net.xinkong.furagent.shared.util.SessionHygiene.shouldPersist(it.messageCount)
            } -> currentSessionId!!
            // 兜底只从主会话列表选，避免启动时直接进子会话
            mainList.isNotEmpty() -> mainList.first().id
            else -> null
        }

        if (target != null) {
            currentSessionId = target
            val loaded = SessionStore.load(context, target)
            chatHistory = if (AgentRunner.isRunning() && agentSnapshot.sessionId == target) {
                agentSnapshot.history
            } else {
                loaded?.messages ?: emptyList()
            }
            currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
        } else {
            val id = UUID.randomUUID().toString()
            currentSessionId = id
            chatHistory = emptyList()
            currentSessionCreatedAt = System.currentTimeMillis()
            // 空会话不落盘：无历史时只建内存态，首条消息再写盘。
            sessionList = SessionStore.listHistory(context)
        }

        if (settings.pcBridgeEnabled && settings.pcBridgeHost.isNotBlank()) {
            net.xinkong.furagent.service.BridgeService.start(context)
        }

        try {
            McpManager.startAll()
        } catch (e: Exception) {
            AgentLogger.log(
                "MCP",
                "启动 MCP 服务失败：${e.describe}"
            )
        }

        delay(1500.milliseconds)
        if (settings.autoSpeakReplies && !SpeechHelper.isReady()) {
            notifyToast(context, SpeechHelper.state.value.error ?: "TTS 初始化失败，自动朗读不可用")
        } else if (settings.autoSpeakReplies && SpeechHelper.state.value.languageMissing) {
            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.chinese_speech_pack_missing_install_it_in_system_settings"))
        }
    }

    var hasAutoShownSettings by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(currentProfileValue?.id, currentProfileValue?.apiKey, currentPage) {
        if (currentPage == AppPage.SETTINGS) return@LaunchedEffect
        // onboarding 未走完时不抢跳到设置页
        if (onboardingStage != "done") return@LaunchedEffect
        if (currentProfileValue == null || currentProfileValue.apiKey.isBlank()) {
            if (!hasAutoShownSettings) {
                currentPage = AppPage.SETTINGS
                hasAutoShownSettings = true
            }
        } else {
            hasAutoShownSettings = false
        }
    }

    // 用户上滑后不再被强制拉到底
    // 背景：原来只要 chatItems.size 变化（每次工具调用都会变）就无条件
    // scrollToItem 到底部，用户上滑看历史时会被反复拽回底部，体验极差。

    // 不再用 isScrollInProgress 猜“用户是否在拖”，因为程序滚动
    // （scrollToItem）也会把它置 true，容易误判。改用两个更可靠的信号：
    //   - listState.canScrollForward == false  → 真的到底了
    //   - listState.isScrollInProgress         → 有滚动在进行
    // 只要“正在滚动”且“没到底”，就认定用户主动上滑，锁定不自动滚。
    // 程序滚动到底后 canScrollForward 变 false，会自动解锁。

    // 注意 isAtBottom / userScrolledUp 必须声明在下面的自动滚动 LaunchedEffect 之前，
    // 否则 Compose 里会报 “Unresolved reference”。
    val isAtBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            if (info.totalItemsCount == 0) return@derivedStateOf true
            // canScrollForward=false 表示已经滚到最底，比“最后可见项 index”更可靠
            !listState.canScrollForward
        }
    }
    var userScrolledUp by remember { mutableStateOf(false) }
    // 切会话时重置滚动锁：旧实现 userScrolledUp 是 remember 的，不随 currentSessionId 变。
    // 用户在看 A 的历史（userScrolledUp=true），切到 B 后因为用户没上滑过但
    // userScrolledUp 还是 true，自动滚动永远不触发，看到的是 B 中间的旧位置。
    LaunchedEffect(currentSessionId) {
        userScrolledUp = false
        // 等列表重组 + 布局稳定后再滚，避免 scrollToItem 越界
        delay(100.milliseconds)
        try { listState.scrollToItem(Int.MAX_VALUE) } catch (_: Exception) {
            ensureActive()
        }
    }
    // 删掉无效的 programmaticScroll：scrollToItem 是 suspend 且同步完成，
    // 而 snapshotFlow 的 collect 是异步的，等到 collect 执行时标志早已复位，拦不住任何东西。
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canForward) ->
                if (scrolling && canForward) {
                    // 正在滚动且还能往下滚 → 用户主动上滑，锁定不自动滚
                    userScrolledUp = true
                } else if (!canForward) {
                    // 已经到底 → 解锁
                    userScrolledUp = false
                }
            }
    }

    // 性能 用 snapshotFlow 替代 LaunchedEffect 频繁变化的 key
    // 原来 streamingText.length 每 32ms 变一次 → LaunchedEffect 重启 → 取消+重建协程
    // 改为 snapshotFlow：协程常驻，只在值变化时执行 collect 块
    LaunchedEffect(Unit) {
        snapshotFlow {
            chatItems.size +
                (if (streamingText.isNotEmpty()) 1 else 0) +
                (if (currentThinking.isNotEmpty() && streamingText.isEmpty()) 1 else 0)
        }.collect { totalItems ->
            if (totalItems == 0) return@collect
            val last = chatHistory.lastOrNull()
            // 自动跟随规则：
            //   1. 用户没上滑 → 永远跟随
            //   2. 用户上滑了，但来了新的用户消息 → 跟随（用户刚发完消息，想看回复）
            //   3. 用户上滑了，但 AI 正在流式输出 → 不跟随（用户主动在看历史，别拽回去）
            // 旧逻辑只看 last?.role == "user"，导致 AI 流式输出时完全不跟随，
            // 用户发完消息后如果稍微上滑一点，就再也看不到新内容了。
            val shouldFollow = !userScrolledUp || last?.role == "user"
            if (shouldFollow) {
                try {
                    // LazyColumn 里除 chatItems 还有 status bar / modified files 等
                    // 额外 item，用 totalItems-1 滚不到真正的底部，差 1~3 个 item。
                    // scrollToItem(Int.MAX_VALUE) 由 LazyList 自己 clamp 到最后一个 item。
                    listState.scrollToItem(Int.MAX_VALUE)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    AgentLogger.log(
                        "SYS",
                        "滚动到底部失败：${e.describe}"
                    )
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                PermissionRequestBroker.onAppResumed(context)
                floatingOn = FloatingService.isRunning
                PcBridgeClient.updateSettings(settings)
                // 从「安装未知应用」设置页回来：权限给了就直接装
                pendingInstallApk?.let { apk ->
                    // minSdk 31 起「安装未知应用」权限恒需检查，不再做 API 26 分支。
                    if (apk.exists() && context.packageManager.canRequestPackageInstalls()) {
                        pendingInstallApk = null
                        installApk(context, apk)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerContentProgress by animateFloatAsState(
        targetValue = if (drawerState.targetValue == DrawerValue.Open) 1f else 0f,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "drawerContentProgress"
    )

    fun openPageFromDrawer(page: AppPage) {
        scope.launch {
            drawerState.close()
            delay(180.milliseconds)
            currentPage = page
        }
    }

    // 弹窗（保留 AlertDialog 系列的）
    crashInfo?.let { info ->
        PocoAlertDialog(
            onDismiss = { CrashStore.clear(context); crashInfo = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.app_crash"),
            text = {
                Column {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.last_run_had_an_error"))
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            info.take(800),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.copy"),
            onConfirm = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("crash", info))
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.copied"))
            },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("ui.got_it"),
            onDismissClick = { CrashStore.clear(context); crashInfo = null }
        )
    }

    PermissionRequestBroker.pending?.let { pending ->
        PocoAlertDialog(
            // 不允许通过背景/返回键关闭：那会被当成「拒绝授权」。
            // 决定只能来自下方「前往设置」或「取消」按钮。
            onDismiss = { },
            title = pending.title,
            text = { Text(pending.message) },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.go_to_settings"),
            onConfirm = { PermissionRequestBroker.onUserApproved(context) },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
            dismissColor = MaterialTheme.colorScheme.error,
            onDismissClick = { PermissionRequestBroker.onUserRejected() }
        )
    }

    ConfirmationBroker.pending?.let { pending ->
        LaunchedEffect(pending) { confirmRemember = false }
        PocoAlertDialog(
            // 不允许通过背景/返回键关闭：旧实现会 resolve(false)，
            // AI 收到「用户拒绝执行」，实际只是误触了背景。
            onDismiss = { },
            title = pending.title,
            text = {
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(pending.message, style = MaterialTheme.typography.bodyMedium)
                }
                if (pending.rememberKey.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmRemember, onCheckedChange = { confirmRemember = it })
                        Spacer(Modifier.width(4.dp))
                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.do_not_remind_again_this_session"), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.allow"),
            onConfirm = { ConfirmationBroker.resolve(true, confirmRemember) },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("ui.reject"),
            dismissColor = MaterialTheme.colorScheme.error,
            onDismissClick = { ConfirmationBroker.resolve(false) }
        )
    }

    pendingImportJson?.let { json ->
        PocoAlertDialog(
            onDismiss = { pendingImportJson = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.import_method"),
            text = {
                Column {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.merge_import_merge_by_id_never_overwrite_newer_existing_data"))
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "覆盖导入：清空现有会话与记忆后再导入。",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.merge"),
            onConfirm = { doImport(json, replaceExisting = false) },
            extraDismissText = net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite_2"),
            extraDismissColor = MaterialTheme.colorScheme.error,
            onExtraDismissClick = {
                pendingOverwriteJson = json
                pendingImportJson = null
            },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
            onDismissClick = { pendingImportJson = null }
        )
    }

    pendingOverwriteJson?.let { json ->
        PocoAlertDialog(
            onDismiss = { pendingOverwriteJson = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite"),
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.this_clears_all_current_conversations_and_memories_then_impo")) },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_overwrite"),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                pendingOverwriteJson = null
                doImport(json, replaceExisting = true)
            },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
            onDismissClick = { pendingOverwriteJson = null }
        )
    }

    pendingDeleteSessionId?.let { id ->
        val title = sessionList.firstOrNull { it.id == id }?.title ?: "该会话"
        PocoAlertDialog(
            onDismiss = { pendingDeleteSessionId = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_conversation"),
            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_p_this_cannot_be_undone_p1", title)) },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.delete"),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                if (id == currentSessionId) {
                    interruptAgent()
                } else {
                    // 非当前会话：也要取消它的任务（AgentRunner 是单任务模型，
                    // 直接 cancel 即可；若将来支持多会话并行，这里要改成按 sessionId 取消）
                    AgentRunner.cancel(context)
                }
                // 级联取消该会话派生的所有子代理：否则会话删了，后台子代理仍会跑完
                // 并通过完成事件"复活"一个新会话。cancelSubSessionsByParent 内部按 parentId 逐个取消。
                try {
                    ToolRegistry.cancelSubSessionsByParent(context, id)
                } catch (_: Exception) { }
                SessionStore.delete(context, id)
                // 会话删了，摘要本体由 delete 级联清掉，但脏标记会变孤儿键，顺手清理
                SessionSummarizer.pruneState(context)
                sessionList = SessionStore.listHistory(context)
                if (id == currentSessionId) {
                    val next = sessionList.firstOrNull()
                    if (next != null) {
                        currentSessionId = next.id
                        val loaded = SessionStore.load(context, next.id)
                        chatHistory = loaded?.messages ?: emptyList()
                        currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
                    } else startNewSession()
                }
                pendingDeleteSessionId = null
            },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
            onDismissClick = { pendingDeleteSessionId = null }
        )
    }

    exportSessionId?.let { sid ->
        fun doExport(includeTools: Boolean) {
            val s = SessionStore.load(context, sid)
            if (s == null) {
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_no_longer_exists"))
            } else {
                val f = SessionStore.exportMarkdown(context, s, hideToolMessages = !includeTools)
                if (f != null) {
                    NotificationHelper.showFileReadyNotification(
                        context,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.export_session"),
                        f,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.exported_to", f.absolutePath)
                    )
                } else {
                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.export_failed"))
                }
            }
            exportSessionId = null
        }
        PocoAlertDialog(
            onDismiss = { exportSessionId = null },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.export_session"),
            text = {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.export_include_tools_question"))
            },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("ui.include"),
            onConfirm = { doExport(true) },
            extraDismissText = net.xinkong.furagent.shared.i18n.Localization.t("ui.exclude"),
            onExtraDismissClick = { doExport(false) },
            dismissText = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
            onDismissClick = { exportSessionId = null }
        )
    }

    // 内置文件预览：文本阅读器 / Python 执行器（由修改文件卡片点击分发打开）
    fileTextPath?.let { p ->
        AndroidTextFileDialog(path = p, onDismiss = { fileTextPath = null })
    }
    filePyPath?.let { p ->
        AndroidPyRunDialog(path = p, onDismiss = { filePyPath = null })
    }

    if (showMorePanel) {
        val morePanelSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showMorePanel = false },
            sheetState = morePanelSheetState,
            containerColor = glassSheetBg(),
            scrimColor = Color.Black.copy(alpha = 0.15f),
            shape = RoundedCornerShape(topStart = Radius.XL, topEnd = Radius.XL),
            dragHandle = { GlassDragHandle(RoundedCornerShape(Radius.HAIRLINE)) }
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                GlassSheen(
                    modifier = Modifier.align(Alignment.TopCenter),
                    height = 100.dp,
                    alpha = 0.06f
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(
                        "更多功能",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        MoreActionItem(
                            icon = Icons.Default.AddPhotoAlternate,
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.image"),
                            onClick = {
                                showMorePanel = false
                                keyboardController?.hide()
                                imagePickerLauncher.launch("image/*")
                            }
                        )
                        MoreActionItem(
                            icon = Icons.Default.RecordVoiceOver,
                            label = if (autoChatMode) net.xinkong.furagent.shared.i18n.Localization.t("input.handsfree_exit") else net.xinkong.furagent.shared.i18n.Localization.t("mode.handsfree"),
                            highlighted = autoChatMode,
                            onClick = {
                                showMorePanel = false
                                if (autoChatMode) {
                                    autoChatMode = false
                                    SpeechHelper.stop()
                                    if (isLoading) stopAgent()
                                } else {
                                    autoChatMode = true
                                }
                            }
                        )
                        MoreActionItem(
                            icon = Icons.Default.Add,
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.new_conversation_2"),
                            onClick = {
                                showMorePanel = false
                                startNewSession()
                            }
                        )
                        MoreActionItem(
                            icon = Icons.Default.DeleteSweep,
                            label = net.xinkong.furagent.shared.i18n.Localization.t("ui.clear_input"),
                            enabled = userInput.isNotEmpty() || pendingPickedImages.isNotEmpty(),
                            onClick = {
                                showMorePanel = false
                                userInput = ""
                                pendingPickedImages = emptyList()
                            }
                        )
                    }
                }
            }
        }
    }

    selectedMessage?.let { msg ->
        val idx = chatHistory.indexOfFirst { it.id == msg.id }
        MessageOptionsSheet(
            message = msg,
            onDismiss = { selectedMessage = null },
            onCopy = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                // 复制渲染后的纯文本，不带 Markdown 标记与富内容块源码。
                cm.setPrimaryClip(
                    ClipData.newPlainText(
                        "message",
                        net.xinkong.furagent.shared.util.MarkdownParser.toPlainText(msg.content)
                    )
                )
                net.xinkong.furagent.system.notifyToast(
                    context,
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.copied")
                )
                selectedMessage = null
            },
            onEdit = {
                // 体验优化 任意 text 类型都可编辑
                if (msg.type == "text") editingMessage = msg
                selectedMessage = null
            },
            onRegenerate = {
                selectedMessage = null
                if (idx >= 0 && !isLoading && currentProfileValue != null) {
                    val truncated = chatHistory.take(idx)
                    chatHistory = truncated
                    persist()
                    startAgent(truncated)
                }
            },
            onDelete = {
                if (idx >= 0) {
                    val before = chatHistory
                    chatHistory = deleteMessagePair(chatHistory, idx)
                    persist()
                    net.xinkong.furagent.ui.ToastBus.undo(net.xinkong.furagent.shared.i18n.Localization.t("ui.delete_message")) {
                        chatHistory = before
                        persist()
                    }
                }
                selectedMessage = null
            },
            onShare = {
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, msg.content)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "分享到"))
                } catch (e: Exception) {
                    AgentLogger.log(
                        "ERR",
                        "分享消息失败：${e.describe}"
                    )
                }
                selectedMessage = null
            },
            onReExecute = if (msg.type == "tool_call") {
                {
                    selectedMessage = null
                    reExecuteToolCall(msg)
                }
            } else null,
            onContinue = if (msg.interrupted && msg.role == "assistant" && msg.type == "text") {
                {
                    selectedMessage = null
                    continueFrom(msg)
                }
            } else null
        )
    }

    val currentProfileName = currentProfileValue?.name ?: "未配置"
    val balanceSnapshot by net.xinkong.furagent.shared.balance.BalanceMonitor.state.collectAsState()

    // 手机端优化 子代理 / 修改历史弹窗开关（入口在顶栏图标）
    var subListOpen by remember { mutableStateOf(false) }

    viewingImage?.let { path ->
        ImageViewerDialog(path = path, onDismiss = { viewingImage = null })
    }

    // 备份历史已改为独立 HistoryPage（抽屉入口），旧的 AndroidBackupHistoryDialog
    // 弹窗实现没有任何入口能打开（historyOpen 永远为 false），已删除。
    if (subListOpen) AndroidSubSessionListDialog(sessionId = currentSessionId, onDismiss = { subListOpen = false })

    // 聊天页右上角「云端能力」配置弹窗（ASR/TTS/OCR，含 API URL）
    // 表单较长（三项能力 + 凭据 + 音量），改成常规编辑页：宽度不受弹窗限制，
    // 内容可滚动，返回键/顶栏返回都能退出（对齐桌面端 fullScreen=true）。
    if (showCloudMedia) {
        PocoAlertDialog(
            asPage = true,
            onDismiss = { showCloudMedia = false },
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.cloud_media"),
            text = { CloudMediaDialogContent(context) },
            onConfirm = { showCloudMedia = false },
            confirmText = net.xinkong.furagent.shared.i18n.Localization.t("common.done")
        )
    }

    // 会话专用提示词编辑弹窗
    val sessionPromptTarget = currentSessionId
    if (showSessionPrompt && sessionPromptTarget != null) {
        AndroidSessionPromptDialog(
            sessionId = sessionPromptTarget,
            temperature = currentProfileValue?.temperature ?: 0.1,
            presencePenalty = currentProfileValue?.presencePenalty ?: 0.0,
            frequencyPenalty = currentProfileValue?.frequencyPenalty ?: 0.0,
            onDismiss = { showSessionPrompt = false },
            onSaved = { /* 保存后无需额外处理，AgentRunner 每轮实时读盘 */ }
        )
    }

    // 主结构：抽屉 + 聊天 + Page 浮层 + Onboarding overlay
    Box(Modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    drawerContainerColor = glassSheetBg(),
                    drawerShape = RoundedCornerShape(topEnd = Radius.XL, bottomEnd = Radius.XL),
                    // 85% 屏宽在手机上几乎盖满屏幕，拉开后像整页被推走；限到 320dp 更接近原生抽屉。
                    modifier = Modifier.fillMaxWidth(0.78f).widthIn(max = 320.dp)
                ) {
                    SideDrawerContent(
                        progress = drawerContentProgress,
                        currentPage = currentPage,
                        floatingOn = floatingOn,
                        onNewChat = {
                            startNewSession()
                            scope.launch { drawerState.close() }
                        },
                        onOpenPcHub = { openPageFromDrawer(AppPage.PC_HUB) },
                        onOpenFeatures = { openPageFromDrawer(AppPage.FEATURES) },
                        onOpenCloudMedia = {
                            scope.launch { drawerState.close() }
                            showCloudMedia = true
                        },
                        onOpenKnowledge = { openPageFromDrawer(AppPage.KNOWLEDGE) },
                        onOpenAdvancedSettings = { openPageFromDrawer(AppPage.ADVANCED_SETTINGS) },
                        onToggleFloating = {
                            scope.launch { drawerState.close() }
                            if (FloatingService.isRunning) {
                                FloatingService.stop(context)
                                floatingOn = false
                                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.floating_assistant_off"))
                            } else {
                                if (!android.provider.Settings.canDrawOverlays(context)) {
                                    try {
                                        val intent = Intent(
                                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            "package:${context.packageName}".toUri()
                                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                        context.startActivity(intent)
                                        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.grant_overlay_permission_then_enable_again"))
                                    } catch (e: Exception) {
                                        AgentLogger.log(
                                            "ERR",
                                            "打开悬浮窗权限设置失败：${e.describe}"
                                        )
                                    }
                                } else {
                                    FloatingService.start(context)
                                    FloatingService.setBallVisible(false)
                                    floatingOn = true
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.floating_assistant_on"))
                                }
                            }
                        },
// 手机端排版 从顶栏挪进来的入口
                        onOpenSubList = {
                            scope.launch { drawerState.close() }
                            subListOpen = true
                        },
                        onOpenHistory = {
                            scope.launch { drawerState.close() }
                            currentPage = AppPage.HISTORY
                        },
                        onOpenLog = { openPageFromDrawer(AppPage.LOG) },
                        // 会话专用提示词入口
                        onOpenSessionPrompt = {
                            // 没有当前会话时旧实现直接置 showSessionPrompt=true，
                            // 而渲染条件要求 currentSessionId != null → 什么都没发生。
                            // 让用户知道要先开一个会话，而不是点了没反应。
                            if (currentSessionId == null) {
                                notifyToast(
                                    context,
                                    net.xinkong.furagent.shared.i18n.Localization.t("ui.no_conversations_yet")
                                )
                            } else {
                                scope.launch {
                                    drawerState.close()
                                    delay(180.milliseconds)
                                    showSessionPrompt = true
                                }
                            }
                        }
                    )
                }
            }
        ) {
            Scaffold(
                topBar = {
                    Column(
                        // edge-to-edge 下 Scaffold 的 contentWindowInsets 被设成 0，
                        // TopAppBar 不会自动为状态栏留白，标题会钻到状态栏下面。
                        // 主聊天页顶栏统一在这里补 padding（功能页走 PocoPageTopBar）。
                        Modifier.statusBarsPadding()
                    ) {
                        TopAppBar(
                            navigationIcon = {
                                IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                    Icon(Icons.Default.Menu, contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("nav.open_menu"))
                                }
                            },
                            title = {
                                Column {
                                    // 标题不再兼职打开抽屉：左侧菜单按钮已经是唯一入口，
                                    // 与桌面端一致，避免「点标题也弹抽屉」的多余交互。
                                    Text(
                                        net.xinkong.furagent.shared.i18n.Localization.t("app.name"),
                                        fontWeight = FontWeight.Black,
                                        fontSize = 20.sp,
                                        letterSpacing = (-0.5).sp,
                                        color = MaterialTheme.colorScheme.onBackground
                                    )
                                    // 副标题只在「非日常状态」出现：免提 / 工作中。
                                    // 平时只显示模型名，顶栏保持安静（主流客户端做法）
                                    Crossfade(
                                        targetState = when {
                                            autoChatMode -> net.xinkong.furagent.shared.i18n.Localization.t("mode.handsfree")
                                            isLoading -> net.xinkong.furagent.shared.i18n.Localization.t("label.working")
                                            else -> if (balanceSnapshot?.text.isNullOrBlank()) {
                                                currentProfileName
                                            } else {
                                                "$currentProfileName(余额:${balanceSnapshot!!.text})"
                                            }
                                        },
                                        animationSpec = furSpec(Motion.NORMAL_MS),
                                        label = "subtitle"
                                    ) { subtitle ->
                                        Text(
                                            subtitle,
                                            fontSize = 11.sp,
                                            color = if (autoChatMode || isLoading)
                                                MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            },
                            actions = {
                                // 子会话出口 在子会话里直接给一个返回按钮，
                                // 不用再拉开抽屉找「子代理」列表，也不用按返回键退应用。
                                if (inSubSessionForBack) {
                                    IconButton(onClick = {
                                        val back = SubSessionNavigator.originId
                                        if (back != null) {
                                            SubSessionNavigator.open?.invoke(back)
                                        } else {
                                            val main = sessionList.firstOrNull { !it.id.startsWith("sub_") }
                                            if (main != null) {
                                                currentSessionId = main.id
                                                chatHistory = SessionStore.load(context, main.id)?.messages
                                                    ?: emptyList()
                                                currentSessionCreatedAt = main.createdAt
                                            }
                                        }
                                    }) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.back_to_parent_session"),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                // 手机端排版 顶栏只留搜索 / 会话列表 / 设置，避免窄屏把标题挤成竖排。
                                // 子代理 / 修改历史 / 日志 收进侧边抽屉。
                                IconButton(onClick = { showSearch = !showSearch; if (!showSearch) searchQuery = "" }) {
                                    Icon(
                                        if (showSearch) Icons.Default.Close else Icons.Default.Search,
                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.search"),
                                        tint = MaterialTheme.colorScheme.onBackground
                                    )
                                }
                                IconButton(onClick = { currentPage = AppPage.SESSIONS }) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.List,
                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_list"),
                                        tint = MaterialTheme.colorScheme.onBackground
                                    )
                                }
                                IconButton(onClick = { currentPage = AppPage.SETTINGS }) {
                                    Icon(
                                        Icons.Default.Settings,
                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.settings"),
                                        tint = MaterialTheme.colorScheme.onBackground
                                    )
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = Color.Transparent,
                                titleContentColor = MaterialTheme.colorScheme.onBackground
                            )
                        )
                        if (showSearch) {
                            // 复用项目表单标准组件 OutlinedTextField（Dialogs / 编辑对话框同款），
                            // 加 remember，避免每次重组都全量遍历长会话
                            val matchCount = remember(searchQuery, chatItems) {
                                if (searchQuery.isNotBlank()) chatItems.count { item ->
                                    when (item) {
                                        is ChatListItem.Single -> item.msg.content.contains(searchQuery, ignoreCase = true)
                                        is ChatListItem.ToolsGroup -> item.items.any { it.content.contains(searchQuery, ignoreCase = true) }
                                        is ChatListItem.WorkProcess -> item.items.any { it.content.contains(searchQuery, ignoreCase = true) }
                                        is ChatListItem.DateSeparator -> item.displayText.contains(searchQuery, ignoreCase = true)
                                    }
                                } else 0
                            }
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Search,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                placeholder = { Text(net.xinkong.furagent.shared.i18n.Localization.t("nav.search_hint")) },
                                trailingIcon = if (searchQuery.isNotBlank()) {
                                    {
                                        Text(
                                            "$matchCount 条",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                } else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(0.5.dp)
                                .background(glassDivider())
                        )
                    }
                },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0)
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = padding.calculateTopPadding())
                        // 输入框被键盘盖住
                        // imePadding 必须加在外层 Box 上：Column（列表）和输入框 Box
                        // 都是它的子元素，这样两者一起随键盘上移。
                        // 之前加在 Column 上，输入框不在 Column 内，所以没被顶上去。
                        .imePadding()
                ) {
                    Column(
                        Modifier
                            .fillMaxSize()
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(
                                start = 16.dp, end = 16.dp, top = 12.dp,
                                bottom = dynamicBottomPadding
                            ),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                        if (isSwitchingSession) {
                            item(key = "switching") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().height(200.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(32.dp),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        } else if (chatItems.isEmpty() &&
                            currentThinking.isEmpty() &&
                            streamingText.isEmpty()
                        ) {
                            item(key = "empty", contentType = "empty") {
                                EmptyStatePlaceholder(
                                    hasApiKey = currentProfileValue != null && currentProfileValue.apiKey.isNotBlank(),
                                    onOpenSettings = { currentPage = AppPage.SETTINGS },
                                    onPromptClick = { userInput = it }
                                )
                            }
                        }
                        // 团队成员聚合卡：当前会话派生的所有子代理汇总成一行（对齐 WorkBuddy）。
                        val hasTeam = chatHistory.any {
                            it.type == "tool_result" && it.content.startsWith("SUB_SESSION:")
                        }
                        if (hasTeam) {
                            item(key = "team_members") {
                                val teamSubs = remember(chatHistory) {
                                    net.xinkong.furagent.shared.util.SubSessionInfo.collectFromTexts(
                                        chatHistory.filter { it.type == "tool_result" }.map { it.content }
                                    )
                                }
                                val progress by SubSessionProgress.state.collectAsState()
                                val members = teamSubs.map { sub ->
                                    // 按 id 匹配进度，不按 title：同名子代理会串台（A 完成后 B 显示 A 的 snippet）。
                                    val agent = progress.agents.firstOrNull { it.id == sub.id }
                                    val running = progress.running && agent != null
                                    val lastResult = progress.results[sub.id]
                                    val currentPhase = agent?.phase.orEmpty()
                                    val currentSnippet = agent?.snippet.orEmpty()
                                    val finalText = (lastResult?.summary ?: sub.summary).take(200)
                                    val steps = buildList {
                                        if (agent != null && agent.steps > 0) {
                                            add(net.xinkong.furagent.shared.ui.MemberStep(
                                                title = "已执行 ${agent.steps} 步", done = !running))
                                        }
                                        if (currentPhase.isNotBlank()) {
                                            add(net.xinkong.furagent.shared.ui.MemberStep(
                                                title = currentPhase, done = false, detail = currentSnippet.take(120)))
                                        }
                                        if (!running && finalText.isNotBlank()) {
                                            add(net.xinkong.furagent.shared.ui.MemberStep(
                                                title = net.xinkong.furagent.shared.i18n.Localization.t("team.done"),
                                                done = true, detail = finalText))
                                        }
                                    }
                                    net.xinkong.furagent.shared.ui.TeamMember(
                                        id = sub.id,
                                        name = sub.title,
                                        detail = if (running) (currentSnippet.ifBlank { currentPhase }) else finalText.take(60),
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
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                                )
                            }
                        }
                        itemsIndexed(
                            items = chatItems,
                            // 跨会话隔离：日期分隔线等固定 key（如 "date_今天"）在 A/B 两个
                            // 会话里完全相同，会被 Compose 判定为「保留项」并做位移动画，
                            // 旧会话的 item 因此可能留在新列表里。加上会话前缀后，切会话时
                            // 全部 item 换新 key → 旧项立即移除、新项淡入，不再有复用与残影。
                            key = { _, it -> "${currentSessionId}_${it.key}" },
                            contentType = { _, item ->
                                when (item) {
                                    is ChatListItem.ToolsGroup -> "tools_group"
                                    is ChatListItem.WorkProcess -> "work_process"
                                    is ChatListItem.Single -> item.msg.type
                                    is ChatListItem.DateSeparator -> "date_sep"
                                }
                            }
                        ) { index, item ->
                            // 新消息淡入 + 位移动画（参考主流 AI 客户端）
                            // 切会话时 chatItems 会整表替换：若保留默认淡出，旧会话所有气泡
                            // 会以半透明状态留在布局里（气泡底色本身也是半透明），再被切会话
                            // 后的 scrollToItem 打断动画，就会卡成「烧屏」残影。
                            // 与桌面端 ChatPage.animateItem(fadeOutSpec = null) 对齐：
                            // 被移除的 item 立即消失，新消息淡入照常保留。
                            Box(Modifier.animateItem(fadeOutSpec = null)) {
                            when (item) {
                                is ChatListItem.Single -> {
                                    val msg = item.msg
                                    if (editingMessage?.id == msg.id) {
                                        // 就地编辑：气泡原位换成编辑卡，不再弹居中大 Dialog。
                                        InlineMessageEditor(
                                            messageId = msg.id,
                                            initialContent = msg.content,
                                            onDismiss = { editingMessage = null },
                                            onSave = { newContent ->
                                                val idx = chatHistory.indexOfFirst { it.id == msg.id }
                                                editingMessage = null
                                                if (idx >= 0 && !isLoading && currentProfileValue != null) {
                                                    val truncated = chatHistory.take(idx) +
                                                            ChatMessage(role = "user", content = newContent)
                                                    chatHistory = truncated
                                                    persist()
                                                    startAgent(truncated)
                                                }
                                            }
                                        )
                                    } else {
                                        // 同一分钟内只显示最后一条气泡的时间（与桌面端一致）
                                        val prevBubble = chatItems.getOrNull(index - 1)
                                        val showTime = prevBubble !is ChatListItem.Single ||
                                            prevBubble.msg.timestamp / 60_000L != msg.timestamp / 60_000L
                                        ChatBubble(
                                            message = msg,
                                            showTime = showTime,
                                            onLongPress = {
                                                if (msg.type != "system_note") selectedMessage = msg
                                            },
                                            onImageClick = { path -> viewingImage = path }
                                        )
                                    }
                                }
                                is ChatListItem.ToolsGroup -> {
                                    ToolsGroupBubble(
                                        group = item,
                                        onMessageLongPress = { msg ->
                                            if (msg.type != "system_note") selectedMessage = msg
                                        },
                                        onImageClick = { path -> viewingImage = path }
                                    )
                                }
                                is ChatListItem.WorkProcess -> {
                                    WorkProcessBubble(
                                        group = item,
                                        onMessageLongPress = { msg ->
                                            if (msg.type != "system_note") selectedMessage = msg
                                        },
                                        onImageClick = { path -> viewingImage = path },
                                        // 实时思考归位 运行中把流式思考挂到最后一条工作过程里（
                                        // 即最后一个工具调用之后），在它内部展开显示。
                                        // 之前是丢在气泡外面单独一行、只显示最后一行，
                                        // 既看不出上下文也看不到完整思考。
                                        liveReasoning = if (isLoading &&
                                            item === chatItems.lastOrNull() &&
                                            streamingText.isEmpty()
                                        ) currentReasoning else ""
                                    )
                                }
                                is ChatListItem.DateSeparator -> {
                                    DateSeparatorChip(item.displayText)
                                }
                            }
                            }
                        }
                        // 任务完成结果卡：本次会话编辑过的文件（功能强制常开）
                        if (!isLoading && modifiedFiles.isNotEmpty()) {
                            item(key = "modified_files_result", contentType = "modified_files") {
                                AndroidModifiedFilesCard(
                                    modifiedFiles,
                                    onOpenPath = { openModifiedFile(it) }
                                )
                            }
                        }
                        // 底部状态栏（强制常开）：轮次/步数/token/上下文 + 修改历史入口
                        if (!isLoading && chatHistory.isNotEmpty()) {
                            item(key = "token_status_bar", contentType = "token_bar") {
                                AndroidTokenStatusBar(chatHistory)
                            }
                        }
                        // 深度思考直显 还没出现工作过程气泡时（第一次工具调用之前），
                        // 流式思考没有宿主可挂；而下面的 thinking 气泡又只在 reasoning 为空时显示，
                        // 结果开了深度思考后，从发消息到第一次工具调用之间思考过程完全看不到。
                        val liveReasoningHost = chatItems.lastOrNull() is ChatListItem.WorkProcess
                        if (isLoading && currentReasoning.isNotBlank() && streamingText.isEmpty() && !liveReasoningHost) {
                            item(key = "live_reasoning_standalone", contentType = "thinking") {
                                LiveReasoningStep(currentReasoning)
                            }
                        }
                        // 实时思考 已归位到工作过程末尾（见 WorkProcessBubble 的 liveReasoning），
                        // 不再在气泡外面单独画一行「深度思考」。
                        if (currentThinking.isNotEmpty() && streamingText.isEmpty() &&
                            currentReasoning.isBlank()
                        ) {
                            item(key = "thinking_indicator", contentType = "thinking") {
                                ThinkingBubble(text = currentThinking)
                            }
                        }
                        // 压缩中：灰色系统胶囊，和异常提示同款，不占 AI 气泡、不改聊天记录。
                        if (compacting) {
                            item(key = "compacting_notice", contentType = "system_note") {
                                net.xinkong.furagent.ui.SystemNoteBubble(
                                    ChatMessage(
                                        role = "system",
                                        type = "system_note",
                                        content = net.xinkong.furagent.shared.i18n.Localization.t("ui.compacting_context")
                                    )
                                )
                            }
                        }
                        // 错误状态气泡 与「重试中」同款样式，不是 AI 聊天气泡。
                        // 任务结束后仍保留（onFinish 只清 thinking，不清 error），
                        // 直到用户下次发消息、点重试、手动关闭或切换模型才清。
                        if (currentError.isNotEmpty() && streamingText.isEmpty()) {
                            item(key = "error_indicator", contentType = "error") {
                                ErrorBubble(text = currentError, onRetry = {
                                    // 重新发送最后一条用户消息
                                    val lastUserMsg = chatHistory.lastOrNull { it.role == "user" }?.content
                                    if (!lastUserMsg.isNullOrBlank()) {
                                        startAgent(chatHistory + ChatMessage(role = "user", content = lastUserMsg))
                                    }
                                }, onDismiss = {
                                    AgentRunner.clearError()
                                })
                            }
                        }
                        if (streamingText.isNotEmpty()) {
                            item(key = "streaming_bubble", contentType = "text") {
                                TextBubble(
                                    message = ChatMessage(
                                        role = "assistant",
                                        content = streamingText,
                                        isStreaming = true
                                    ),
                                    onLongPress = { }
                                )
                            }
                        }
                        // 生成中即时显示的用户消息：紧跟正在生成的那条之后，
                        // display-only，不写历史、不打断生成；消费时才正式写入并触发下一轮。
                        queuedInputs.filter { it.first == (currentSessionId ?: "") }.forEachIndexed { idx, q ->
                            item(key = "pending_user_${idx}_${q.second.hashCode()}", contentType = "text") {
                                TextBubble(
                                    message = ChatMessage(role = "user", content = q.second, imagePaths = q.third),
                                    onLongPress = { }
                                )
                            }
                        }
                        // AI 结构化问答：内联卡片（非模态，不遮挡背后 UI）。
                        item(key = "ask_user_card", contentType = "text") {
                            net.xinkong.furagent.shared.ui.AskUserCard(
                                header = net.xinkong.furagent.core.AskUserBroker.pending?.header,
                                question = net.xinkong.furagent.core.AskUserBroker.pending?.question,
                                options = net.xinkong.furagent.core.AskUserBroker.pending?.options ?: emptyList(),
                                onAnswer = { answer -> net.xinkong.furagent.core.AskUserBroker.answer(answer) },
                                onSkip = { net.xinkong.furagent.core.AskUserBroker.answer("用户未回答，请按你认为最合理的方式继续。") },
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                    }

                    // 删除手机端 MiniMap：手机上空间宝贵，不需要这种全局导航条

                    if (!isAtBottom && chatItems.isNotEmpty()) {
                        ExtendedFloatingActionButton(
                            onClick = {
                                scope.launch {
                                    try {
                                        userScrolledUp = false
                                        // 用 Int.MAX_VALUE 而非 chatItems.size - 1：
                                        // LazyColumn 里除 chatItems 还有 status bar / modified files /
                                        // streaming bubble 等额外 item，size-1 滚不到真正底部。
                                        listState.animateScrollToItem(Int.MAX_VALUE)
                                    } catch (_: Exception) {
                                        ensureActive()
                                    }
                                }
                            },
                            icon = { Icon(Icons.Default.VerticalAlignBottom, "回到底部") },
                            text = { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.latest")) },
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                // 固定位置修正 之前写死 132dp，但输入卡片高度是变的
                                // （多行输入 / 图片预览 / 彩盘切换），卡片一高 FAB 就被压上去。
                                // 直接用实测的 inputBar 高度 + 余量。
                                .padding(end = 24.dp, bottom = dynamicBottomPadding + 12.dp)
                        )
                    }

                    // 底部输入卡片（28dp 圆角 + 半透明 + 阴影）
                    // 这是输入框专用形状，不属于"卡片"，不套 PocoCard。
                    val shadowColor = glassShadowColor()
                    // 子代理页面不渲染输入框 不是禁用，是整块不画。
                    // 子会话是 AI 派发的任务上下文，用户没有发消息的场景。
                    if (currentSessionId?.startsWith("sub_") != true) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            // 关键修正：尺寸量在 padding 外层
                            // modifier 链从左到右「由外到内」，
                            // onSizeChanged 之前挂在 .padding(vertical = 12.dp) 后面，
                            // 量到的是扣掉上下 padding 和导航栏后的内层高度，
                            // 比真实高度小了一截，所以 LazyColumn 底部留白不够，
                            // 最后一条（token 状态栏）被输入框压住。
                            // 现在提到 padding 之前，量到的就是占地面积的完整高度。
                            .onSizeChanged { inputBarHeightPx = it.height }
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .shadow(
                                elevation = 12.dp,
                                shape = RoundedCornerShape(Radius.XL),
                                clip = false,
                                ambientColor = shadowColor,
                                spotColor = shadowColor
                            )
                    ) {
                        Surface(
                            color = glassFloatingBg(),
                            shape = RoundedCornerShape(Radius.XL),
                            border = BorderStroke(
                                0.5.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                // 任务进度常驻条：与输入框同层，不随消息列表滚动，也不嵌在 AI 气泡里。
                                // 早期挂在气泡尾部会被挤到最右侧、宽度趋近于零，手机端完全看不见。
                                // 只传**已落库的 assistant 正文**：
                                //  - 不传 streamingText：它每 token 变化，会让 remember 失效、
                                //    每个字都倒序扫 800 条历史，长会话直接卡顿；
                                //  - 过滤工具消息：tool_result 里若含 ```tasks 样本会覆盖真实进度。
                                // 流式期间的半截清单由 stripStreaming 保证不在气泡里闪现。
                                val planTexts = remember(chatHistory) {
                                    chatHistory
                                        .filter { it.role == "assistant" && it.type == "text" }
                                        .map { it.content }
                                }
                                TaskProgressBanner(
                                    historyTexts = planTexts,
                                    sessionKey = currentSessionId ?: "",
                                    modifier = Modifier.padding(bottom = 8.dp)
                                )
                                // ── 分层配色（ChatGPT 式）────────────────────────
                                // 上：输入区，不透明底色（surface），文字直接坐在上面
                                // 下：工具行，另一层底色（surfaceContainerHigh），视觉上「下沉」
                                // 两层之间用 1px 分隔线，避免颜色接近时糊成一片
                                // 外层 Surface 仍保留半透明玻璃感，但内部两层是不透明的，
                                // 这样文字对比度稳定，不会因为背景渐变而忽明忽暗。
                                val inputAreaBg = MaterialTheme.colorScheme.surface
                                val toolRowBg = MaterialTheme.colorScheme.surfaceContainerHigh
                                val layerDivider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                AnimatedVisibility(
                                    visible = autoChatMode,
                                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.QUICK_MS)),
                                    exit = shrinkVertically(furSpec(Motion.QUICK_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                                        shape = RoundedCornerShape(Radius.LG),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.Default.RecordVoiceOver,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                when {
                                                    isLoading -> net.xinkong.furagent.shared.i18n.Localization.t("ai.replying")
                                                    isSpeaking -> net.xinkong.furagent.shared.i18n.Localization.t("ai.speaking")
                                                    else -> net.xinkong.furagent.shared.i18n.Localization.t("input.handsfree_listening")
                                                },
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(
                                                onClick = {
                                                    autoChatMode = false
                                                    SpeechHelper.stop()
                                                    if (isLoading) stopAgent()
                                                },
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                                            ) {
                                                Icon(Icons.Default.Stop, null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.exit"), fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                }

                                AnimatedVisibility(
                                    visible = isSpeaking && !autoChatMode,
                                    enter = expandVertically(furSpec(Motion.NORMAL_MS)) + fadeIn(furSpec(Motion.QUICK_MS)),
                                    exit = shrinkVertically(furSpec(Motion.QUICK_MS)) + fadeOut(furSpec(Motion.QUICK_MS))
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                        shape = RoundedCornerShape(Radius.LG),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.AutoMirrored.Filled.VolumeUp,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                "AI 正在朗读…",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(
                                                onClick = { SpeechHelper.stop() },
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                                            ) {
                                                Icon(Icons.Default.Stop, null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.stop"), fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                }

                                if (pendingPickedImages.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        pendingPickedImages.forEach { path ->
                                            val bmp by produceState<Bitmap?>(initialValue = null, path) {
                                                value = withContext(Dispatchers.IO) {
                                                    try {
                                                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                                                        BitmapFactory.decodeFile(path, opts)
                                                    } catch (_: Exception) { null }
                                                }
                                            }
                                            val b = bmp
                                            if (b != null) {
                                                Box {
                                                    Image(
                                                        bitmap = b.asImageBitmap(),
                                                        contentDescription = null,
                                                        modifier = Modifier
                                                            .size(52.dp)
                                                            .clip(RoundedCornerShape(Radius.XS))
                                                            .clickable { viewingImage = path },
                                                        contentScale = ContentScale.Crop
                                                    )
                                                    Icon(
                                                        Icons.Default.Close,
                                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.remove"),
                                                        tint = Color.White,
                                                        modifier = Modifier
                                                            .size(24.dp)
                                                            .align(Alignment.TopEnd)
                                                            .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                                                            .clickable {
                                                                pendingPickedImages = pendingPickedImages - path
                                                            }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                    // DeepSeek 式布局 一个圆角容器：
                                    //   上：输入区（占满宽度，多行）
                                    //   下：左 = 深度思考 / 模型选择 chip，右 = 语音/附件/发送
                                    // chip 在容器内部，不再飘在外面占额外一行。
                                    // 融合式 输入区不自带底色/边框，直接坐在外层玻璃容器上；
                                    // 聚焦时仅轻微提亮底色，避免"卡中卡"的割裂感。
                                    // 子代理只读 子会话是 AI 派发的任务上下文，用户不能直接发消息，
                                    // 否则会污染子代理的上下文（AI 追问走 run_sub_session 的 session_id）。
                                    // 输入框直接禁用，而不是等你敲完一大段再告诉你“只读”。
                                    val inSubSession = currentSessionId?.startsWith("sub_") == true
                                    OutlinedTextField(
                                        value = userInput,
                                        onValueChange = { if (!inSubSession) userInput = it },
                                        enabled = !inSubSession,
                                        placeholder = {
                                            Text(
                                                if (inSubSession) net.xinkong.furagent.shared.i18n.Localization.t("input.sub_session")
                                                else if (autoChatMode) net.xinkong.furagent.shared.i18n.Localization.t("input.handsfree")
                                                else net.xinkong.furagent.shared.i18n.Localization.t("input.placeholder"),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    .copy(alpha = 0.6f)
                                            )
                                        },
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = MaterialTheme.colorScheme.onSurface,
                                            lineHeight = 21.sp
                                        ),
                                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                            imeAction = androidx.compose.ui.text.input.ImeAction.Default
                                        ),
                                        singleLine = false,
                                        maxLines = 8,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 46.dp, max = 100.dp)
                                            // 输入区不透明底色：与下方工具行形成两层
                                            .background(inputAreaBg),
                                        shape = RoundedCornerShape(Radius.XL),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            // 永不变色：聚焦/未聚焦都是透明，
                                            // 底色由外层 .background(inputAreaBg) 提供
                                            focusedContainerColor = Color.Transparent,
                                            unfocusedContainerColor = Color.Transparent,
                                            focusedBorderColor = Color.Transparent,
                                            unfocusedBorderColor = Color.Transparent,
                                            cursorColor = MaterialTheme.colorScheme.primary
                                        )
                                    )

                                        // 两层之间的分隔线
                                        HorizontalDivider(
                                            thickness = 1.dp,
                                            color = layerDivider
                                        )

                                        // 底部工具行：左 chip，右按钮
                                        // 独立底色（toolRowBg），与上方输入区区分开
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .background(toolRowBg)
                                                .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            // 模型胶囊：点开弹面板（模型选择 + 推理强度滑块）
                                            ModelSettingsButton(
                                                modelName = currentProfileValue?.name ?: "未配置",
                                                profiles = settings.chatProfiles().map { it.id to it.name },
                                                currentProfileId = settings.currentProfileId,
                                                onSelectProfile = { id ->
                                                    val newSettings = settings.copy(currentProfileId = id)
                                                    settings = newSettings
                                                    SettingsStore.save(prefs, newSettings)
                                                    // 换模型 = 开始新尝试：上一次针对旧配置的错误不再挂着
                                                    AgentRunner.clearError()
                                                },
                                                thinkingLevel = settings.thinkingLevel,
                                                supportsThinking = currentProfileValue?.supportsThinking != false,
                                                onThinkingLevelChange = { level ->
                                                    val newSettings = settings.copy(thinkingLevel = level)
                                                    settings = newSettings
                                                    SettingsStore.save(prefs, newSettings)
                                                }
                                            )

                                            Spacer(Modifier.weight(1f))

                                            if (!autoChatMode) {
                                                IconButton(
                                                    onClick = { startVoiceInput() },
                                                    enabled = !isLoading,
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Default.Mic,
                                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.voice_input"),
                                                        modifier = Modifier.size(18.dp),
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }

                                            // 上下文用量：放在添加附件按钮左边，点开是占用明细面板。
                                            ContextUsageChip(
                                                ratio = ctxUsage.ratio,
                                                compactRatio = net.xinkong.furagent.shared.CompactionPolicy.normalize(settings.compactRatioPercent),
                                                expanded = showCtxPanel,
                                                onToggle = { showCtxPanel = !showCtxPanel },
                                                onDismiss = { showCtxPanel = false },
                                                panel = {
                                                    ContextUsagePanelContent(
                                                        usage = ctxUsage,
                                                        budgetK = ctxUsage.budgetK,
                                                        onBudgetChange = { k ->
                                                            val ns = settings.copy(contextTokenBudgetK = k)
                                                            settings = ns
                                                            SettingsStore.save(prefs, ns)
                                                            // 用 setBudgetK 记住用户设定，避免被 Agent
                                                            // 每轮 report 的旧 settings 快照覆盖回去。
                                                            ContextUsageStore.setBudgetK(k)
                                                        },
                                                        compactRatioPercent = settings.compactRatioPercent,
                                                        onCompactRatioChange = { p ->
                                                            val ns = settings.copy(compactRatioPercent = p)
                                                            settings = ns
                                                            SettingsStore.save(prefs, ns)
                                                        },
                                                        onCompactNow = {
                                                            // 当场压缩：面板内 loading，完成后摘要条常驻。
                                                            ContextUsageStore.startCompact()
                                                        },
                                                        onDismiss = { showCtxPanel = false }
                                                    )
                                                }
                                            )
                                            Spacer(Modifier.width(4.dp))

                                            IconButton(
                                                onClick = {
                                                    keyboardController?.hide()
                                                    showMorePanel = true
                                                },
                                                enabled = !isLoading,
                                                modifier = Modifier.size(34.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.Add,
                                                    contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.more_features"),
                                                    modifier = Modifier.size(20.dp),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }

                                            Spacer(Modifier.width(2.dp))

                                            if (isLoading) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    val curQueuedCount = queuedInputs.count { it.first == (currentSessionId ?: "") }
                                                    if (curQueuedCount > 0) {
                                                        Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.queue_p_p1", curQueuedCount), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                                                        Spacer(Modifier.width(4.dp))
                                                    }
                                                    if (userInput.isNotBlank() || pendingPickedImages.isNotEmpty()) {
                                                        FilledIconButton(
                                                            onClick = {
                                                                val qSid = currentSessionId ?: ""
                                                                queuedInputs = queuedInputs + Triple(qSid, userInput.trim(), pendingPickedImages)
                                                                notifyToast(context, "已加入队列（第 ${queuedInputs.count { it.first == qSid }} 条）")
                                                                userInput = ""
                                                            },
                                                            modifier = Modifier.size(38.dp),
                                                            shape = CircleShape,
                                                            colors = IconButtonDefaults.filledIconButtonColors(
                                                                containerColor = MaterialTheme.colorScheme.primary,
                                                                contentColor = MaterialTheme.colorScheme.onPrimary
                                                            )
                                                        ) {
                                                            Icon(Icons.AutoMirrored.Filled.Send, "加入队列", modifier = Modifier.size(18.dp))
                                                        }
                                                        Spacer(Modifier.width(4.dp))
                                                    }
                                                    FilledIconButton(
                                                        onClick = { stopAgent() },
                                                        modifier = Modifier.size(38.dp),
                                                        shape = CircleShape,
                                                        colors = IconButtonDefaults.filledIconButtonColors(
                                                            containerColor = MaterialTheme.colorScheme.error,
                                                            contentColor = MaterialTheme.colorScheme.onError
                                                        )
                                                    ) {
                                                        Icon(
                                                            Icons.Default.Stop,
                                                            contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.stop_generating"),
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                }
                                            } else {
                                                val canSend = userInput.isNotBlank() || pendingPickedImages.isNotEmpty()
                                                // 渐变淡入：从「不可发」到「可发」时不会硬切
                                                val sendGradAlpha by animateFloatAsState(
                                                    targetValue = if (canSend) 1f else 0f,
                                                    animationSpec = furSpec(Motion.NORMAL_MS),
                                                    label = "sendButtonGradient"
                                                )
                                                Box(
                                                    Modifier
                                                        .size(38.dp)
                                                        .clip(CircleShape)
                                                        .background(
                                                            SolidColor(
                                                                MaterialTheme.colorScheme.surfaceVariant
                                                            )
                                                        )
                                                        .background(FluidGradient.diagonal(alpha = sendGradAlpha))
                                                        .clickable(enabled = canSend) {
                                                            sendMessageInternal(userInput, pendingPickedImages)
                                                        },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        Icons.AutoMirrored.Filled.Send,
                                                        contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("ui.send"),
                                                        tint = if (canSend) Color.White
                                                               else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                }
            }

        // 整屏 Page 浮层
        // P2 #1：页面级 slide+fade 与页内 KNOWLEDGE tab 淡入叠加；减弱动效下 0ms。
        val reduceMotion = LocalReducedMotion.current
        val pageInMs = Motion.duration(Motion.SLOW_MS, reduceMotion)
        val pageOutMs = Motion.duration(Motion.NORMAL_MS, reduceMotion)
        val pageFadeMs = Motion.duration(Motion.NORMAL_MS, reduceMotion)
        AnimatedContent(
            targetState = currentPage,
            transitionSpec = {
                // slide + fade：从任意页面进入 KNOWLEDGE 也有可见过渡。
                // 必须显式关掉 SizeTransform 的 clip，否则新旧内容尺寸不同时
                // AnimatedContent 会裁剪并缩放内容，观感就是"画面缩小"。
                val enterFade = fadeIn(tween(pageFadeMs, easing = FastOutSlowInEasing))
                val exitFade = fadeOut(tween(pageFadeMs, easing = FastOutSlowInEasing))
                if (targetState != null) {
                    (slideInHorizontally(
                        animationSpec = tween(pageInMs, easing = FastOutSlowInEasing),
                        initialOffsetX = { it }
                    ) + enterFade) togetherWith
                            (slideOutHorizontally(
                                animationSpec = tween(pageOutMs, easing = FastOutSlowInEasing),
                                targetOffsetX = { it }
                            ) + exitFade)
                } else {
                    (slideInHorizontally(
                        animationSpec = tween(pageInMs, easing = FastOutSlowInEasing),
                        initialOffsetX = { -it }
                    ) + enterFade) togetherWith
                            (slideOutHorizontally(
                                animationSpec = tween(pageOutMs, easing = FastOutSlowInEasing),
                                targetOffsetX = { it }
                            ) + exitFade)
                }.using(SizeTransform(clip = false))
            },
            label = "pageTransition",
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            if (page != null) {
                // 滑动返回手势：从左边缘向右滑动关闭页面
                val swipeOffset = remember { androidx.compose.animation.core.Animatable(0f) }
                val density = LocalDensity.current
                val edgeThresholdPx = with(density) { 24.dp.toPx() }
                val dismissThresholdPx = with(density) { 120.dp.toPx() }
                Box(
                    Modifier
                        .fillMaxSize()
                        .offset { IntOffset(swipeOffset.value.toInt(), 0) }
                        .pointerInput(page) {
                            // 网页预览页：横滑手势全部让给网页（页面内拖拽/横滑不再被
                            // 外层"右滑返回"抢走），关闭页面交给页内返回键与 BackHandler
                            if (page == AppPage.WEBVIEW) return@pointerInput
                            detectHorizontalDragGestures(
                                onDragStart = { /* 不限制起点，整个页面都可以右滑返回 */ },
                                onDragEnd = {
                                    scope.launch {
                                        if (swipeOffset.value > dismissThresholdPx) {
                                            // 过阈值直接交棒退出动画：AnimatedContent 的 slideOut+fadeOut
                                            // 从手势当前位置无缝续接。不能先 animateTo 屏外再置 null——
                                            // 那会让退出动画从原点重播（内容弹回再飞），出现"拽着跑"的鬼畜
                                            currentPage = null
                                        } else {
                                            swipeOffset.animateTo(
                                                targetValue = 0f,
                                                animationSpec = Motion.timed<Float>(Motion.NORMAL_MS, reduceMotion)
                                            )
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        swipeOffset.animateTo(
                                            targetValue = 0f,
                                            animationSpec = Motion.timed<Float>(Motion.NORMAL_MS, reduceMotion)
                                        )
                                    }
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    change.consume()
                                    scope.launch {
                                        val newOffset =
                                            (swipeOffset.value + dragAmount).coerceIn(0f, size.width.toFloat())
                                        swipeOffset.snapTo(newOffset)
                                    }
                                }
                            )
                        }
                ) {
                when (page) {
                    AppPage.WEBVIEW -> AndroidWebViewerPage(
                        url = webViewerUrl,
                        onBack = { currentPage = null }
                    )

                    // B1 三合一：MEMORY/DIARY/KNOWLEDGE 三入口收敛为 KnowledgeHub 页内分段。
                    AppPage.MEMORY, AppPage.DIARY, AppPage.KNOWLEDGE -> KnowledgeHub(
                        onBack = { currentPage = null },
                        initialSection = when (currentPage) {
                            AppPage.MEMORY -> net.xinkong.furagent.shared.ui.KnowledgeSection.MEMORY
                            AppPage.DIARY -> net.xinkong.furagent.shared.ui.KnowledgeSection.DIARY
                            else -> net.xinkong.furagent.shared.ui.KnowledgeSection.DOCS
                        }
                    )

                    AppPage.PERMISSIONS -> PermissionsPage(onBack = { currentPage = null })
                    AppPage.ENHANCEMENTS -> EnhancementsPage(onBack = { currentPage = null })

                    AppPage.SESSIONS -> SessionsPage(
                        sessions = sessionList,
                        currentId = currentSessionId,
                        onSelect = { id ->
                            switchToSession(id)
                            currentPage = null
                        },
                        onDelete = { id -> pendingDeleteSessionId = id },
                        onDeleteBatch = { ids ->
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    if (ids.contains(currentSessionId)) {
                                        AgentRunner.cancel(context)
                                    }
                                    ids.forEach { id -> SessionStore.delete(context, id) }
                                    SessionSummarizer.pruneState(context)
                                }
                                sessionList = SessionStore.listHistory(context)
                                if (ids.contains(currentSessionId)) {
                                    val next = sessionList.firstOrNull()
                                    if (next != null) {
                                        currentSessionId = next.id
                                        val loaded = SessionStore.load(context, next.id)
                                        chatHistory = loaded?.messages ?: emptyList()
                                        currentSessionCreatedAt = loaded?.createdAt ?: System.currentTimeMillis()
                                    } else {
                                        startNewSession()
                                    }
                                }
                            }
                        },
                        onRename = { id, title ->
                            SessionStore.rename(context, id, title)
                            sessionList = SessionStore.listHistory(context)
                        },
                        onExport = { id -> exportSessionId = id },
                        onDuplicate = { id -> duplicateSession(id) },
                        onImport = { importSingleSessionFromFile() },
                        onCreate = { startNewSession(); currentPage = null },
                        onCreateInGroup = { gid -> startNewSession(gid); currentPage = null },
                        onBack = { currentPage = null },
                        onRefresh = { sessionList = SessionStore.listHistory(context) }
                    )

                    AppPage.SCHEDULES -> SchedulesPage(onBack = { currentPage = null })
                    AppPage.LOG -> LogConsolePage(
                        logs = AgentLogger.logs,
                        onClear = { AgentLogger.clear() },
                        onClearCrash = { CrashStore.clear(context); crashInfo = null },
                        onBack = { currentPage = null }
                    )

                    AppPage.SETTINGS -> SettingsPage(
                        settings = settings,
                        maxTurns = maxTurns,
                        themeMode = themeMode,
                        hasUpdate = updateInfo?.hasUpdate == true,
                        onCheckUpdate = {
                            scope.launch {
                                val ver = try {
                                    context.packageManager
                                        .getPackageInfo(context.packageName, 0).versionName ?: ""
                                } catch (e: Exception) {
                                    ""
                                }
                                if (ver.isBlank()) {
                                    notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_to_read_version"))
                                } else {
                                    UpdateChecker.check(
                                        ver,
                                        UpdateChecker.Platform.ANDROID,
                                        force = true
                                    )
                                        .onSuccess { info ->
                                            updateInfo = info
                                            notifyToast(
                                                context,
                                                if (info.hasUpdate) {
                                                    "发现新版本 ${info.latestVersion}"
                                                } else {
                                                    "已是最新版本 ${info.currentVersion}"
                                                }
                                            )
                                        }
                                        .onFailure {
                                            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.check_failed_verify_network"))
                                        }
                                }
                            }
                        },
                        onDownloadUpdate = {
                            downloadUpdateApk(context, scope, updateInfo)
                        },
                        onThemeModeChanged = { newMode ->
                            themeMode = newMode
                            onThemeModeChanged(newMode)
                        },
                        onBack = {
                            currentPage = null
                            settings = SettingsStore.load(prefs)
                            maxTurns = prefs.getInt("max_turns", 20)
                        },
                        onSettingsChanged = { newTurns, newSettings ->
                            maxTurns = newTurns
                            settings = newSettings
                            prefs.edit { putInt("max_turns", newTurns) }
                            SettingsStore.save(prefs, newSettings)
                            try {
                                AndroidHttpFileServer.setReceiveDir(newSettings.pcReceiveDir)
                            } catch (e: Exception) {
                                AgentLogger.log(
                                    "BRIDGE",
                                    "更新接收目录失败：${e.describe}"
                                )
                            }
                        }
                    )

                    AppPage.ADVANCED_SETTINGS -> AdvancedSettingsPage(
                        settings = settings,
                        onBack = {
                            currentPage = null
                            settings = SettingsStore.load(prefs)
                        },
                        onSettingsChanged = { newSettings ->
                            settings = newSettings
                            SettingsStore.save(prefs, newSettings)
                        },
                        onImportRequested = { json ->
                            currentPage = null
                            pendingImportJson = json
                        },
                        onOpenPermissions = {
                            currentPage = AppPage.PERMISSIONS
                        },
                        onOpenEnhancements = {
                            currentPage = AppPage.ENHANCEMENTS
                        },
                        onOpenEnvStore = {
                            currentPage = AppPage.ENV_STORE
                        }
                    )

                    AppPage.FEATURES -> FeaturesPage(
                        disabledTools = settings.disabledTools,
                        onDisabledToolsChange = { newSet ->
                            val newSettings = settings.copy(disabledTools = newSet)
                            settings = newSettings
                            SettingsStore.save(prefs, newSettings)
                        },
                        onBack = { currentPage = null },
                        currentSessionId = currentSessionId.orEmpty()
                    )

                    AppPage.ENV_STORE -> EnvStorePage(onBack = { currentPage = null })

                    AppPage.PC_HUB -> PcHubPage(
                        settings = settings,
                        onSettingsChanged = { newSettings ->
                            settings = newSettings
                            SettingsStore.save(prefs, newSettings)
                            try {
                                AndroidHttpFileServer.setReceiveDir(newSettings.pcReceiveDir)
                            } catch (_: Exception) { }
                        },
                        onBack = { currentPage = null }
                    )

                    AppPage.HISTORY -> HistoryPage(onBack = { currentPage = null })
                }
                } // Box (swipe gesture)
            }
        }

        // 编辑页宿主：asPage=true 的编辑弹窗以常规页面呈现，盖在普通 AppPage 之上。
        // 声明在 Page 浮层之后、Toast 之前：编辑页盖住功能页，Toast 仍能浮在编辑页上方。
        net.xinkong.furagent.ui.EditorPageHost()

        // 全局轻提示浮层（右上角）。必须在整屏 Page 浮层**之后**声明——
        // Compose 里后声明的画在上层，否则打开任意功能页时 toast 会被全屏页盖住看不见。
        // Onboarding 全屏引导仍在其后，保证引导期间不被 toast 打断。
        ToastHost(
            alignment = Alignment.TopEnd,
            modifier = Modifier
                .statusBarsPadding()
                // 避开顶栏：top 8dp 会让 toast 正好压在顶栏右侧的搜索/设置按钮上，
                // 弹出期间按钮点不到。顶栏含副标题约 72dp，下移到其下方。
                .padding(top = 80.dp, end = 16.dp)
        )

        // Onboarding overlay（最外层，盖住抽屉 + Page + 输入框）
        when (onboardingStage) {
            "permissions" -> OnboardingPermissionsFlow(
                onFinished = {
                    prefs.edit { putBoolean("onboarding_permissions_done", true) }
                    onboardingStage = if (
                        prefs.getBoolean("onboarding_guide_done", false)
                    ) "done" else "guide"
                }
            )
            "guide" -> OnboardingGuideDialog(
                onFinished = {
                    prefs.edit { putBoolean("onboarding_guide_done", true) }
                    onboardingStage = "done"
                }
            )
            else -> Unit
        }
    }

/**
 * 安全打开外部链接。
 *
 * 设备上没有能处理该 scheme 的应用时 startActivity 会抛
 * ActivityNotFoundException，这里统一兜住并记日志，避免点按钮直接崩。
 */
internal fun openUrlSafely(context: Context, url: String, label: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    } catch (e: Exception) {
        AgentLogger.log("ERR", "打开 $label 失败：${e.describe}")
    }
}

/**
 * 等待安装的 APK。
 *
 * 用户被跳去「安装未知应用」设置页时，把 apk 路径记在这里；
 * 回到 App 的 ON_RESUME 里检查权限，已授权就直接拉起安装器，
 * 省得用户再点一次「下载更新」。
 */
private var pendingInstallApk: File? = null

/**
 * 下载更新包并提示安装。
 *
 * 从设置页「关于我们」的「下载更新」按钮调用。
 * 存到 /sdcard/FurAgent/downloads/，下载过程用常驻通知显示实时进度，
 * 下完点通知进系统安装器。
 *
 * 安装前必须确认「未知来源安装」权限（Android 8.0+ 是 per-app 授权），
 * 没授权就跳系统设置页让用户开，回来后由 onResume 重新触发安装。
 */
private fun downloadUpdateApk(
    context: Context,
    scope: CoroutineScope,
    info: UpdateInfo?
) {
    val url = info?.downloadUrl
    if (url.isNullOrBlank()) {
        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.no_installer_found_opened_update_page"))
        openUrlSafely(context, UpdateChecker.RELEASES_URL, "更新页面")
        return
    }
    scope.launch {
        // URL 末段可能带 query（app.apk?token=xx）或非法字符，不能直接当文件名。
        val rawName = url.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').ifBlank { "FurAgent-${info.latestVersion}.apk" }
        val name = rawName.replace("[\\/:*?\"<>|]".toRegex(), "_")
        val dir = File("/sdcard/FurAgent/downloads")
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, name)

        // 申请一个专属通知槽位，并行下载时互不覆盖
        val slotKey = target.absolutePath
        val slot = NotificationHelper
            .acquireDownloadSlot(slotKey)

        // 进度节流：最多每 300ms 刷一次通知，避免高频 notify 卡顿
        var lastNotifyAt = 0L
        val result = try {
            net.xinkong.furagent.shared.util.DownloadEngine.download(
                url = url,
                target = target,
                threads = 4,
                onProgress = { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastNotifyAt >= 300L || (total > 0 && done >= total)) {
                        lastNotifyAt = now
                        NotificationHelper
                            .showDownloadProgress(context, name, done, total, slotId = slot)
                    }
                }
            )
        } finally {
            // 无论成败都撤掉进度通知并归还槽位
            NotificationHelper
                .cancelDownloadProgress(context, slot)
            NotificationHelper
                .releaseDownloadSlot(slotKey)
        }

        if (result.ok) {
            installApk(context, target)
        } else {
            notifyToast(context, "下载失败：${result.message}")
        }
    }
}

/**
 * 拉起系统安装器。
 *
 * Android 8.0+ 每个应用要单独申请「安装未知应用」权限，
 * 没授权时直接 startActivity 会被系统静默拦掉（或抛异常），
 * 所以先查 canRequestPackageInstalls()，没有就跳设置页。
 */
private fun installApk(context: Context, apk: File) {
    // 1. 权限检查（minSdk 31 起恒需，旧 API 26 分支已移除）
    run {
        if (!context.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apk
            notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.allow_furagent_to_install_apps_first"))
            try {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "跳转安装权限设置失败：${e.describe}"
                )
                notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_open_settings_enable_manually_via_settings_apps_speci"))
            }
            return
        }
    }

    // 2. 拉起安装器
    try {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        pendingInstallApk = null
    } catch (e: Exception) {
        AgentLogger.log(
            "ERR",
            "拉起安装器失败：${e.describe}"
        )
        // 兜底：发通知让用户手动点
        NotificationHelper.showApkInstall(context, apk)
        notifyToast(context, net.xinkong.furagent.shared.i18n.Localization.t("ui.cannot_install_directly_a_notification_was_sent_tap_it_to_in"))
    }
}

/** 子代理入口 + 修改历史对话框 → 已拆到 ui/AndroidDialogs.kt */