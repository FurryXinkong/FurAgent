package net.xinkong.furagent.service

import net.xinkong.furagent.shared.util.describe

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.FloatingChatActivity
import net.xinkong.furagent.MainActivity
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.AgentRunner
import net.xinkong.furagent.shared.data.ChatMessage
import net.xinkong.furagent.shared.util.formatDuration
import net.xinkong.furagent.system.DownloadProgressBus
import net.xinkong.furagent.system.notifyToast

/**
 * 悬浮球前台服务。
 *
 * 两个 View：
 *  1. 球（ballView）—— 可拖动，点击打开悬浮对话
 *  2. 状态面板（bubbleView）—— AI 运行中显示，贴在球旁边
 *
 * ## 状态面板为什么是「小窗」而不是画中画
 *
 * 用户想要的是「窗口最小化后还能看着 AI 干活」。Android 的 PiP 走不通：
 * 进 PiP 后 Activity 会 `onPause`，输入法弹不出来，只剩几个 RemoteAction，
 * 根本没法对话，也没法在 AI 操作别的 App 时留在最上层。
 *
 * 真正合适的是 `TYPE_APPLICATION_OVERLAY` 的悬浮层：它是
 * `FLAG_NOT_FOCUSABLE` 的，不抢焦点，AI 在别的 App 里操作时它一直在，
 * 而且**不会让下层 Activity 失焦**。所以这里的「小窗」= 可拖动、可展开/收起、
 * 可贴边吸附、可触摸穿透的悬浮面板。
 *
 * ## 面板解决的三个抱怨
 *
 *  - 「很多时候我都不知道 AI 说了什么」
 *    → 预览行显示 AI 实际输出（不是只有状态），展开后显示最近几步工具调用。
 *  - 「我想看的话 AI 就会发现他被打扰工作了」
 *    → 点标题行只展开/收起面板，**不跳全屏**。只有显式点「打开对话」才进
 *      FloatingChatActivity。所以「看一眼」不会打断 Agent。
 *  - 「点击悬浮窗会挡住自己的工作」
 *    → 面板可拖动、松手吸附到最近边缘；展开态多一个「穿透」开关，
 *      开启后给窗口加 `FLAG_NOT_TOUCHABLE`，AI 的手势直接穿过面板落到下层 App。
 *
 * 拖动时限制球心（左上角）在屏幕可视范围内，避免被拖出屏幕后不可见。
 */
class FloatingService : Service() {

    companion object {
        private const val CHANNEL_ID = "furagent_floating"
        private const val CHANNEL_NAME = "悬浮助手"
        private const val NOTIFICATION_ID = 3001
        private const val BALL_SIZE_DP = 56
        /** 收起态面板宽度：只留状态行 + 两行预览，尽量不挡屏幕。 */
        private const val BUBBLE_WIDTH_DP = 210
        /** 展开态面板宽度：更多预览 + 步骤 + 操作条。 */
        private const val BUBBLE_EXPANDED_WIDTH_DP = 300
        private const val BUBBLE_GAP_DP = 8

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 悬浮球是否应显示（App 主界面在前台时置 false） */
        private val _ballVisible = MutableStateFlow(true)
        val ballVisible: StateFlow<Boolean> = _ballVisible.asStateFlow()

        fun setBallVisible(visible: Boolean) {
            _ballVisible.value = visible
        }

        fun start(context: Context) {
            val ctx = context.applicationContext
            if (!Settings.canDrawOverlays(ctx)) {
                AgentLogger.log("ERR", "悬浮窗权限未授予")
                return
            }
            try {
                val intent = Intent(ctx, FloatingService::class.java)
                ctx.startForegroundService(intent)
            } catch (e: Exception) {
                AgentLogger.log("ERR", "启动悬浮服务失败：${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.applicationContext.stopService(
                    Intent(context, FloatingService::class.java)
                )
            } catch (e: Exception) {
                AgentLogger.log("ERR", "停止悬浮服务失败：${e.message}")
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null

    // 状态面板（原「状态气泡」，已改造为可展开的小窗）
    private var bubbleView: LinearLayout? = null
    private var bubbleStateText: TextView? = null
    /** AI 输出预览（能看到 AI 说了什么）。 */
    private var bubblePreviewText: TextView? = null
    /** 最近几步工具调用（只在展开时显示，回答「它到底在干什么」）。 */
    private var bubbleStepsText: TextView? = null
    /** 展开时才出现的操作条：打开对话 / 穿透。 */
    private var bubbleFooter: LinearLayout? = null
    private var bubbleDot: View? = null
    private var bubbleExpandBtn: TextView? = null
    private var bubblePassBtn: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    /** 面板是否展开：展开 = 更多预览行 + 步骤列表 + 操作条。 */
    private var panelExpanded: Boolean = false

    /**
     * 触摸穿透。
     *
     * 悬浮层在屏幕最上层，AI 用无障碍手势点击的坐标如果正好落在面板上，
     * 会被面板吃掉，表现为「AI 点了没反应」。开启穿透后给窗口加
     * FLAG_NOT_TOUCHABLE，手势直接穿到下面的 App；球仍然可点，随时关掉。
     */
    private var passThrough: Boolean = false

    /**
     * 面板是否已被用户手动摆放。
     *
     * 默认面板贴着球走（球移动时面板跟随）。一旦用户自己拖过面板，
     * 就停止自动跟随，否则用户刚摆好位置、球一动面板又跳回去，很难用。
     */
    private var panelPinned: Boolean = false

    /** 上一次 isRunning 状态，用于检测"刚刚结束" */
    private var lastRunning: Boolean = false

    /** 当前下载任务：和 AI 状态共用同一块侧边小窗 */
    private var activeDownloads: List<net.xinkong.furagent.shared.util.DownloadSnapshot> = emptyList()

    // 气泡预览缓存：snapshot 高频 emit，takeLast(300) 每次都新建字符串纯浪费。
    // 只有源文本（长度 + 尾部内容）真的变了才重新截取。
    private var previewSrcLen: Int = -1
    private var previewSrcTail: String = ""
    private var previewCached: String = ""

    /** 步骤文本缓存：历史没变就不重算。 */
    private var stepsSrcSize: Int = -1
    private var stepsSrcLastId: String = ""
    private var stepsCached: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            AgentLogger.log("ERR", "悬浮服务 startForeground 失败：${e.message}")
        }

        try {
            showBall()
            isRunning = true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "显示悬浮球失败：${e.message}")
            try {
                notifyToast(
                    applicationContext,
                    "悬浮球显示失败：${e.message ?: "未知错误"}（可能是悬浮窗权限被撤销）"
                )
            } catch (_: Exception) { }
            stopSelf()
            return
        }

        // 观察球可见性
        serviceScope.launch {
            ballVisible.collect { visible ->
                val view = ballView ?: return@collect
                try {
                    view.visibility = if (visible) View.VISIBLE else View.GONE
                } catch (e: Exception) {
                    AgentLogger.log(
                        "SYS",
                        "设置悬浮球可见性失败：${e.describe}"
                    )
                }
                // 球隐藏时面板也隐藏
                if (!visible) {
                    bubbleView?.visibility = View.GONE
                }
            }
        }

        // 观察 AI 状态
        serviceScope.launch {
            AgentRunner.snapshot.collect { snap ->
                updateBubbleState(snap)
            }
        }
        // 下载进度走同一块侧边小窗：AI 没在跑但下载在跑时也要可见
        serviceScope.launch {
            DownloadProgressBus.active.collect { list ->
                activeDownloads = list
                updateBubbleState(AgentRunner.snapshot.value)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        try {
            ballView?.let { windowManager.removeView(it) }
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "移除悬浮球失败（可忽略）：${e.describe}"
            )
        }
        try {
            bubbleView?.let { windowManager.removeView(it) }
        } catch (_: Exception) { }
        ballView = null
        ballParams = null
        bubbleView = null
        bubbleStateText = null
        bubblePreviewText = null
        bubbleStepsText = null
        bubbleFooter = null
        bubbleDot = null
        bubbleExpandBtn = null
        bubblePassBtn = null
        bubbleParams = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun showBall() {
        if (ballView != null) return

        if (!Settings.canDrawOverlays(this)) {
            throw SecurityException("悬浮窗权限已被撤销")
        }

        val size = dp(BALL_SIZE_DP)
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val maxX = (screenW - size).coerceAtLeast(0)
        val maxY = (screenH - size).coerceAtLeast(0)

        val ball = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(size, size)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1C1C1E.toInt())
                setStroke(dp(2), 0x66FFFFFF)
            }
            elevation = dp(8).toFloat()
        }

        val label = TextView(this).apply {
            text = "AI"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        ball.addView(label)

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12).coerceIn(0, maxX)
            y = dp(200).coerceIn(0, maxY)
        }

        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var moved = false

        ball.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) moved = true
                    params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                    params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                    try {
                        windowManager.updateViewLayout(ball, params)
                    } catch (e: Exception) {
                        AgentLogger.log(
                            "SYS",
                            "拖动悬浮球更新布局失败：${e.describe}"
                        )
                    }
                    updateBubblePosition()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // AI 正在跑时，点球只是把面板摊开看一眼，**不跳全屏**——
                        // 跳全屏会让当前 App 失焦，正在自动化的 Agent 会被打断。
                        // 想真正对话，用面板上的「打开对话」或等它跑完再点球。
                        if (lastRunning) {
                            val panel = bubbleView
                            if (panel == null || panel.visibility != View.VISIBLE) {
                                panel?.visibility = View.VISIBLE
                                panelExpanded = true
                                applyPanelState()
                            } else {
                                togglePanelExpanded()
                            }
                        } else {
                            try {
                                FloatingChatActivity.start(this@FloatingService)
                            } catch (e: Exception) {
                                AgentLogger.log("ERR", "打开悬浮对话失败：${e.message}")
                            }
                        }
                    }
                    updateBubblePosition()
                    true
                }
                else -> false
            }
        }

        windowManager.addView(ball, params)
        ballView = ball
        ballParams = params

        ball.visibility = if (ballVisible.value) View.VISIBLE else View.GONE
    }

    // region 状态面板（小窗）

    /**
     * 创建状态面板。
     *
     * 相比旧版「两行气泡」的三处改造，都对应实际使用中的抱怨：
     *
     *  1. **信息更多**：标题行（状态 + 耗时 + 状态点）、预览行（AI 正在输出的正文）、
     *     展开后的步骤列表（最近几步工具调用）、操作条。旧版只有一行标题 + 三行预览，
     *     AI 一边调工具一边说话时，用户根本看不到它说了什么。
     *  2. **不打断工作**：点标题行只是**展开/收起面板**，不再直接跳全屏
     *     FloatingChatActivity（那会让当前 App 失焦，AI 的操作被打断）。
     *     想看完整对话必须显式点操作条里的「打开对话」。
     *  3. **不遮挡操作**：面板可自由拖动，松手自动吸附到最近一侧屏幕边缘；
     *     另有「穿透」开关，开启后窗口不接收触摸，AI 的手势直接穿过面板。
     */
    private fun showBubble() {
        if (bubbleView != null) return
        try {
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(8), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(0xF01E2024.toInt())
                    setStroke(dp(1), 0x668B93FF)
                }
                elevation = dp(6).toFloat()
            }

            // ── 标题行：状态点 + 状态文本（可拖动） + 展开 + 停止
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF1C1C1E.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                    rightMargin = dp(6)
                }
            }

            val stateText = TextView(this).apply {
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }

            val expandBtn = TextView(this).apply {
                text = "▾"
                setTextColor(0xFF9AA6FF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener { togglePanelExpanded() }
            }

            val stopButton = TextView(this).apply {
                text = "■"
                setTextColor(0xFFFF5A5A.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener { stopAgent() }
            }

            headerRow.addView(dot)
            headerRow.addView(stateText)
            headerRow.addView(expandBtn)
            headerRow.addView(stopButton)

            // ── 预览行：AI 实际输出（收起 2 行 / 展开 10 行）
            val previewText = TextView(this).apply {
                setTextColor(0xFFB8C4D4.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), dp(4), 0)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                // 收起时点正文 = 展开（只想多看点字）；展开时点正文 = 打开完整对话
                setOnClickListener {
                    if (panelExpanded) openFloatingChat() else togglePanelExpanded()
                }
            }

            // ── 步骤列表：最近几步工具调用，只在展开时显示
            val stepsText = TextView(this).apply {
                setTextColor(0xFF7F8EA3.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                maxLines = 6
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(5), dp(4), 0)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            // ── 操作条：只在展开时显示
            val footer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
                visibility = View.GONE
            }
            val openChatBtn = TextView(this).apply {
                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_chat")
                setTextColor(0xFF9AA6FF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(6), dp(3), dp(10), dp(3))
                setOnClickListener { openFloatingChat() }
            }
            val passBtn = TextView(this).apply {
                text = net.xinkong.furagent.shared.i18n.Localization.t("ui.passthrough_off")
                setTextColor(0xFF9AA6FF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(6), dp(3), dp(6), dp(3))
                setOnClickListener { togglePassThrough() }
            }
            footer.addView(openChatBtn)
            footer.addView(passBtn)

            root.addView(headerRow)
            root.addView(previewText)
            root.addView(stepsText)
            root.addView(footer)

            val params = WindowManager.LayoutParams(
                dp(BUBBLE_WIDTH_DP),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(200)
            }

            attachPanelDrag(stateText, params, root)

            windowManager.addView(root, params)
            bubbleView = root
            bubbleStateText = stateText
            bubblePreviewText = previewText
            bubbleStepsText = stepsText
            bubbleFooter = footer
            bubbleDot = dot
            bubbleExpandBtn = expandBtn
            bubblePassBtn = passBtn
            bubbleParams = params
            updateBubblePosition()
        } catch (e: Exception) {
            AgentLogger.log("ERR", "创建状态面板失败：${e.message}")
            bubbleView = null
            bubbleStateText = null
            bubblePreviewText = null
            bubbleStepsText = null
            bubbleFooter = null
            bubbleDot = null
            bubbleExpandBtn = null
            bubblePassBtn = null
            bubbleParams = null
        }
    }

    /**
     * 面板拖动。挂到标题文字上：标题不参与点击，所以不会和「展开/停止」抢事件。
     * 松手后自动吸附到最近一侧，避免面板永远停在屏幕中间挡路。
     */
    private fun attachPanelDrag(
        handle: View,
        params: WindowManager.LayoutParams,
        root: View,
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) moved = true
                    if (moved) {
                        val metrics = resources.displayMetrics
                        val w = if (panelExpanded) dp(BUBBLE_EXPANDED_WIDTH_DP) else dp(BUBBLE_WIDTH_DP)
                        params.x = (startX + dx.toInt())
                            .coerceIn(0, (metrics.widthPixels - w).coerceAtLeast(0))
                        params.y = (startY + dy.toInt())
                            .coerceIn(0, (metrics.heightPixels - dp(60)).coerceAtLeast(0))
                        try {
                            windowManager.updateViewLayout(root, params)
                        } catch (_: Exception) { }
                    }
                    moved
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) snapPanelToEdge() else updateBubblePosition()
                    moved
                }
                else -> false
            }
        }
    }

    /** 松手后吸附到最近一侧边缘。 */
    private fun snapPanelToEdge() {
        val root = bubbleView ?: return
        val p = bubbleParams ?: return
        panelPinned = true
        val metrics = resources.displayMetrics
        val w = if (panelExpanded) dp(BUBBLE_EXPANDED_WIDTH_DP) else dp(BUBBLE_WIDTH_DP)
        val margin = dp(4)
        val centerX = p.x + w / 2
        p.x = if (centerX < metrics.widthPixels / 2) margin
        else (metrics.widthPixels - w - margin).coerceAtLeast(0)
        try {
            windowManager.updateViewLayout(root, p)
        } catch (_: Exception) { }
    }

    private fun togglePanelExpanded() {
        panelExpanded = !panelExpanded
        applyPanelState()
    }

    private fun togglePassThrough() {
        passThrough = !passThrough
        applyPanelFlags()
        bubblePassBtn?.text = if (passThrough) "穿透：开" else net.xinkong.furagent.shared.i18n.Localization.t("ui.passthrough_off")
    }

    /** 展开/收起后重排：宽度、行数上限、附加区块可见性。 */
    private fun applyPanelState() {
        val root = bubbleView ?: return
        val p = bubbleParams ?: return

        val width = if (panelExpanded) dp(BUBBLE_EXPANDED_WIDTH_DP) else dp(BUBBLE_WIDTH_DP)
        bubbleExpandBtn?.text = if (panelExpanded) "▴" else "▾"
        bubblePreviewText?.maxLines = if (panelExpanded) 10 else 2
        bubbleStepsText?.visibility = if (panelExpanded) View.VISIBLE else View.GONE
        bubbleFooter?.visibility = if (panelExpanded) View.VISIBLE else View.GONE

        if (p.width != width) {
            p.width = width
            // 变宽后可能顶出右边界，先夹一次
            val metrics = resources.displayMetrics
            p.x = p.x.coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
        }
        try {
            windowManager.updateViewLayout(root, p)
        } catch (_: Exception) { }
        updateBubblePosition()
    }

    /** 穿透开关：FLAG_NOT_TOUCHABLE 让触摸直接落到下层 App。 */
    private fun applyPanelFlags() {
        val root = bubbleView ?: return
        val p = bubbleParams ?: return
        p.flags = if (passThrough) {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        // 穿透时压暗，用户能直观看出「现在点不到它」
        root.alpha = if (passThrough) 0.45f else 1f
        try {
            windowManager.updateViewLayout(root, p)
        } catch (_: Exception) { }
    }

    private fun openFloatingChat() {
        try {
            FloatingChatActivity.start(this)
        } catch (e: Exception) {
            AgentLogger.log("ERR", "打开悬浮对话失败：${e.message}")
        }
    }

    private fun updateBubblePosition() {
        val bubble = bubbleView ?: return
        val bParams = bubbleParams ?: return
        val ballP = ballParams ?: return
        // 用户自己摆过位置就不再跟随球
        if (panelPinned) return

        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val bubbleW = if (panelExpanded) dp(BUBBLE_EXPANDED_WIDTH_DP) else dp(BUBBLE_WIDTH_DP)
        val ballSize = dp(BALL_SIZE_DP)
        val gap = dp(BUBBLE_GAP_DP)

        val ballRight = ballP.x + ballSize
        val ballLeft = ballP.x

        // 优先放球的右侧，右侧空间不够放左侧，都不够则贴边
        val newX = when {
            ballRight + gap + bubbleW <= screenW -> ballRight + gap
            ballLeft - gap - bubbleW >= 0 -> ballLeft - gap - bubbleW
            else -> (screenW - bubbleW - dp(4)).coerceAtLeast(0)
        }
        val newY = ballP.y.coerceIn(0, (screenH - dp(60)).coerceAtLeast(0))

        // 位置没变就不调 updateViewLayout（binder 调用），
        // AI 流式输出时 snapshot 高频 emit，原先每次都跨进程刷布局纯浪费
        if (bParams.x == newX && bParams.y == newY) return

        bParams.x = newX
        bParams.y = newY
        try {
            windowManager.updateViewLayout(bubble, bParams)
        } catch (_: Exception) { }
    }

    private fun updateBubbleState(snap: AgentRunner.Snapshot) {
        // 检测"刚结束"
        val justFinished = lastRunning && !snap.isRunning
        lastRunning = snap.isRunning
        val downloading = activeDownloads.any { !it.finished && !it.failed }

        if (!snap.isRunning && !downloading) {
            bubbleView?.visibility = View.GONE
            if (justFinished && !downloading) {
                // 只在用户不在主界面（球是"应显示"状态）时自动返回
                if (ballVisible.value) {
                    openMainActivity()
                }
            }
            return
        }

        // 未在跑 → 保证面板存在
        if (bubbleView == null) {
            showBubble()
        } else {
            if (!ballVisible.value) {
                bubbleView?.visibility = View.GONE
                return
            }
            bubbleView?.visibility = View.VISIBLE
            updateBubblePosition()
        }

        // 标题：当前在干什么 + 已跑多久（判断"卡住"还是"在跑"）
        val elapsedMs = if (snap.startedAt > 0)
            (System.currentTimeMillis() - snap.startedAt).coerceAtLeast(0L) else 0L
        val elapsedText = if (elapsedMs > 0) " · ${formatDuration(elapsedMs)}" else ""
        val header = when {
            snap.currentToolName.isNotBlank() -> "→ ${snap.currentToolName}$elapsedText"
            snap.streaming.isNotBlank() -> "生成中…$elapsedText"
            snap.thinking.isNotBlank() -> snap.thinking.take(40)
            else -> "处理中…$elapsedText"
        }
        val shownHeader = if (downloading && !snap.isRunning) {
            val d = activeDownloads.first()
            val amount = if (d.total > 0) "${(d.progress * 100).toInt()}%"
                else net.xinkong.furagent.shared.util.formatFileSize(d.downloaded)
            "↓ ${d.fileName} · $amount · " +
                net.xinkong.furagent.shared.util.DownloadSpeedTracker.formatSpeed(d.speedBps)
        } else header
        if (bubbleStateText?.text?.toString() != shownHeader) {
            bubbleStateText?.text = shownHeader
        }
        // 状态点：有错误变红，在调工具变黄，其余蓝
        (bubbleDot?.background as? GradientDrawable)?.setColor(
            when {
                snap.error.isNotBlank() -> 0xFFFF5A5A.toInt()
                snap.currentToolName.isNotBlank() -> 0xFFFFC65C.toInt()
                else -> 0xFF1C1C1E.toInt()
            }
        )

        // 预览：优先流式输出，其次思考内容。保留换行（少量多行比一长串好读）
        val preview = when {
            snap.streaming.isNotBlank() -> cachedTail(snap.streaming)
            snap.reasoning.isNotBlank() -> cachedTail(snap.reasoning)
            snap.error.isNotBlank() -> snap.error
            else -> ""
        }
        val pv = bubblePreviewText
        if (pv != null) {
            if (preview.isBlank()) {
                if (pv.visibility != View.GONE) pv.visibility = View.GONE
            } else {
                if (pv.visibility != View.VISIBLE) pv.visibility = View.VISIBLE
                if (pv.text?.toString() != preview) pv.text = preview
            }
        }

        // 步骤：只在展开时算（收起态看不到，算它就是浪费）
        val steps = bubbleStepsText
        if (steps != null && panelExpanded) {
            val s = cachedSteps(snap.history)
            if (steps.text?.toString() != s) steps.text = s
        }
    }

    /**
     * 最近几步工具调用，一行一步。
     *
     * 用户抱怨「很多时候我都不知道 AI 说了什么」——光看流式正文还不够，
     * 因为它一边说话一边调工具。把最近几步摊开，就能看出它走到哪一步了。
     */
    private fun cachedSteps(history: List<ChatMessage>): String {
        val calls = history.filter { it.type == "tool_call" }
        // 用「条数 + 最后一条 id」做指纹，历史没变就复用上次结果
        val lastId = calls.lastOrNull()?.id ?: ""
        if (calls.size == stepsSrcSize && lastId == stepsSrcLastId) return stepsCached
        val text = calls.takeLast(6).mapIndexed { i, m ->
            val line = m.content.replace('\n', ' ').trim()
            val short = if (line.length > 56) line.take(56) + "…" else line
            "${i + 1}. $short"
        }.joinToString("\n")
        stepsSrcSize = calls.size
        stepsSrcLastId = lastId
        stepsCached = text
        return text
    }

    /**
     * 取文本末尾 300 字（trim 后）。
     *
     * 流式输出时 snapshot 每来一个 token 就 emit 一次，直接 takeLast(300) 会
     * 每次都分配一个新字符串。这里用「长度 + 尾部 64 字」做指纹，指纹没变就复用上次结果。
     */
    private fun cachedTail(src: String): String {
        val tail = if (src.length <= 64) src else src.substring(src.length - 64)
        if (src.length == previewSrcLen && tail == previewSrcTail) return previewCached
        val v = if (src.length <= 300) src.trim() else src.substring(src.length - 300).trim()
        previewSrcLen = src.length
        previewSrcTail = tail
        previewCached = v
        return v
    }

    // endregion

    // 操作

    private fun openMainActivity() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            startActivity(intent)
        } catch (e: Exception) {
            AgentLogger.log("ERR", "拉回主界面失败：${e.message}")
        }
    }

    private fun stopAgent() {
        try {
            AgentRunner.cancel(applicationContext)
            notifyToast(applicationContext, "已停止 AI")
        } catch (e: Exception) {
            AgentLogger.log("ERR", "停止 AI 失败：${e.message}")
        }
    }

    // 通知

    private fun createChannel() {
        try {
            val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = net.xinkong.furagent.shared.i18n.Localization.t("ui.floating_assistant_running")
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "创建悬浮服务通知渠道失败：${e.describe}"
            )
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(net.xinkong.furagent.shared.i18n.Localization.t("ui.floating_assistant_running"))
            .setContentText(net.xinkong.furagent.shared.i18n.Localization.t("ui.tap_the_floating_bubble_to_chat_with_ai"))
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .build()
    }
}
