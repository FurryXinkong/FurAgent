package net.xinkong.furagent.tools

import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.shared.tools.PathResolver

/**
 * Android 私有工具的路径规范化入口。
 *
 * 路径校验委托 shared 的 PathResolver；保留本对象以兼容既有调用点。
 *
 * 调用约定：返回 null 表示通过，非 null 表示失败原因（含"失败："前缀）。
 */
object PathGuard {
    fun check(path: String, settings: AppSettings): String? {
        val result = PathResolver.check(path)
        return if (result.ok) null else "失败：${result.error}"
    }
}