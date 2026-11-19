package net.xinkong.furagent.tools

import android.content.Context
import java.io.File

/**
 * 手机端统一路径入口。
 *
 * 设计原则（与桌面 DesktopPaths 对齐，但**不迁移任何已有数据**）：
 * - dataDir / configDir / stateDir 逻辑上分域，物理上都指向 context.filesDir——
 *   手机端历史数据一直平铺在 filesDir 根，改物理位置会让老用户数据"消失"（项目不做向后兼容，
 *   但手机端没必要为此重置用户数据）。这里只做**逻辑收口**，路径真相源集中到一处。
 * - 产物目录（screenshots/images/temp/exports/downloads/scripts）走 outputDir()，
 *   与现有行为完全一致：优先 /sdcard/FurAgent/<sub>，无权限回退 filesDir/FurAgent/<sub>。
 *
 * 目的：消除散落在 6+ 处硬编码的 "FurAgent/xxx" 字符串，修掉层级不一致；
 * 新增能力（temp 清理器等）统一从这里取路径。
 */
object AndroidPaths {

    // ── 数据域：物理上仍在 filesDir 根（不迁数据） ──
    fun dataDir(context: Context): File = context.filesDir
    fun configDir(context: Context): File = context.filesDir
    fun stateDir(context: Context): File = context.filesDir

    // ── 产物域：走 outputDir，行为与现状一致 ──
    fun screenshotsDir(context: Context): File = outputDir(context, "screenshots")
    fun imagesDir(context: Context): File = outputDir(context, "images")
    fun tempDir(context: Context): File = outputDir(context, "temp")
    fun exportsDir(context: Context): File = outputDir(context, "exports")
    fun downloadsDir(context: Context): File = outputDir(context, "downloads")
    /** 日志：非敏感、可再生、用户要能直接打开排查，放外部（无权限时 outputDir 自动回退私有）。 */
    fun logsDir(context: Context): File = outputDir(context, "logs")
    /** scripts 统一走 outputDir，修掉旧代码回退时少了 FurAgent/ 前缀导致的层级不一致。 */
    fun scriptsDir(context: Context): File = outputDir(context, "scripts")

    /**
     * 应用私有 temp/trash（与产物域的 temp 不同物）：删除文件先落这里，
     * 由 TempCleaner 按时间清理。集中定义避免各处硬编码。
     */
    fun trashDir(context: Context): File = File(context.filesDir, "temp/trash")
}
