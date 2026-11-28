package net.xinkong.furagent.desktop.system

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.system.native.Win32Native
import net.xinkong.furagent.shared.util.*

/**
 * JNA 驱动的屏幕控制器。
 *
 * 分工（基于能力本质，不是权宜之计）：
 *  - 输入注入（gesture / global）：走 JNA 直调 user32 —— 进程内、毫秒级，
 *    且彻底摆脱"PowerShell 被组策略拦截 / .NET UIA 组件缺失就全废"的脆弱链路。
 *  - UI 树（dump / find / action）：依赖 .NET UIAutomation 的 Invoke/Value/
 *    SelectionItem/ExpandCollapse 等 COM Pattern。JNA 直调这套 COM 接口
 *    需手写上百个 vtbl 方法，收益低、风险高，继续委托 UiaScreenController。
 *
 * 降级：JNA 不可用时全部委托 UiaScreenController，行为不倒退。
 */
object JnaScreenController : ScreenController {

    /** 输入是否由 JNA 接管（供 status / 日志展示）。 */
    val inputByJna: Boolean get() = Win32Native.isAvailable

    override fun isAvailable(): Boolean {
        if (!Win32Native.isWindows()) return false
        // JNA 可用即视为可用：即使 UIA 树暂不可用，输入注入依然能工作。
        if (inputByJna) return true
        return UiaScreenController.isAvailable()
    }

    override suspend fun dumpScreen(maxDepth: Int, maxNodes: Int): ScreenDump =
        UiaScreenController.dumpScreen(maxDepth, maxNodes)

    override suspend fun findNodes(query: UiQuery): List<UiNode> =
        UiaScreenController.findNodes(query)

    override suspend fun performAction(nodeId: String, action: UiAction, text: String): ActionResult =
        UiaScreenController.performAction(nodeId, action, text)

    override suspend fun dispatchGesture(gesture: UiGesture): ActionResult {
        val type = gesture.type.lowercase()
        if (type !in setOf("tap", "long_press", "swipe")) {
            return ActionResult.fail("type 只能是 tap / long_press / swipe")
        }
        if (!inputByJna) return UiaScreenController.dispatchGesture(gesture)

        try {
            when (type) {
                "tap" -> {
                    val cx = Win32Native.clampX(gesture.startX)
                    val cy = Win32Native.clampY(gesture.startY)
                    if (!Win32Native.setCursorPos(cx, cy)) {
                        return ActionResult.fail("SetCursorPos failed for ($cx,$cy)")
                    }
                    withContext(Dispatchers.IO) {
                        Thread.sleep(30)
                    }
                    Win32Native.mouseDown()
                    withContext(Dispatchers.IO) {
                        Thread.sleep(40)
                    }
                    Win32Native.mouseUp()
                    return ActionResult.ok("tapped at ($cx,$cy)")
                }
                "long_press" -> {
                    val cx = Win32Native.clampX(gesture.startX)
                    val cy = Win32Native.clampY(gesture.startY)
                    if (!Win32Native.setCursorPos(cx, cy)) {
                        return ActionResult.fail("SetCursorPos failed for ($cx,$cy)")
                    }
                    withContext(Dispatchers.IO) {
                        Thread.sleep(30)
                    }
                    Win32Native.mouseDown()
                    withContext(Dispatchers.IO) {
                        Thread.sleep(gesture.durationMs.coerceAtLeast(600))
                    }
                    Win32Native.mouseUp()
                    return ActionResult.ok("long pressed at ($cx,$cy)")
                }
                "swipe" -> {
                    val sx = Win32Native.clampX(gesture.startX)
                    val sy = Win32Native.clampY(gesture.startY)
                    val ex = Win32Native.clampX(gesture.endX)
                    val ey = Win32Native.clampY(gesture.endY)
                    if (!Win32Native.setCursorPos(sx, sy)) {
                        return ActionResult.fail("SetCursorPos failed for start ($sx,$sy)")
                    }
                    withContext(Dispatchers.IO) {
                        Thread.sleep(30)
                    }
                    Win32Native.mouseDown()
                    val steps = 20
                    val stepDelay = (gesture.durationMs / steps).coerceAtLeast(10)
                    for (i in 1..steps) {
                        val cx = sx + (ex - sx) * i / steps
                        val cy = sy + (ey - sy) * i / steps
                        Win32Native.setCursorPos(cx, cy)
                        withContext(Dispatchers.IO) {
                            Thread.sleep(stepDelay)
                        }
                    }
                    Win32Native.mouseUp()
                    return ActionResult.ok("swiped from ($sx,$sy) to ($ex,$ey)")
                }
            }
            return ActionResult.ok("手势已执行")
        } catch (e: Exception) {
            return ActionResult.fail("JNA 手势异常：${e.describe}")
        }
    }

    override suspend fun globalAction(action: GlobalAction): ActionResult {
        if (!inputByJna) return UiaScreenController.globalAction(action)

        // 组合键 VK 与 furagent_uia.ps1 Do-Global 完全一致。
        val VK_LWIN = 0x5B
        val VK_LALT = 0x12
        val VK_TAB = 0x09
        val VK_LEFT = 0x25
        val VK_D = 0x44
        val VK_L = 0x4C
        val VK_N = 0x4E
        val VK_A = 0x41

        val message = when (action) {
            GlobalAction.BACK -> if (Win32Native.keyCombo(intArrayOf(VK_LALT), VK_LEFT)) "alt+left" else null
            GlobalAction.HOME -> if (Win32Native.keyCombo(intArrayOf(VK_LWIN), VK_D)) "win+d (show desktop)" else null
            GlobalAction.RECENTS -> if (Win32Native.keyCombo(intArrayOf(VK_LALT), VK_TAB)) "alt+tab" else null
            GlobalAction.NOTIFICATIONS -> if (Win32Native.keyCombo(intArrayOf(VK_LWIN), VK_N)) "win+n" else null
            GlobalAction.QUICK_SETTINGS -> if (Win32Native.keyCombo(intArrayOf(VK_LWIN), VK_A)) "win+a" else null
            GlobalAction.LOCK_SCREEN -> if (Win32Native.keyCombo(intArrayOf(VK_LWIN), VK_L)) "win+l" else null
        }
        return if (message != null) ActionResult.ok(message)
        else ActionResult.fail("JNA 组合键注入失败：${Win32Native.lastError() ?: "未知原因"}")
    }

    fun init() {
        if (!Win32Native.isWindows()) {
            DesktopLogger.info("JNA", "非 Windows，屏幕控制不注册")
            return
        }
        // UIA 后端仍需在树操作前就绪；其 init 内部已做异步探活，不阻塞。
        UiaScreenController.init()
        ScreenControlRegistry.register(this)
        DesktopLogger.info(
            "JNA",
            "屏幕控制已注册：输入=${if (inputByJna) "JNA 直调" else "UIA/PowerShell 降级"}，UI树=UIA"
        )
    }

    fun shutdown() {
        UiaScreenController.shutdown()
        if (ScreenControlRegistry.get() === this) {
            ScreenControlRegistry.register(null)
        }
    }
}
